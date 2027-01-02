package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry
import dev.mariusz.sphinx.connectors.slack.SlackUserMatchField
import dev.mariusz.sphinx.connectors.slack.SlackUserSearchMatch
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadState
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateSnapshot
import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference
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
import dev.mariusz.sphinx.slackapi.search.SlackApiSearchClient
import dev.mariusz.sphinx.slackapi.search.SlackMessageSearchQuery
import dev.mariusz.sphinx.slackapi.unread.SlackApiUnreadClient
import dev.mariusz.sphinx.slackapi.features.SlackApiWorkspaceFeaturesClient
import dev.mariusz.sphinx.slackapi.features.SlackApiTodoStatus
import dev.mariusz.sphinx.slackapi.features.SlackApiTodoSort
import dev.mariusz.sphinx.slackapi.features.SlackApiSortDirection
import dev.mariusz.sphinx.domain.PersonalTodo
import dev.mariusz.sphinx.domain.PersonalTodoListQuery
import dev.mariusz.sphinx.domain.PersonalTodoPage
import dev.mariusz.sphinx.domain.PersonalTodoSort
import dev.mariusz.sphinx.domain.PersonalTodoStatus
import dev.mariusz.sphinx.domain.SlackSortDirection
import dev.mariusz.sphinx.domain.SlackUserGroup
import dev.mariusz.sphinx.domain.SlackUserGroupListQuery
import dev.mariusz.sphinx.domain.SlackUserGroupPage
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * API-mode directory and optional outbound adapter over the same SlackApplicationApi contract
 * used by Playwright. Mutations are exposed only when their explicit API-mode flags are enabled;
 * every enabled mutation is delegated to MessagingApplicationApi and its shared authorization,
 * audit and durable reaction-proposal services. This class never falls back to Playwright.
 */
