package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.connectors.slack.SlackThreadByPermalinkReadResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsNavigationResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewReadResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewReadStatus
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackUserSearchMatch
import dev.mariusz.sphinx.slackapi.history.SlackApiHistoryClient
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessageSearchQuery
import dev.mariusz.sphinx.domain.MessageSearchPage
import dev.mariusz.sphinx.slackapi.search.SlackApiSearchClient
import dev.mariusz.sphinx.slackapi.search.SlackMessageSearchQuery
import java.time.Instant
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundDecision
import java.time.Instant
import java.time.temporal.ChronoUnit

private fun parseSlackTimestamp(value: String): Instant {
    val seconds = value.substringBefore('.').toLongOrNull() ?: return Instant.EPOCH
    val fraction = value.substringAfter('.', "").padEnd(9, '0').take(9).toLongOrNull() ?: 0L
    return Instant.ofEpochSecond(seconds, fraction)
}

private fun SlackApiSearchPage.toDomain(workspace: WorkspaceReference): MessageSearchPage =
    MessageSearchPage(
        matches = matches.map { match ->
            val kind = when (match.conversationId.firstOrNull()) {
                'D' -> dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE
                'G' -> dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE
                else -> dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL
            }
            val conversation = dev.mariusz.sphinx.domain.ScopedConversationReference(
                workspace = workspace,
                id = dev.mariusz.sphinx.domain.ConversationId(match.conversationId),
                kind = kind,
                displayName = match.conversationName,
                permalink = match.permalink,
            )
            val rootId = match.threadTimestamp?.let { dev.mariusz.sphinx.domain.MessageId(it) }
            val author = match.userId?.let { userId ->
                UserReference(workspace, dev.mariusz.sphinx.domain.UserId(userId), match.username, match.username)
            }
            dev.mariusz.sphinx.domain.MessageSearchMatch(
                conversation = conversation,
                message = dev.mariusz.sphinx.domain.MessageReference(
                    conversation = conversation,
                    id = dev.mariusz.sphinx.domain.MessageId(match.timestamp),
                    threadRootMessageId = rootId,
                ),
                author = author,
                sentAt = parseSlackTimestamp(match.timestamp),
                body = match.text,
                permalink = match.permalink,
                threadRootMessageId = rootId,
                username = match.username,
            )
        },
        page = page,
        pageSize = pageSize,
        totalMatches = totalMatches,
        totalPages = totalPages,
        hasMore = hasMore,
        requestId = requestId,
        providerQuery = slackQuery,
    )

private fun parseSlackTimestamp(value: String): Instant {
    val seconds = value.substringBefore('.').toLongOrNull() ?: return Instant.EPOCH
    val fraction = value.substringAfter('.', "").padEnd(9, '0').take(9).toLongOrNull() ?: 0L
    return Instant.ofEpochSecond(seconds, fraction)
}

/**
 * Stable application-facing Slack contract consumed by the MCP facade.
 *
 * The Playwright and Web API implementations are independent adapters of this interface.
 * MCP handlers must depend on this contract only; they must never branch on the concrete
 * connector or on Playwright/HTTP implementation details.
 */
interface SlackApplicationApi {
    val descriptor: ConnectorDescriptor
    val workspace: WorkspaceReference
    val currentUser: UserReference
    val providerId: String get() = descriptor.provider.id.value
    val supportsLiveUserSearch: Boolean get() = false

    fun supportsThreadSend(): Boolean
    fun supports(capability: ConnectorCapability): Boolean =
        descriptor.capabilities.supports(capability)

    suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage>
    suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage>
    suspend fun searchMessages(query: MessageSearchQuery): ConnectorResult<MessageSearchPage>
    suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<dev.mariusz.sphinx.domain.DestinationResolution>
    suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage>
    suspend fun modifyReaction(command: EmojiReactionCommand): EmojiReactionProposal

    suspend fun readMessageByPermalink(
        permalink: String,
        refresh: Boolean = true,
    ): ConnectorResult<NormalizedMessage>

    suspend fun readThreadByPermalink(permalink: String): ConnectorResult<SlackThreadByPermalinkReadResult>
    suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>>
    suspend fun inspectGlobalThreadsViewNow(): SlackThreadsViewReadResult
    suspend fun navigateGlobalThreadsViewNow(): SlackThreadsNavigationResult?
    suspend fun searchUserDirectory(query: String, limit: Int): List<SlackUserSearchMatch>
    fun outboundDecision(command: SendMessageCommand): OutboundDecision
    fun canPrepareManualApproval(command: SendMessageCommand): Boolean
}

