package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class MessagingApplicationApiTest {
    @Test
    fun delegatesTypedOperationsToTheSharedConnector() = runBlocking {
        val connector = RecordingConnector()
        val api = MessagingApplicationApi(connector, workspace, currentUser)
        val recent = RecentMessagesQuery(workspace = workspace, currentUserUser = currentUser)

        assertEquals(ConnectorResult.Success(MessagePage(emptyList())), api.getRecentMessages(recent))
        assertEquals(recent, connector.recentQuery)

        val destinationQuery = DestinationQuery(
            workspace = workspace,
            kind = DestinationKind.USER,
            searchTerm = "MarcuTester",
            refresh = false,
        )
        val resolution = DestinationResolution(emptyList())
        connector.resolution = ConnectorResult.Success(resolution)
        assertEquals(ConnectorResult.Success(resolution), api.resolveDestination(destinationQuery))
        assertEquals(destinationQuery, connector.destinationQuery)

        assertEquals(connector.descriptor, api.descriptor)
        assertEquals(workspace, api.workspace)
        assertEquals(currentUser, api.currentUser)
    }

    private class RecordingConnector : MessagingConnector {
        override val descriptor = ConnectorDescriptor(
            provider = workspace.provider,
            capabilities = ConnectorCapabilities(),
        )
        var recentQuery: RecentMessagesQuery? = null
        var destinationQuery: DestinationQuery? = null
        var resolution: ConnectorResult<DestinationResolution> =
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(
                dev.mariusz.sphinx.domain.ConnectorCapability.RESOLVE_USERS,
            ))

        override suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> {
            recentQuery = query
            return ConnectorResult.Success(MessagePage(emptyList()))
        }

        override suspend fun getConversationHistory(
            query: ConversationHistoryQuery,
        ): ConnectorResult<MessagePage> = ConnectorResult.Success(MessagePage(emptyList()))

        override suspend fun resolveDestination(
            query: DestinationQuery,
        ): ConnectorResult<DestinationResolution> {
            destinationQuery = query
            return resolution
        }

        override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(
                dev.mariusz.sphinx.domain.ConnectorCapability.SEND_MESSAGES,
            ))

        override suspend fun modifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> =
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(
                dev.mariusz.sphinx.domain.ConnectorCapability.MODIFY_EMOJI_REACTIONS,
            ))
    }

    private companion object {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T0TEST"),
        )
        val currentUser = UserReference(workspace, UserId("U0OPERATOR"))
    }
}
