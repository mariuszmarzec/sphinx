package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.connectors.slack.SlackThreadByPermalinkReadResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsNavigationResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewReadResult
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackUserSearchMatch
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.security.OutboundDecision

/**
 * The single in-process Slack application entry point used by MCP, Desktop and local E2E.
 *
 * Provider-neutral messaging operations are delegated to [MessagingApplicationApi]. Slack UI
 * capabilities that have no provider-neutral domain equivalent yet (people directory, permalinks,
 * read-state and global Threads) are intentionally kept behind this same facade rather than
 * being called by transports or test runners directly on [SlackMessagingConnector].
 */
class SlackApplicationApi internal constructor(
    private val messaging: MessagingApplicationApi,
    private val connector: SlackMessagingConnector,
) {
    val descriptor: ConnectorDescriptor
        get() = messaging.descriptor

    val workspace: WorkspaceReference
        get() = messaging.workspace

    val currentUser: UserReference
        get() = messaging.currentUser

    val providerId: String
        get() = connector.providerReference.id.value

    val supportsLiveUserSearch: Boolean
        get() = connector.supportsLiveUserSearch

    fun supportsThreadSend(): Boolean = connector.supportsThreadSend

    fun supports(capability: ConnectorCapability): Boolean =
        descriptor.capabilities.supports(capability)

    suspend fun getRecentMessages(query: dev.mariusz.sphinx.domain.RecentMessagesQuery) =
        messaging.getRecentMessages(query)

    suspend fun getConversationHistory(query: dev.mariusz.sphinx.domain.ConversationHistoryQuery) =
        messaging.getConversationHistory(query)

    suspend fun resolveDestination(query: dev.mariusz.sphinx.domain.DestinationQuery) =
        messaging.resolveDestination(query)

    suspend fun sendMessage(command: SendMessageCommand) =
        messaging.sendMessage(command)

    suspend fun modifyReaction(command: EmojiReactionCommand): EmojiReactionProposal =
        messaging.modifyReaction(command)

    suspend fun readMessageByPermalink(
        permalink: String,
        refresh: Boolean = true,
    ): ConnectorResult<NormalizedMessage> =
        connector.readMessageByPermalink(permalink, refresh)

    suspend fun readThreadByPermalink(permalink: String): ConnectorResult<SlackThreadByPermalinkReadResult> =
        connector.readThreadByPermalink(permalink)

    suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>> =
        connector.readConversationReadStatesNow()

    suspend fun inspectGlobalThreadsViewNow(): SlackThreadsViewReadResult =
        connector.inspectGlobalThreadsViewNow()

    suspend fun navigateGlobalThreadsViewNow(): SlackThreadsNavigationResult? =
        connector.navigateGlobalThreadsViewNow()

    suspend fun searchUserDirectory(query: String, limit: Int): List<SlackUserSearchMatch> =
        connector.searchUserDirectory(query, limit)

    fun outboundDecision(command: SendMessageCommand): OutboundDecision =
        connector.outboundDecision(command)

    fun canPrepareManualApproval(command: SendMessageCommand): Boolean =
        connector.canPrepareManualApproval(command)
}