internal class SlackApiDirectoryApplicationApi(
    private val unavailableApi: SlackApiAuthenticationRequired,
    private val directory: SlackApiDirectoryClient,
    private val history: SlackApiHistoryClient? = null,
    private val search: SlackApiSearchClient? = null,
    private val outboundMessaging: MessagingApplicationApi? = null,
    private val unread: SlackApiUnreadClient? = null,
    private val workspaceFeatures: SlackApiWorkspaceFeaturesClient? = null,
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
                if (search != null) add(ConnectorCapability.SEARCH_MESSAGES)
                outboundMessaging?.descriptor?.capabilities?.supported?.let(::addAll)
                if (unread != null) add(ConnectorCapability.READ_UNREAD_STATE)
                if (workspaceFeatures != null) {
                    add(ConnectorCapability.READ_SAVED_ITEMS)
                    add(ConnectorCapability.READ_USER_GROUPS)
                }
            },
        ),
    )

    override val supportsLiveUserSearch: Boolean = true

    override fun supportsThreadSend(): Boolean =
        outboundMessaging?.descriptor?.capabilities?.supports(ConnectorCapability.SEND_MESSAGES) == true

    override suspend fun getConversationHistory(
        query: dev.mariusz.sphinx.domain.ConversationHistoryQuery,
    ): ConnectorResult<dev.mariusz.sphinx.domain.MessagePage> {
        val client = history ?: return unavailableApi.getConversationHistory(query)
        if (query.conversation.workspace != workspace) {
            return failure("WORKSPACE_MISMATCH", "The requested history workspace does not match the selected Slack account.")
        }
        return try {
            ConnectorResult.Success(client.readConversationHistory(query))
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_HISTORY_QUERY", "The Slack history query was invalid.")
        }
    }

    override suspend fun sendMessage(
        command: dev.mariusz.sphinx.domain.SendMessageCommand,
    ): ConnectorResult<dev.mariusz.sphinx.domain.SentMessage> =
        outboundMessaging?.sendMessage(command)
            ?: ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))

    override suspend fun modifyReaction(
        command: dev.mariusz.sphinx.domain.EmojiReactionCommand,
    ): dev.mariusz.sphinx.application.EmojiReactionProposal {
        val messaging = outboundMessaging
        return if (messaging != null &&
            messaging.descriptor.capabilities.supports(ConnectorCapability.MODIFY_EMOJI_REACTIONS)
        ) {
            messaging.modifyReaction(command)
        } else {
            unavailableApi.modifyReaction(command)
        }
    }

    override suspend fun searchMessages(
        query: dev.mariusz.sphinx.domain.MessageSearchQuery,
    ): ConnectorResult<dev.mariusz.sphinx.domain.MessageSearchPage> {
        val client = search ?: return unavailableApi.searchMessages(query)
        if (!supports(ConnectorCapability.SEARCH_MESSAGES)) {
            return ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEARCH_MESSAGES))
        }
        return try {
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
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_SEARCH_QUERY", "The Slack message search query was invalid.")
        }
    }

    override suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>> {
        val client = unread ?: return unavailableApi.readConversationReadStatesNow()
        return try {
            val inventory = client.readUnreadInventory()
            ConnectorResult.Success(inventory.conversations.map { item ->
                SlackConversationReadStateSnapshot(
                    conversationId = item.conversationId,
                    conversationName = item.name,
                    conversationKind = when (item.kind) {
                        SlackApiConversationKind.DIRECT_MESSAGE -> dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE
                        SlackApiConversationKind.GROUP_DIRECT_MESSAGE -> dev.mariusz.sphinx.domain.ConversationKind.GROUP_DIRECT_MESSAGE
                        SlackApiConversationKind.CHANNEL -> if (item.conversationId.startsWith("G")) {
                            dev.mariusz.sphinx.domain.ConversationKind.PRIVATE_CHANNEL
                        } else {
                            dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL
                        }
                    },
                    readState = when (item.readState) {
                        dev.mariusz.sphinx.domain.MessageReadState.READ -> SlackConversationReadState.READ
                        dev.mariusz.sphinx.domain.MessageReadState.UNREAD -> SlackConversationReadState.UNREAD
                        dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN -> SlackConversationReadState.UNKNOWN
                    },
                )
            })
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_UNREAD_QUERY", "The Slack unread-state query was invalid.")
        }
    }
    override suspend fun listPersonalTodos(query: PersonalTodoListQuery): ConnectorResult<PersonalTodoPage> {
        val client = workspaceFeatures ?: return unavailableApi.listPersonalTodos(query)
        return try {
            val page = client.listTodos(
                status = when (query.status) {
                    PersonalTodoStatus.PENDING -> SlackApiTodoStatus.PENDING
                    PersonalTodoStatus.COMPLETED -> SlackApiTodoStatus.COMPLETED
                    PersonalTodoStatus.SNOOZED -> SlackApiTodoStatus.SNOOZED
                    PersonalTodoStatus.ALL -> SlackApiTodoStatus.ALL
                },
                sortBy = when (query.sortBy) {
                    PersonalTodoSort.DATE_DUE -> SlackApiTodoSort.DATE_DUE
                    PersonalTodoSort.DATE_CREATED -> SlackApiTodoSort.DATE_CREATED
                },
                sortDirection = when (query.sortDirection) {
                    SlackSortDirection.ASC -> SlackApiSortDirection.ASC
                    SlackSortDirection.DESC -> SlackApiSortDirection.DESC
                },
                pageSize = query.pageSize,
                cursor = query.cursor,
            )
            ConnectorResult.Success(
                PersonalTodoPage(
                    todos = page.todos.map { todo ->
                        PersonalTodo(
                            id = todo.id,
                            title = todo.title,
                            status = todo.status,
                            dateCreated = todo.dateCreated,
                            dateDue = todo.dateDue,
                            dateCompleted = todo.dateCompleted,
                            dateSnoozedUntil = todo.dateSnoozedUntil,
                            sourceType = todo.sourceType,
                            channelId = todo.channelId,
                            messageTimestamp = todo.messageTimestamp,
                            fileId = todo.fileId,
                            permalink = todo.permalink,
                        )
                    },
                    isComplete = page.isComplete,
                    nextCursor = page.nextCursor,
                    pagesFetched = page.pagesFetched,
                ),
            )
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_TODO_QUERY", "The Slack personal to-do query was invalid.")
        }
    }

    override suspend fun listUserGroups(query: SlackUserGroupListQuery): ConnectorResult<SlackUserGroupPage> {
        val client = workspaceFeatures ?: return unavailableApi.listUserGroups(query)
        return try {
            val page = client.listUserGroups(
                includeDisabled = query.includeDisabled,
                includeUsers = query.includeUsers,
                includeCount = query.includeCount,
            )
            ConnectorResult.Success(
                SlackUserGroupPage(
                    groups = page.groups.map { group ->
                        SlackUserGroup(
                            id = group.id,
                            teamId = group.teamId,
                            name = group.name,
                            description = group.description,
                            handle = group.handle,
                            isDisabled = group.isDisabled,
                            isExternal = group.isExternal,
                            userCount = group.userCount,
                            memberIds = group.memberIds,
                            createdAt = group.createdAt,
                            updatedAt = group.updatedAt,
                        )
                    },
                    isComplete = page.isComplete,
                    nextCursor = page.nextCursor,
                    pagesFetched = page.pagesFetched,
                ),
            )
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_USER_GROUP_QUERY", "The Slack user-group query was invalid.")
        }
    }

    override suspend fun listUserGroupMembers(userGroupId: String): ConnectorResult<List<String>> {
        val client = workspaceFeatures ?: return unavailableApi.listUserGroupMembers(userGroupId)
        return try {
            ConnectorResult.Success(client.listUserGroupMembers(userGroupId).sorted())
        } catch (error: SlackApiException) {
            ConnectorResult.Failure(error.toConnectorError())
        } catch (_: IllegalArgumentException) {
            failure("SLACK_API_INVALID_USER_GROUP_ID", "A valid Slack user-group ID is required.")
        }
    }

    override fun supports(capability: ConnectorCapability): Boolean =
        descriptor.capabilities.supports(capability)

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

    private fun dev.mariusz.sphinx.slackapi.search.SlackMessageSearchPage.toDomain(
        workspace: WorkspaceReference,
    ): dev.mariusz.sphinx.domain.MessageSearchPage =
        dev.mariusz.sphinx.domain.MessageSearchPage(
            matches = matches.map { match ->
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
                val root = match.threadTimestamp?.let { dev.mariusz.sphinx.domain.MessageId(it) }
                val author = match.userId?.let { UserReference(workspace, UserId(it), match.username, match.username) }
                dev.mariusz.sphinx.domain.MessageSearchMatch(
                    conversation = conversation,
                    message = dev.mariusz.sphinx.domain.MessageReference(
                        conversation,
                        dev.mariusz.sphinx.domain.MessageId(match.timestamp),
                        root,
                    ),
                    author = author,
                    sentAt = parseSearchTimestamp(match.timestamp),
                    body = match.text,
                    permalink = match.permalink,
                    threadRootMessageId = root,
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

    private fun parseSearchTimestamp(value: String): Instant {
        val seconds = value.substringBefore('.').toLongOrNull() ?: return Instant.EPOCH
        val fraction = value.substringAfter('.', "").padEnd(9, '0').take(9).toLongOrNull() ?: 0L
        return Instant.ofEpochSecond(seconds, fraction)
    }

    private fun SlackApiException.toConnectorError(): ConnectorError = when (code) {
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
            detail = message ?: "Slack Web API directory request failed.",
            retryable = false,
        )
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
    }
}