/**
 * Adapter for the existing Playwright connector. Its browser-specific behavior remains
 * independent and unchanged; this class only maps it onto the shared MCP application contract.
 */
class PlaywrightSlackApplicationApi internal constructor(
    private val messaging: MessagingApplicationApi,
    private val connector: SlackMessagingConnector,
) : SlackApplicationApi {
    override val descriptor: ConnectorDescriptor
        get() = messaging.descriptor

    override val workspace: WorkspaceReference
        get() = messaging.workspace

    override val currentUser: UserReference
        get() = messaging.currentUser

    override val providerId: String
        get() = connector.providerReference.id.value

    override val supportsLiveUserSearch: Boolean
        get() = connector.supportsLiveUserSearch

    override fun supportsThreadSend(): Boolean = connector.supportsThreadSend

    override fun supports(capability: ConnectorCapability): Boolean =
        descriptor.capabilities.supports(capability)

    override suspend fun getRecentMessages(query: RecentMessagesQuery) =
        messaging.getRecentMessages(query)

    override suspend fun getConversationHistory(query: ConversationHistoryQuery) =
        messaging.getConversationHistory(query)

    override suspend fun searchMessages(query: MessageSearchQuery): ConnectorResult<MessageSearchPage> =
        ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEARCH_MESSAGES))

    override suspend fun searchMessages(query: MessageSearchQuery): ConnectorResult<MessageSearchPage> =
        ConnectorResult.Failure(
            ConnectorError.UnsupportedCapability(ConnectorCapability.SEARCH_MESSAGES),
        )

    override suspend fun resolveDestination(query: DestinationQuery) =
        messaging.resolveDestination(query)

    override suspend fun sendMessage(command: SendMessageCommand) =
        messaging.sendMessage(command)

    override suspend fun modifyReaction(command: EmojiReactionCommand): EmojiReactionProposal =
        messaging.modifyReaction(command)

    override suspend fun readMessageByPermalink(
        permalink: String,
        refresh: Boolean,
    ): ConnectorResult<NormalizedMessage> =
        connector.readMessageByPermalink(permalink, refresh)

    override suspend fun readThreadByPermalink(permalink: String): ConnectorResult<SlackThreadByPermalinkReadResult> =
        connector.readThreadByPermalink(permalink)

    override suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>> =
        connector.readConversationReadStatesNow()

    override suspend fun inspectGlobalThreadsViewNow(): SlackThreadsViewReadResult =
        connector.inspectGlobalThreadsViewNow()

    override suspend fun navigateGlobalThreadsViewNow(): SlackThreadsNavigationResult? =
        connector.navigateGlobalThreadsViewNow()

    override suspend fun searchUserDirectory(query: String, limit: Int): List<SlackUserSearchMatch> =
        connector.searchUserDirectory(query, limit)

    override fun outboundDecision(command: SendMessageCommand): OutboundDecision =
        connector.outboundDecision(command)

    override fun canPrepareManualApproval(command: SendMessageCommand): Boolean =
        connector.canPrepareManualApproval(command)
}

/**
 * Safe API-mode bootstrap used until OAuth credentials and the Kotlin Slack Web API
 * transport are configured. It deliberately performs no Slack request and every protected
 * operation returns AUTHENTICATION_REQUIRED. This lets the shared MCP catalogue start and
 * report actionable failures without silently using the Playwright browser session.
 */
