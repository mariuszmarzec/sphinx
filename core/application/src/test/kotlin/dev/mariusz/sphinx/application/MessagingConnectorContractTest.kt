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
