package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference

/**
 * In-process application entry point for messaging use cases.
 *
 * Adapters (MCP, Desktop, command-line tools and tests) call this API rather than
 * implementing provider workflows themselves. Provider-specific browser details stay
 * behind [MessagingConnector], while the same connector authorization and capability
 * checks run regardless of which adapter initiated the operation.
 *
 * The API deliberately accepts typed domain queries/commands. Transport-specific
 * validation and JSON serialization belong to the calling adapter.
 */
class MessagingApplicationApi(
    private val connector: MessagingConnector,
    val workspace: WorkspaceReference,
    val currentUser: UserReference,
    private val reactionProposalService: EmojiReactionProposalService? = null,
) {
    val descriptor: ConnectorDescriptor
        get() = connector.descriptor

    suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        connector.getRecentMessages(query)

    suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        connector.getConversationHistory(query)

    suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution> =
        connector.resolveDestination(query)

    suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        connector.sendMessage(command)

    /**
     * Executes a reaction through the durable single-use proposal lifecycle.
     * Direct connector mutation is intentionally not exposed here: doing so would
     * bypass persisted request-ID replay protection and the cross-instance claim.
     */
    suspend fun modifyReaction(command: EmojiReactionCommand): EmojiReactionProposal =
        checkNotNull(reactionProposalService) {
            "Durable reaction execution is not configured for this application instance."
        }.executeIfAllowlisted(command)
}