class SlackApiAuthenticationRequired(
    override val workspace: WorkspaceReference,
    override val currentUser: UserReference,
    private val outboundPolicy: dev.mariusz.sphinx.security.OutboundAuthorizationPolicy,
    private val protectedOperationError: ConnectorError = ConnectorError.AuthenticationRequired(
        "Slack API OAuth is not configured. Run 'sphinx api login'; no Slack request was made.",
    ),
    private val historyClient: SlackApiHistoryClient? = null,
    private val searchClient: SlackApiSearchClient? = null,
) : SlackApplicationApi {
    override val descriptor: ConnectorDescriptor = ConnectorDescriptor(
        provider = workspace.provider,
        capabilities = dev.mariusz.sphinx.domain.ConnectorCapabilities(),
    )

    override fun supportsThreadSend(): Boolean = true

    private fun <T> authenticationRequired(): ConnectorResult<T> =
        ConnectorResult.Failure(protectedOperationError)

    private fun protectedOperationFailureCode(): String = when (val error = protectedOperationError) {
        is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
        is ConnectorError.Failed -> error.code
        else -> "SLACK_API_UNAVAILABLE"
    }

    override suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        authenticationRequired()

    override suspend fun searchMessages(query: MessageSearchQuery): ConnectorResult<MessageSearchPage> =
        searchClient?.let { client ->
            if (!descriptor.capabilities.supports(ConnectorCapability.SEARCH_MESSAGES)) {
                return@let ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEARCH_MESSAGES))
            }
            try {
                ConnectorResult.Success(
                    client.search(
                        SlackMessageSearchQuery(
                            text = query.text,
                            conversationId = query.conversationId?.value,
                            fromUserId = query.fromUserId?.value,
                            toUserId = query.toUserId?.value,
                            after = query.after,
                            before = query.before,
                            on = query.on,
                            threadOnly = query.threadOnly,
                            page = query.page,
                            pageSize = query.pageSize,
                        ),
                    ).toDomain(workspace),
                )
            } catch (error: dev.mariusz.sphinx.slackapi.http.SlackApiException) {
                val mapped = when (error.code) {
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_REQUIRED,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_FAILED ->
                        ConnectorError.AuthenticationRequired("Slack API authentication is required. Run 'sphinx api login'.")
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.MISSING_SCOPE ->
                        ConnectorError.Failed("SLACK_MISSING_SCOPE", "The selected Slack OAuth account is missing the search:read scope.", false)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.RATE_LIMITED ->
                        ConnectorError.ProviderUnavailable("Slack rate-limited the message search request.", true)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.TIMEOUT,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.NETWORK_ERROR,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.REQUEST_INTERRUPTED ->
                        ConnectorError.ProviderUnavailable("Slack message search could not be completed.", true)
                    else -> ConnectorError.Failed(
                        "SLACK_API_${error.code.name}",
                        error.message ?: "Slack message search failed.",
                        false,
                    )
                }
                ConnectorResult.Failure(mapped)
            } catch (_: IllegalArgumentException) {
                ConnectorResult.Failure(
                    ConnectorError.Failed("SLACK_API_INVALID_SEARCH_QUERY", "The Slack message search query was invalid.", false),
                )
            }
        } ?: authenticationRequired()

    override suspend fun searchMessages(query: MessageSearchQuery): ConnectorResult<MessageSearchPage> =
        searchClient?.let { client ->
            if (!supports(ConnectorCapability.SEARCH_MESSAGES)) {
                return@let ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEARCH_MESSAGES))
            }
            try {
                val result = client.search(
                    SlackMessageSearchQuery(
                        text = query.text,
                        conversationId = query.conversationId?.value,
                        fromUserId = query.fromUserId?.value,
                        toUserId = query.toUserId?.value,
                        after = query.after,
                        before = query.before,
                        on = query.on,
                        threadOnly = query.threadOnly,
                        page = query.page,
                        pageSize = query.pageSize,
                    ),
                )
                ConnectorResult.Success(
                    MessageSearchPage(
                        matches = result.matches.map { match ->
                            val kind = when (match.conversationId.firstOrNull()) {
                                'D' -> dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE
                                'G' -> dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE
                                else -> dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL
                            }
                            val conversation = dev.mariusz.sphinx.domain.ScopedConversationReference(
                                workspace = workspace,
                                id = ConversationId(match.conversationId),
                                kind = kind,
                                displayName = match.conversationName,
                                permalink = match.permalink,
                            )
                            val author = match.userId?.let {
                                UserReference(workspace, dev.mariusz.sphinx.domain.UserId(it), match.username, match.username)
                            }
                            val sentAt = parseSlackTimestamp(match.timestamp)
                            val rootId = match.threadTimestamp?.let { dev.mariusz.sphinx.domain.MessageId(it) }
                            dev.mariusz.sphinx.domain.MessageSearchMatch(
                                conversation = conversation,
                                message = dev.mariusz.sphinx.domain.MessageReference(conversation, dev.mariusz.sphinx.domain.MessageId(match.timestamp), rootId),
                                author = author,
                                sentAt = sentAt,
                                body = match.text,
                                permalink = match.permalink,
                                threadRootMessageId = rootId,
                                username = match.username,
                            )
                        },
                        page = result.page,
                        pageSize = result.pageSize,
                        totalMatches = result.totalMatches,
                        totalPages = result.totalPages,
                        hasMore = result.hasMore,
                        requestId = result.requestId,
                        providerQuery = result.slackQuery,
                    ),
                )
            } catch (error: dev.mariusz.sphinx.slackapi.http.SlackApiException) {
                val mapped = when (error.code) {
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_REQUIRED,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_FAILED ->
                        ConnectorError.AuthenticationRequired("Slack API authentication is required. Run 'sphinx api login'.")
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.MISSING_SCOPE ->
                        ConnectorError.Failed("SLACK_MISSING_SCOPE", "The selected Slack OAuth account is missing the search:read scope.", false)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.RATE_LIMITED ->
                        ConnectorError.ProviderUnavailable("Slack rate-limited the message search request.", true)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.TIMEOUT,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.NETWORK_ERROR,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.REQUEST_INTERRUPTED ->
                        ConnectorError.ProviderUnavailable("Slack message search could not be completed.", true)
                    else -> ConnectorError.Failed("SLACK_API_${error.code.name}", error.message ?: "Slack message search failed.", false)
                }
                ConnectorResult.Failure(mapped)
            } catch (_: IllegalArgumentException) {
                ConnectorResult.Failure(ConnectorError.Failed("SLACK_API_INVALID_SEARCH_QUERY", "The Slack message search query was invalid.", false))
            }
        } ?: authenticationRequired()


    override suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        historyClient?.let { client ->
            try {
                ConnectorResult.Success(client.readConversationHistory(query))
            } catch (error: dev.mariusz.sphinx.slackapi.http.SlackApiException) {
                val mapped = when (error.code) {
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_REQUIRED,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.AUTHENTICATION_FAILED ->
                        ConnectorError.AuthenticationRequired("Slack API authentication is required. Run 'sphinx api login'.")
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.MISSING_SCOPE ->
                        ConnectorError.Failed("SLACK_MISSING_SCOPE", "The selected Slack OAuth account is missing required history scopes.", false)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.RATE_LIMITED ->
                        ConnectorError.ProviderUnavailable("Slack rate-limited the history request.", true)
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.TIMEOUT,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.NETWORK_ERROR,
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.REQUEST_INTERRUPTED ->
                        ConnectorError.ProviderUnavailable("Slack history request could not be completed.", true)
                    else -> ConnectorError.Failed(
                        "SLACK_API_${error.code.name}",
                        error.message ?: "Slack history request failed.",
                        false,
                    )
                }
                ConnectorResult.Failure(mapped)
            } catch (_: IllegalArgumentException) {
                ConnectorResult.Failure(
                    ConnectorError.Failed("SLACK_API_INVALID_HISTORY_QUERY", "The Slack history query was invalid.", false),
                )
            }
        } ?: authenticationRequired()

    override suspend fun resolveDestination(
        query: DestinationQuery,
    ): ConnectorResult<dev.mariusz.sphinx.domain.DestinationResolution> =
        authenticationRequired()

    override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        authenticationRequired()

    override suspend fun modifyReaction(command: EmojiReactionCommand): EmojiReactionProposal {
        val conversation = command.message.conversation
        val now = Instant.now()
        val destination = "${conversation.workspace.provider.id.value}://${conversation.workspace.id.value}/conversation/${conversation.id.value}"
        return EmojiReactionProposal(
            requestId = command.requestId,
            status = EmojiReactionProposalStatus.DENIED,
            message = command.message,
            canonicalDestination = destination,
            emoji = command.emoji,
            action = command.action,
            preparedAt = now,
            expiresAt = now.plus(5, ChronoUnit.MINUTES),
            denialReason = protectedOperationFailureCode(),
            failureCode = protectedOperationFailureCode(),
            terminalAt = now,
        )
    }

    override suspend fun readMessageByPermalink(
        permalink: String,
        refresh: Boolean,
    ): ConnectorResult<NormalizedMessage> = authenticationRequired()

    override suspend fun readThreadByPermalink(permalink: String): ConnectorResult<SlackThreadByPermalinkReadResult> =
        authenticationRequired()

    override suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>> =
        authenticationRequired()

    override suspend fun inspectGlobalThreadsViewNow(): SlackThreadsViewReadResult =
        SlackThreadsViewReadResult(SlackThreadsViewReadStatus.VIEW_UNAVAILABLE)

    override suspend fun navigateGlobalThreadsViewNow(): SlackThreadsNavigationResult? = null

    override suspend fun searchUserDirectory(query: String, limit: Int): List<SlackUserSearchMatch> =
        emptyList()

    override fun outboundDecision(command: SendMessageCommand): OutboundDecision =
        outboundPolicy.evaluate(command)

    override fun canPrepareManualApproval(command: SendMessageCommand): Boolean = false
}
