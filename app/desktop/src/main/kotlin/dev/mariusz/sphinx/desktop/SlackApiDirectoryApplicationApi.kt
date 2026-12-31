package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry
import dev.mariusz.sphinx.connectors.slack.SlackUserMatchField
import dev.mariusz.sphinx.connectors.slack.SlackUserSearchMatch
import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversation
import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationKind
import dev.mariusz.sphinx.slackapi.directory.SlackApiResolutionStatus
import dev.mariusz.sphinx.slackapi.directory.SlackApiUser
import dev.mariusz.sphinx.slackapi.directory.SlackApiUserMatch
import dev.mariusz.sphinx.slackapi.directory.SlackApiUserMatchField
import dev.mariusz.sphinx.slackapi.directory.SlackApiUserSearchResult
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.history.SlackApiHistoryClient
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * API-mode directory adapter over the same SlackApplicationApi contract used by Playwright.
 * Only directory capabilities are advertised. Other API operations remain explicitly
 * unavailable until their dedicated adapters are implemented; this class never falls back
 * to Playwright.
 */
internal class SlackApiDirectoryApplicationApi(
    private val unavailableApi: SlackApiAuthenticationRequired,
    private val directory: SlackApiDirectoryClient,
    private val history: SlackApiHistoryClient? = null,
    private val clock: Clock = Clock.systemUTC(),
) : SlackApplicationApi by unavailableApi {
    private data class CachedUserSearch(
        val result: SlackApiUserSearchResult,
        val expiresAt: Instant,
    )

    private val recentUserSearches = ConcurrentHashMap<String, CachedUserSearch>()

    override val descriptor = unavailableApi.descriptor.copy(
        capabilities = ConnectorCapabilities(
            supported = buildSet {
                add(ConnectorCapability.RESOLVE_USERS)
                add(ConnectorCapability.RESOLVE_CHANNELS)
                add(ConnectorCapability.RESOLVE_GROUP_DIRECT_MESSAGES)
                if (history != null) {
                    add(ConnectorCapability.READ_CONVERSATION_HISTORY)
                    add(ConnectorCapability.READ_THREADS)
                }
            },
        ),
    )

    override val supportsLiveUserSearch: Boolean = true

    override fun supports(capability: ConnectorCapability): Boolean =
        descriptor.capabilities.supports(capability)

    override suspend fun getConversationHistory(
        query: ConversationHistoryQuery,
    ): ConnectorResult<MessagePage> {
        val historyClient = history
            ?: return failure(
                "SLACK_API_OPERATION_NOT_IMPLEMENTED",
                "Conversation history is not available in this API adapter.",
            )
        return try {
            ConnectorResult.Success(historyClient.readConversationHistory(query))
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (error: IllegalArgumentException) {
            failure("SLACK_HISTORY_INVALID_QUERY", "The Slack history query was invalid.")
        }
    }

    override suspend fun resolveDestination(
        query: DestinationQuery,
    ): ConnectorResult<DestinationResolution> {
        if (query.workspace != workspace) {
            return failure("WORKSPACE_MISMATCH", "The requested directory workspace does not match the selected Slack account.")
        }
        val term = query.searchTerm.trim()
        if (term.isEmpty()) return failure("EMPTY_SEARCH_TERM", "A non-empty Slack directory search term is required.")

        return try {
            when (query.kind) {
                DestinationKind.USER -> {
                    val result = directory.searchUsers(term, query.limit, query.refresh)
                    if (result.status == SlackApiResolutionStatus.INCOMPLETE || !result.isComplete) {
                        return incompleteDirectory()
                    }
                    rememberUserSearch(term, query.limit, result)
                    ConnectorResult.Success(
                        DestinationResolution(
                            candidates = result.matches.map { match -> match.user.toDestination() },
                        ),
                    )
                }

                DestinationKind.CHANNEL -> {
                    val result = directory.searchConversations(
                        query = term,
                        kind = SlackApiConversationKind.CHANNEL,
                        limit = query.limit,
                        refresh = query.refresh,
                    )
                    if (result.status == SlackApiResolutionStatus.INCOMPLETE || !result.isComplete) {
                        return incompleteDirectory()
                    }
                    ConnectorResult.Success(
                        DestinationResolution(
                            candidates = result.conversations.map { it.toChannelDestination() },
                        ),
                    )
                }

                DestinationKind.GROUP_DIRECT_MESSAGE -> {
                    val result = directory.searchConversations(
                        query = term,
                        kind = SlackApiConversationKind.GROUP_DIRECT_MESSAGE,
                        limit = query.limit,
                        refresh = query.refresh,
                    )
                    if (result.status == SlackApiResolutionStatus.INCOMPLETE || !result.isComplete) {
                        return incompleteDirectory()
                    }
                    ConnectorResult.Success(
                        DestinationResolution(
                            candidates = result.conversations.map { it.toGroupDestination() },
                        ),
                    )
                }
            }
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (error: IllegalArgumentException) {
            failure("SLACK_DIRECTORY_INVALID_QUERY", "The Slack directory query was invalid.")
        }
    }

    override suspend fun searchUserDirectory(query: String, limit: Int): List<SlackUserSearchMatch> {
        require(query.isNotBlank())
        require(limit in 1..100)
        val key = searchKey(query, limit)
        val now = clock.instant()
        val cached = recentUserSearches.remove(key)?.takeIf { it.expiresAt.isAfter(now) }
        val result = cached?.result ?: directory.searchUsers(query, limit, refresh = false)
        if (!result.isComplete || result.status == SlackApiResolutionStatus.INCOMPLETE) return emptyList()
        return result.matches.map { it.toSearchMatch(now) }
    }

    private fun rememberUserSearch(
        query: String,
        limit: Int,
        result: SlackApiUserSearchResult,
    ) {
        val now = clock.instant()
        recentUserSearches.entries.removeIf { !it.value.expiresAt.isAfter(now) }
        if (recentUserSearches.size >= MAX_CACHED_USER_SEARCHES) {
            recentUserSearches.keys.take(MAX_CACHED_USER_SEARCHES / 2).forEach(recentUserSearches::remove)
        }
        recentUserSearches[searchKey(query, limit)] = CachedUserSearch(
            result = result,
            expiresAt = now.plus(USER_SEARCH_CACHE_TTL),
        )
    }

    private fun searchKey(query: String, limit: Int): String =
        "${query.trim().lowercase()}|$limit"

    private fun incompleteDirectory(): ConnectorResult.Failure =
        ConnectorResult.Failure(
            ConnectorError.Failed(
                code = "SLACK_DIRECTORY_INCOMPLETE",
                detail = "Slack returned more directory pages than the configured scan bound. Refine the query or raise the directory page limit; the result is not a definitive not-found response.",
                retryable = true,
            ),
        )

    private fun failure(code: String, detail: String): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code = code, detail = detail, retryable = false))

    private fun SlackApiException.toConnectorError(): ConnectorError = when {
        code == SlackApiErrorCode.SLACK_API_ERROR && slackError in HISTORY_INACCESSIBLE_ERRORS ->
            ConnectorError.Failed(
                code = "SLACK_HISTORY_INACCESSIBLE",
                detail = "The selected Slack account cannot read this conversation's history. Check channel membership and the account's history scopes.",
                retryable = false,
            )
        code == SlackApiErrorCode.SLACK_API_ERROR && slackError == "history_direction_unsupported" ->
            ConnectorError.Failed(
                code = "SLACK_HISTORY_DIRECTION_UNSUPPORTED",
                detail = "Slack Web API cursor history supports older-page continuation; use OLDER or provide oldest/latest time bounds.",
                retryable = false,
            )
        else -> when (code) {
        SlackApiErrorCode.AUTHENTICATION_REQUIRED ->
            ConnectorError.AuthenticationRequired("No matching Slack OAuth account is available. Run 'sphinx api login'.")
        SlackApiErrorCode.AUTHENTICATION_FAILED ->
            ConnectorError.AuthenticationRequired("Slack rejected the selected OAuth account. Reconnect it with 'sphinx api login'.")
        SlackApiErrorCode.MISSING_SCOPE ->
            ConnectorError.Failed(
                code = "SLACK_MISSING_SCOPE",
                detail = buildString {
                    append("The selected Slack OAuth account is missing required scope(s)")
                    if (missingScopes.isNotEmpty()) append(": ${missingScopes.sorted().joinToString(", ")}")
                    append(". Reconnect the account with 'sphinx api login' after updating the Slack app scopes.")
                },
                retryable = false,
            )
        SlackApiErrorCode.RATE_LIMITED ->
            ConnectorError.ProviderUnavailable("Slack rate-limited the directory request. Retry after the provider delay.", retryable = true)
        SlackApiErrorCode.TIMEOUT, SlackApiErrorCode.NETWORK_ERROR, SlackApiErrorCode.REQUEST_INTERRUPTED ->
            ConnectorError.ProviderUnavailable("The Slack Web API directory request could not be completed.", retryable = true)
        else -> ConnectorError.Failed(
            code = "SLACK_API_${code.name}",
            detail = message ?: "Slack Web API request failed.",
            retryable = false,
        )
        }
    }

    private fun SlackApiUser.toDestination(): MessagingDestination.User =
        MessagingDestination.User(
            workspace = workspace,
            userId = UserId(id),
            displayName = displayName ?: realName,
            username = username,
        )

    private fun SlackApiConversation.toChannelDestination(): MessagingDestination.Channel =
        MessagingDestination.Channel(
            workspace = workspace,
            conversationId = ConversationId(id),
            displayName = name,
            channelName = name?.trim()?.removePrefix("#")?.trim(),
        )

    private fun SlackApiConversation.toGroupDestination(): MessagingDestination.GroupDirectMessage {
        // Member IDs are authorization evidence only when the provider returned a count and
        // the array proves that every participant is present.
        val completeParticipants = memberIds?.takeIf { members ->
            memberCount != null && members.size == memberCount && members.size >= 2
        }?.map { UserReference(workspace, UserId(it)) }
        return MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId(id),
            displayName = name,
            participants = completeParticipants,
        )
    }

    private fun SlackApiUserMatch.toSearchMatch(now: Instant): SlackUserSearchMatch =
        SlackUserSearchMatch(
            user = SlackUserDirectoryEntry(
                workspaceId = workspace.id.value,
                userId = user.id,
                displayName = user.displayName,
                realName = user.realName,
                username = user.username,
                isBot = user.isBot,
                isDeleted = user.isDeleted,
                isRestricted = user.isRestricted,
                firstSeenAt = now,
                lastSeenAt = now,
                updatedAt = now,
            ),
            matchedFields = matchedFields.mapTo(linkedSetOf()) { field ->
                when (field) {
                    SlackApiUserMatchField.USER_ID -> SlackUserMatchField.USER_ID
                    SlackApiUserMatchField.USERNAME -> SlackUserMatchField.USERNAME
                    SlackApiUserMatchField.DISPLAY_NAME -> SlackUserMatchField.DISPLAY_NAME
                    SlackApiUserMatchField.REAL_NAME -> SlackUserMatchField.REAL_NAME
                    SlackApiUserMatchField.EMAIL -> SlackUserMatchField.EMAIL
                }
            },
            matchType = matchType,
        )

    private companion object {
        const val MAX_CACHED_USER_SEARCHES = 128
        val USER_SEARCH_CACHE_TTL: Duration = Duration.ofSeconds(30)
        val HISTORY_INACCESSIBLE_ERRORS = setOf(
            "channel_not_found",
            "not_in_channel",
            "is_archived",
            "access_denied",
            "restricted_action",
        )
    }
}
