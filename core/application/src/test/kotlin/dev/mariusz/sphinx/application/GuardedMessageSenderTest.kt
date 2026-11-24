package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.ConversationKind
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Tests for [GuardedMessageSender] — the application-level shared authorization gate.
 *
 * Verifies denial produces structured OUTBOUND_DENIED, zero provider side effects,
 * and audit/notification failures never allow unauthorized sends.
 */
@OptIn(ExperimentalKotlinTestApi::class)
class GuardedMessageSenderTest {

    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack")),
        id = WorkspaceId("T123456"),
    )

    private val testAuditRecorder = OutboundAuditRecorder { }
    private val testDenialNotifier = OutboundDenialNotifier { }

    private fun sendCmd(dest: dev.mariusz.sphinx.domain.MessagingDestination = userDest(), body: String = "hi") =
        SendMessageCommand(dest, body, null, "req-1")

    private fun userDest(userId: String = "U123456") =
        dev.mariusz.sphinx.domain.MessagingDestination.User(
            workspace,
            UserId(userId),
        )

    // ------------------------------------------------------------------------
    // Denial behavior
    // ------------------------------------------------------------------------

    @Test
    fun deniedSendProducesStructuredFailureAndZeroProviderSideEffects() = runBlocking {
        var providerInvocations = 0

        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        val delegate = FakeMessageSender { _ ->
            providerInvocations++
            ConnectorResult.Success(makeSentMessage("MSG-1"))
        }
        val guard = GuardedMessageSender(delegate, policy, auditRecorder = testAuditRecorder, denialNotifier = testDenialNotifier)

        val result = guard.sendMessage(sendCmd())

        assertTrue(result is ConnectorResult.Failure) { "Must be denied" }
        val failure = result as ConnectorResult.Failure
        assertTrue(failure.error is ConnectorError.OutboundDenied) { "Error must be OutboundDenied" }
        val denied = failure.error as ConnectorError.OutboundDenied
        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals("slack://T123456/user/U123456", denied.canonicalAddress)
        assertEquals(0, providerInvocations) { "Provider send must never be invoked" }
    }

    @Test
    fun allowedSendInvokesDelegateAndAuditsAllowedThenSent() = runBlocking {
        var providerInvocations = 0

        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/.*")),
        )
        val delegate = FakeMessageSender { _ ->
            providerInvocations++
            ConnectorResult.Success(makeSentMessage("MSG-42"))
        }
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()
        val guard = GuardedMessageSender(
            delegate,
            policy,
            auditRecorder = OutboundAuditRecorder { auditRecords.add(it) },
            denialNotifier = testDenialNotifier,
        )

        val result = guard.sendMessage(sendCmd())

        assertTrue(result is ConnectorResult.Success) { "Must be allowed" }
        val success = result as ConnectorResult.Success
        assertEquals("MSG-42", success.value.message.reference.id.value)
        assertEquals(1, providerInvocations) { "Provider send invoked once" }

        // Two audit records: ALLOWED (decision) then SENT (provider success)
        assertEquals(2, auditRecords.size)
        assertEquals(OutboundOutcome.ALLOWED, auditRecords[0].outcome)
        assertEquals(OutboundOutcome.SENT, auditRecords[1].outcome)
        assertEquals("MSG-42", auditRecords[1].providerMessageId)
    }

    @Test
    fun auditFailureSurfacesUnavailableAndNeverAllowsDeniedSendToProceed() = runBlocking {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        var providerInvocations = 0
        val delegate = FakeMessageSender { _ ->
            providerInvocations++
            ConnectorResult.Success(makeSentMessage("MUST-NOT-SEND"))
        }
        val recorder = OutboundAuditRecorder { _ ->
            throw RuntimeException("audit storage down")
        }
        val guard = GuardedMessageSender(
            delegate,
            policy,
            auditRecorder = recorder,
            denialNotifier = testDenialNotifier,
        )

        val error = assertFailsWith<OutboundAuditUnavailableException> {
            guard.sendMessage(sendCmd())
        }

        assertEquals(OutboundOutcome.DENIED, error.outcome)
        assertEquals(0, providerInvocations, "Provider send must never be invoked when denial audit fails")
    }

    @Test
    fun notificationFailureDoesNotAllowSend() = runBlocking {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        val delegate = FakeMessageSender { _ ->
            fail("Provider must not be invoked on denial")
        }
        val notifier = OutboundDenialNotifier { _ ->
            throw RuntimeException("notification down")
        }
        val guard = GuardedMessageSender(
            delegate,
            policy,
            auditRecorder = testAuditRecorder,
            denialNotifier = notifier,
        )

        val result = guard.sendMessage(sendCmd())

        assertTrue(result is ConnectorResult.Failure) { "Denial stands despite notification failure" }
    }

    @Test
    fun providerFailureAfterAllowIsAuditedAsFailure() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/.*")),
        )
        val delegate = FakeMessageSender { _ ->
            ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "private-provider-code",
                    detail = "private provider response that must not be persisted",
                    retryable = false,
                ),
            )
        }
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()
        val guard = GuardedMessageSender(
            delegate,
            policy,
            auditRecorder = OutboundAuditRecorder { auditRecords.add(it) },
            denialNotifier = testDenialNotifier,
        )

        val result = guard.sendMessage(sendCmd())

        assertTrue(result is ConnectorResult.Failure) { "Provider failure propagates" }
        assertEquals(2, auditRecords.size)
        assertEquals(OutboundOutcome.ALLOWED, auditRecords[0].outcome)
        assertEquals(OutboundOutcome.FAILURE, auditRecords[1].outcome)
        assertEquals("PROVIDER_FAILED", auditRecords[1].error)
        assertEquals(false, auditRecords[1].errorRetryable)
        assertTrue(!auditRecords[1].error.orEmpty().contains("private-provider-code"))
        assertTrue(!auditRecords[1].error.orEmpty().contains("private provider response"))
    }

    @Test
    fun policyReloadDuringSuspendingAuditIsRecheckedBeforeProviderSend() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
        )
        var providerInvocations = 0
        val auditRecords = java.util.ArrayList<OutboundAuditRecord>()
        val notifications = java.util.ArrayList<OutboundAuditRecord>()
        val guard = GuardedMessageSender(
            delegate = FakeMessageSender {
                providerInvocations++
                ConnectorResult.Success(makeSentMessage("MSG-STALE"))
            },
            policy = policy,
            auditRecorder = OutboundAuditRecorder { record ->
                auditRecords.add(record)
                if (record.outcome == OutboundOutcome.ALLOWED && auditRecords.size == 1) {
                    delay(1)
                    policy.reload(OutboundAllowlistConfig(listOf("slack://T123456/user/U999999")))
                }
            },
            denialNotifier = OutboundDenialNotifier { notifications.add(it) },
        )

        val result = guard.sendMessage(sendCmd())

        assertTrue(result is ConnectorResult.Failure)
        assertTrue(result.error is ConnectorError.OutboundDenied)
        assertEquals(0, providerInvocations, "Provider send must not run after an allowlist reload denies the destination")
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED), auditRecords.map { it.outcome })
        assertEquals(1, notifications.size)
        assertEquals(2, notifications.single().policyVersion)
    }

    @Test
    fun auditRecorderRethrowsCancellationAndFatalErrors() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/.*")),
        )
        val cancellation = CancellationException("cancel audit")
        val cancelledGuard = GuardedMessageSender(
            delegate = FakeMessageSender { fail("Must not reach provider after audit cancellation") },
            policy = policy,
            auditRecorder = OutboundAuditRecorder { throw cancellation },
            denialNotifier = testDenialNotifier,
        )
        assertFailsWith<CancellationException> { cancelledGuard.sendMessage(sendCmd()) }

        val fatalGuard = GuardedMessageSender(
            delegate = FakeMessageSender { fail("Must not reach provider after fatal audit error") },
            policy = policy,
            auditRecorder = OutboundAuditRecorder { throw AssertionError("fatal") },
            denialNotifier = testDenialNotifier,
        )
        assertFailsWith<AssertionError> { fatalGuard.sendMessage(sendCmd()) }
    }


    @Test
    fun explicitNoOpAuditOrNotifierIsRejected() {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        val delegate = FakeMessageSender { fail("Provider must never be invoked") }

        assertFailsWith<IllegalArgumentException> {
            GuardedMessageSender(
                delegate,
                policy,
                auditRecorder = OutboundAuditRecorder.NoOp,
                denialNotifier = testDenialNotifier,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            GuardedMessageSender(
                delegate,
                policy,
                auditRecorder = testAuditRecorder,
                denialNotifier = OutboundDenialNotifier.NoOp,
            )
        }
    }

    @Test
    fun deniedTargetIsNotifiedWhenDecisionAuditCannotBePersisted() = runBlocking {
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        var notifications = 0
        var providerInvocations = 0
        val guard = GuardedMessageSender(
            delegate = FakeMessageSender {
                providerInvocations++
                fail("Denied provider must never be invoked")
            },
            policy = policy,
            auditRecorder = OutboundAuditRecorder { throw IllegalStateException("audit store unavailable") },
            denialNotifier = OutboundDenialNotifier { notifications++ },
        )

        val error = assertFailsWith<OutboundAuditUnavailableException> { guard.sendMessage(sendCmd()) }

        assertEquals(OutboundOutcome.DENIED, error.outcome)
        assertEquals(1, notifications)
        assertEquals(0, providerInvocations)
    }

    @Test
    fun allowedSendIsBlockedWhenDecisionAuditCannotBePersisted() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/.*")),
        )
        var providerInvocations = 0
        val guard = GuardedMessageSender(
            delegate = FakeMessageSender {
                providerInvocations++
                ConnectorResult.Success(makeSentMessage("MUST-NOT-SEND"))
            },
            policy = policy,
            auditRecorder = OutboundAuditRecorder { throw IllegalStateException("storage unavailable") },
            denialNotifier = testDenialNotifier,
        )

        val error = assertFailsWith<OutboundAuditUnavailableException> { guard.sendMessage(sendCmd()) }
        assertEquals(OutboundOutcome.ALLOWED, error.outcome)
        assertEquals(0, providerInvocations)
    }

    @Test
    fun providerIsInvokedOnceButFinalAuditFailureIsSurfacedAsUnknownOutcome() = runBlocking {
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/.*")),
        )
        var providerInvocations = 0
        var auditCalls = 0
        val guard = GuardedMessageSender(
            delegate = FakeMessageSender {
                providerInvocations++
                ConnectorResult.Success(makeSentMessage("SENT-ONCE"))
            },
            policy = policy,
            auditRecorder = OutboundAuditRecorder {
                auditCalls++
                if (auditCalls == 2) throw IllegalStateException("storage unavailable after send")
            },
            denialNotifier = testDenialNotifier,
        )

        val error = assertFailsWith<OutboundAuditUnavailableException> { guard.sendMessage(sendCmd()) }
        assertEquals(OutboundOutcome.SENT, error.outcome)
        assertEquals(1, providerInvocations)
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    private class FakeMessageSender(
        private val behavior: suspend (SendMessageCommand) -> ConnectorResult<SentMessage>,
    ) : MessageSender {
        override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
            behavior(command)
    }

    private fun makeSentMessage(messageId: String): SentMessage =
        SentMessage(
            NormalizedMessage(
                reference = dev.mariusz.sphinx.domain.MessageReference(
                    ScopedConversationReference(
                        workspace = workspace,
                        id = ConversationId("C1"),
                        kind = ConversationKind.PUBLIC_CHANNEL,
                    ),
                    MessageId(messageId),
                ),
                author = UserReference(workspace, UserId("U1"), "Bot"),
                sentAt = java.time.Instant.now(),
                body = "ok",
                permalink = "https://slack.com/archives/C1/p$messageId",
            ),
        )
}