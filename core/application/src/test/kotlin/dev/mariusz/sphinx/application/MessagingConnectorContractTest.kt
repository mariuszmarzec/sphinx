package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class MessagingConnectorContractTest {
    @Test
    fun fakeProviderCanImplementTheSameProviderNeutralReadContract() = runBlocking {
        val connector = FakeReadOnlyConnector()
        val result = connector.getRecentMessages(
            RecentMessagesQuery(workspace = workspace, page = MessagePageRequest(limit = 10)),
        )

        assertEquals(ConnectorResult.Success(MessagePage(emptyList())), result)
        assertEquals("fake-provider", connector.descriptor.provider.id.value)
        assertEquals(setOf(ConnectorCapability.READ_RECENT_MESSAGES), connector.descriptor.capabilities.supported)
    }

    @Test
    fun unsupportedOperationsReturnTypedErrorsBeforeAdapterCodeRuns() = runBlocking {
        val connector = FakeReadOnlyConnector()
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("room-1"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )

        val history = connector.getConversationHistory(ConversationHistoryQuery(conversation))
        val userResolution = connector.resolveDestination(DestinationQuery(workspace, DestinationKind.USER, "Alice"))
        val send = connector.sendMessage(
            SendMessageCommand(
                destination = MessagingDestination.Channel(workspace, conversation.id),
                body = "must not be sent",
                requestId = "request-1",
            ),
        )

        assertEquals(
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.READ_CONVERSATION_HISTORY)),
            history,
        )
        assertEquals(
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.RESOLVE_USERS)),
            userResolution,
        )
        assertEquals(
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES)),
            send,
        )
    }

    @Test
    fun sendCapableConnectorDoesNotInvokeProviderWhenAllowedAuditCannotBePersisted() = runBlocking {
        var providerInvocations = 0
        val connector = FakeSendCapableConnector(
            auditRecorder = OutboundAuditRecorder { throw IllegalStateException("audit store unavailable") },
            providerInvocations = { providerInvocations++ },
        )

        val error = assertFailsWith<OutboundAuditUnavailableException> {
            connector.sendMessage(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("U-1")),
                    body = "never sent",
                    requestId = "request-audit-failure",
                ),
            )
        }

        assertEquals(OutboundOutcome.ALLOWED, error.outcome)
        assertEquals(0, providerInvocations)
    }

    @Test
    fun reactionCapableConnectorCannotUseImplicitNoOpAuditOrDenialSinks() {
        val descriptor = ConnectorDescriptor(
            provider = ProviderReference(ProviderId("fake-provider"), "Fake provider"),
            capabilities = ConnectorCapabilities(setOf(ConnectorCapability.MODIFY_EMOJI_REACTIONS)),
        )

        assertFailsWith<IllegalArgumentException> {
            object : CapabilityAwareMessagingConnector(
                descriptor = descriptor,
                outboundAuditRecorder = OutboundAuditRecorder.NoOp,
                outboundDenialNotifier = OutboundDenialNotifier { },
            ) {}
        }
        assertFailsWith<IllegalArgumentException> {
            object : CapabilityAwareMessagingConnector(
                descriptor = descriptor,
                outboundAuditRecorder = OutboundAuditRecorder { },
                outboundDenialNotifier = OutboundDenialNotifier.NoOp,
            ) {}
        }
    }

    private class FakeSendCapableConnector(
        auditRecorder: OutboundAuditRecorder,
        private val providerInvocations: () -> Unit,
    ) : CapabilityAwareMessagingConnector(
        descriptor = ConnectorDescriptor(
            provider = ProviderReference(ProviderId("fake-provider"), "Fake provider"),
            capabilities = ConnectorCapabilities(setOf(ConnectorCapability.SEND_MESSAGES)),
        ),
        outboundPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("fake-provider://tenant-1/user/U-1")),
        ),
        outboundAuditRecorder = auditRecorder,
        outboundDenialNotifier = OutboundDenialNotifier {
            error("Denial notifications must not run while an allowed-audit write fails")
        },
    ) {
        override suspend fun send(command: SendMessageCommand): ConnectorResult<dev.mariusz.sphinx.domain.SentMessage> {
            providerInvocations()
            error("Provider code must not run when ALLOWED audit persistence fails")
        }
    }

    private class FakeReadOnlyConnector : CapabilityAwareMessagingConnector(
        ConnectorDescriptor(
            provider = ProviderReference(ProviderId("fake-provider"), "Fake provider"),
            capabilities = ConnectorCapabilities(setOf(ConnectorCapability.READ_RECENT_MESSAGES)),
        ),
    ) {
        override suspend fun readRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
            ConnectorResult.Success(MessagePage(emptyList()))

        override suspend fun readConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> {
            error("Unsupported provider code must not be invoked")
        }

        override suspend fun resolve(query: DestinationQuery): ConnectorResult<dev.mariusz.sphinx.domain.DestinationResolution> {
            error("Unsupported provider code must not be invoked")
        }

        override suspend fun send(command: SendMessageCommand): ConnectorResult<dev.mariusz.sphinx.domain.SentMessage> {
            error("Unsupported provider code must not be invoked")
        }
    }

    private companion object {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("fake-provider")),
            id = WorkspaceId("tenant-1"),
        )
    }
}
