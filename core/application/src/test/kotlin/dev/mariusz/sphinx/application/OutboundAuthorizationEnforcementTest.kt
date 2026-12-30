package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.OptIn
import kotlin.test.ExperimentalKotlinTestApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Tests for the shared outbound authorization gate enforced inside
 * [CapabilityAwareMessagingConnector].
 *
 * These tests verify that no connector can invoke its provider `send()` without
 * passing through the policy check (REQ-SEC-001 connector bypass resistance).
 */
@OptIn(ExperimentalKotlinTestApi::class)
class OutboundAuthorizationEnforcementTest {

    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("fake-provider")),
        id = WorkspaceId("tenant-1"),
    )

    @Test
    fun capableConnectorWithoutExplicitPolicyIsDeniedAll() = runBlocking {
        val connector = SendCapableConnector()

        val result = connector.sendMessage(sendCommand())

        assertEquals(
            ConnectorResult.Failure(ConnectorError.OutboundDenied(
                canonicalAddress = "fake-provider://tenant-1/user/U123",
                reason = "NO_RULES_CONFIGURED",
                policyVersion = 1,
            )),
            result,
        ) { "Send must be denied by the default fail-closed policy" }
    }

    @Test
    fun capableConnectorWithAllowingPolicyReachesProvider() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/.*")),
        )
        val connector = SendCapableConnector(outboundPolicy = policy)

        val result = connector.sendMessage(sendCommand())

        assertTrue(result is ConnectorResult.Success) { "Send must be allowed and reach provider" }
        assertEquals("MSG-1", (result as ConnectorResult.Success).value.message.reference.id.value)
    }

    @Test
    fun capableConnectorWithDenyingPolicyDoesNotCallProviderSend() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/channel/.*")),
        )
        val connector = SendCapableConnector(
            outboundPolicy = policy,
            shouldThrowOnProviderSend = true,
        )

        val result = connector.sendMessage(sendCommand())

        assertEquals(
            ConnectorResult.Failure(ConnectorError.OutboundDenied(
                canonicalAddress = "fake-provider://tenant-1/user/U123",
                reason = "NO_MATCH",
                policyVersion = 1,
            )),
            result,
        ) { "Send must be denied without invoking provider code" }
    }

    @Test
    fun deniedSendIsAuditedAndNotified() = runBlocking {
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()
        val denialNotifications = java.util.ArrayList<OutboundAuditRecord>()

        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/channel/.*")),
        )
        val connector = SendCapableConnector(
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { record ->
                auditRecords.add(record)
            },
            outboundDenialNotifier = OutboundDenialNotifier { record ->
                denialNotifications.add(record)
            },
        )

        val result = connector.sendMessage(sendCommand())

        assertTrue(result is ConnectorResult.Failure) { "Send must be denied" }
        assertEquals(1, auditRecords.size) { "Exactly one audit record" }
        assertEquals(OutboundOutcome.DENIED, auditRecords[0].outcome)
        assertEquals("NO_MATCH", auditRecords[0].reason?.code)
        assertEquals(1, denialNotifications.size) { "One denial notification" }
        assertEquals(OutboundOutcome.DENIED, denialNotifications[0].outcome)
    }

    @Test
    fun allowedSendIsAuditedTwiceAllowedThenSent() = runBlocking {
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()

        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/.*")),
        )
        val connector = SendCapableConnector(
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { record ->
                auditRecords.add(record)
            },
        )

        val result = connector.sendMessage(sendCommand())

        assertTrue(result is ConnectorResult.Success) { "Send must be allowed" }
        assertEquals(2, auditRecords.size) { "Two audit records: ALLOWED then SENT" }
        assertEquals(OutboundOutcome.ALLOWED, auditRecords[0].outcome)
        assertEquals(OutboundOutcome.SENT, auditRecords[1].outcome)
        assertNotNull(auditRecords[1].providerMessageId)
    }

    @Test
    fun providerFailureAfterAllowIsAuditedAsFailure() = runBlocking {
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()

        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/.*")),
        )
        val connector = SendCapableConnector(
            outboundPolicy = policy,
            providerResult = ConnectorResult.Failure(
                ConnectorError.ProviderUnavailable("network down", retryable = true),
            ),
            outboundAuditRecorder = OutboundAuditRecorder { record ->
                auditRecords.add(record)
            },
        )

        val result = connector.sendMessage(sendCommand())

        assertTrue(result is ConnectorResult.Failure) { "Provider failure propagates" }
        assertEquals(2, auditRecords.size) { "ALLOWED then FAILURE" }
        assertEquals(OutboundOutcome.ALLOWED, auditRecords[0].outcome)
        assertEquals(OutboundOutcome.FAILURE, auditRecords[1].outcome)
        assertEquals("PROVIDER_UNAVAILABLE", auditRecords[1].error)
        assertEquals(true, auditRecords[1].errorRetryable)
    }

    @Test
    fun capableConnectorRechecksPolicyAfterSuspendingAuditBeforeProviderSend() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/U123")),
        )
        var providerInvocations = 0
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()
        val notifications = java.util.ArrayList<OutboundAuditRecord>()
        val connector = SendCapableConnector(
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { record ->
                auditRecords.add(record)
                if (record.outcome == OutboundOutcome.ALLOWED && auditRecords.size == 1) {
                    delay(1)
                    policy.reload(OutboundAllowlistConfig(listOf("fake-provider://tenant-1/channel/.*")))
                }
            },
            outboundDenialNotifier = OutboundDenialNotifier { notifications.add(it) },
            onProviderSend = { providerInvocations++ },
        )

        val result = connector.sendMessage(sendCommand())

        assertTrue(result is ConnectorResult.Failure)
        assertTrue(result.error is ConnectorError.OutboundDenied)
        assertEquals(0, providerInvocations)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED), auditRecords.map { it.outcome })
        assertEquals(1, notifications.size)
        assertEquals(2, notifications.single().policyVersion)
    }

    @Test
    fun connectorAuditRethrowsCancellationAndFatalErrors() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/.*")),
        )
        assertFailsWith<CancellationException> {
            SendCapableConnector(
                outboundPolicy = policy,
                outboundAuditRecorder = OutboundAuditRecorder { throw CancellationException("cancel audit") },
            ).sendMessage(sendCommand())
        }
        assertFailsWith<AssertionError> {
            SendCapableConnector(
                outboundPolicy = policy,
                outboundAuditRecorder = OutboundAuditRecorder { throw AssertionError("fatal") },
            ).sendMessage(sendCommand())
        }
    }


    @Test
    fun sendCapabilityRemainsAdvertisedButMissingAuditSinksBlockInvocation() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/.*")),
        )
        suspend fun assertBlocked(
            audit: OutboundAuditRecorder,
            notifier: OutboundDenialNotifier,
        ) {
            var providerInvocations = 0
            val connector = SendCapableConnector(
                outboundPolicy = policy,
                outboundAuditRecorder = audit,
                outboundDenialNotifier = notifier,
                onProviderSend = { providerInvocations++ },
            )

            assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
            val failure = assertIs<ConnectorResult.Failure>(connector.sendMessage(sendCommand()))
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("OUTBOUND_AUDIT_UNAVAILABLE", error.code)
            assertEquals(0, providerInvocations)
        }

        assertBlocked(OutboundAuditRecorder.NoOp, OutboundDenialNotifier { })
        assertBlocked(OutboundAuditRecorder { }, OutboundDenialNotifier.NoOp)
    }

    private fun sendCommand(): SendMessageCommand = SendMessageCommand(
        destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U123"),
            displayName = "Alice",
        ),
        body = "Hello",
        requestId = "req-1",
    )

    private inner class SendCapableConnector(
        outboundPolicy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(),
        outboundAuditRecorder: OutboundAuditRecorder = OutboundAuditRecorder { },
        outboundDenialNotifier: OutboundDenialNotifier = OutboundDenialNotifier { },
        private val providerResult: ConnectorResult<SentMessage> = ConnectorResult.Success(
            SentMessage(
                NormalizedMessage(
                    reference = MessageReference(
                        ScopedConversationReference(
                            workspace = workspace,
                            id = ConversationId("C1"),
                            kind = ConversationKind.PUBLIC_CHANNEL,
                        ),
                        MessageId("MSG-1"),
                    ),
                    author = UserReference(workspace, UserId("U1"), "Bot"),
                    sentAt = java.time.Instant.now(),
                    body = "ok",
                ),
            ),
        ),
        private val shouldThrowOnProviderSend: Boolean = false,
        private val onProviderSend: () -> Unit = {},
    ) : CapabilityAwareMessagingConnector(
        ConnectorDescriptor(
            provider = ProviderReference(ProviderId("fake-provider")),
            capabilities = ConnectorCapabilities(setOf(ConnectorCapability.SEND_MESSAGES)),
        ),
        outboundPolicy = outboundPolicy,
        outboundAuditRecorder = outboundAuditRecorder,
        outboundDenialNotifier = outboundDenialNotifier,
    ) {
        override suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> {
            if (shouldThrowOnProviderSend) fail("Provider send must not be invoked when policy denies")
            onProviderSend()
            return providerResult
        }
    }
}