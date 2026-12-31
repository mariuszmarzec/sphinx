package dev.mariusz.sphinx.slackapi.directory

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.slackapi.http.SlackApiError
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiOperation
import dev.mariusz.sphinx.slackapi.http.SlackApiRequest
import dev.mariusz.sphinx.slackapi.http.SlackApiResult
import dev.mariusz.sphinx.slackapi.http.SlackCursorPaginator
import dev.mariusz.sphinx.slackapi.http.SlackPaginationResult
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.util.Locale

enum class SlackConversationType(val apiValue: String) {
    PUBLIC_CHANNEL("public_channel"),
    PRIVATE_CHANNEL("private_channel"),
    DIRECT_MESSAGE("im"),
    GROUP_DIRECT_MESSAGE("mpim"),
}

enum class SlackUserMatchField {
    USER_ID,
    USERNAME,
    DISPLAY_NAME,
    REAL_NAME,
    EMAIL,
}

enum class SlackUserMatchType(val rank: Int) {
    EXACT(0),
    PREFIX(1),
    CONTAINS(2),
}

data class SlackDirectoryUser(
    val id: String,
    val username: String?,
    val displayName: String?,
    val realName: String?,
    val email: String?,
    val isBot: Boolean?,
    val isDeleted: Boolean?,
    val isRestricted: Boolean?,
    val isUltraRestricted: Boolean?,
) {
    fun toUserReference(workspace: WorkspaceReference): UserReference =
        UserReference(
            workspace = workspace,
            id = UserId(id),
            displayName = displayName ?: realName ?: username,
            username = username,
        )
}

data class SlackUserSearchMatch(
    val user: SlackDirectoryUser,
    val matchedFields: Set<SlackUserMatchField>,
    val matchType: SlackUserMatchType,
)

data class SlackDirectoryPage<T>(
    val items: List<T>,
    val pagesFetched: Int,
    val complete: Boolean,
    val nextCursor: String? = null,
    val error: SlackApiError? = null,
)

data class SlackUserSearchResult(
    val candidates: List<SlackUserSearchMatch>,
    val complete: Boolean,
    val pagesFetched: Int,
    val nextCursor: String? = null,
    val error: SlackApiError? = null,
)

data class SlackConversationOpenResult(
    val conversation: ScopedConversationReference,
    val isNew: Boolean?,
)

data class SlackConversationDirectoryEntry(
    val reference: ScopedConversationReference,
    val isArchived: Boolean,
    val isMember: Boolean?,
    val memberCount: Int?,
    val peerUserId: String? = null,
)

/**
 * Slack user/conversation directory built only on documented Web API methods.
 *
 * Search returns candidates rather than selecting a winner. IDs remain the canonical identity;
 * display names, usernames, channel names and email addresses are search metadata only.
 */
class SlackDirectoryService(
    private val client: SlackWebApiClient,
    private val workspace: WorkspaceReference,
    private val currentUser: UserReference,
    private val paginator: SlackCursorPaginator = SlackCursorPaginator(client),
    private val directoryCacheTtl: Duration = Duration.ofSeconds(60),
    private val pageSize: Int = 200,
) {
    private val workspaceKey = "§{workspace.id.value}:§{currentUser.id.value}"

    init {
        require(currentUser.workspace == workspace) {
            "Slack directory operator must belong to the configured workspace."
        }
        require(pageSize in 1..200) { "Slack directory page size must be between 1 and 200." }
        require(!directoryCacheTtl.isNegative && !directoryCacheTtl.isZero) {
            "Slack directory cache TTL must be positive."
        }
    }

    fun listUsers(
        includeDeleted: Boolean = false,
        maxPages: Int = 100,
    ): SlackDirectoryPage<SlackDirectoryUser> {
        val page = paginator.collectAll(
            workspaceKey = workspaceKey,
            method = "users.list",
            pageSize = pageSize,
            cacheTtl = directoryCacheTtl,
            itemsField = "members",
            decodeItem = ::decodeUser,
        )
        val filtered = if (includeDeleted) page.items else page.items.filterNot { it.isDeleted == true }
        return page.toDirectoryPage(filtered)
    }

    fun searchUsers(
        query: String,
        limit: Int = 20,
        includeDeleted: Boolean = false,
        maxPages: Int = 100,
    ): SlackUserSearchResult {
        require(query.isNotBlank()) { "Slack user search query must not be blank." }
        require(limit in 1..100) { "Slack user search limit must be between 1 and 100." }

        val normalizedQuery = normalize(query)
        val page = listUsers(includeDeleted = includeDeleted, maxPages = maxPages)
        val exactIdQuery = USER_ID_PATTERN.matches(query.trim())
        val matches = page.items.mapNotNull { user ->
            val fields = linkedSetOf<SlackUserMatchField>()
            val ranks = mutableListOf<Int>()

            fun match(value: String?, field: SlackUserMatchField, fieldRank: Int) {
                val normalizedValue = value?.let(::normalize)?.takeIf(String::isNotBlank) ?: return
                val matchType = when {
                    normalizedValue == normalizedQuery -> SlackUserMatchType.EXACT
                    !exactIdQuery && normalizedValue.startsWith(normalizedQuery) -> SlackUserMatchType.PREFIX
                    !exactIdQuery && normalizedValue.contains(normalizedQuery) -> SlackUserMatchType.CONTAINS
                    else -> null
                } ?: return
                fields += field
                ranks += matchType.rank * 10 + fieldRank
            }

            match(user.id, SlackUserMatchField.USER_ID, 0)
            if (!exactIdQuery) {
                match(user.username, SlackUserMatchField.USERNAME, 1)
                match(user.displayName, SlackUserMatchField.DISPLAY_NAME, 2)
                match(user.realName, SlackUserMatchField.REAL_NAME, 3)
                match(user.email, SlackUserMatchField.EMAIL, 4)
            }
            if (fields.isEmpty()) null
            else SlackUserSearchMatch(
                user = user,
                matchedFields = fields,
                matchType = SlackUserMatchType.entries.first { it.rank == (ranks.minOrNull()!! / 10) },
            ) to ranks.minOrNull()!!
        }.sortedWith(
            compareBy<Pair<SlackUserSearchMatch, Int>> { it.second }
                .thenBy { it.first.user.displayName ?: it.first.user.realName ?: it.first.user.username ?: it.first.user.id },
        ).take(limit).map { it.first }

        return SlackUserSearchResult(
            candidates = matches,
            complete = page.complete,
            pagesFetched = page.pagesFetched,
            nextCursor = page.nextCursor,
            error = page.error,
        )
    }

    fun listConversations(
        types: Set<SlackConversationType> = SlackConversationType.entries.toSet(),
        includeArchived: Boolean = false,
        maxPages: Int = 100,
    ): SlackDirectoryPage<SlackConversationDirectoryEntry> {
        require(types.isNotEmpty()) { "At least one Slack conversation type must be requested." }
        val parameters = JsonObject(
            buildMap {
                put("types", JsonPrimitive(types.sortedBy { it.apiValue }.joinToString(",") { it.apiValue }))
                put("exclude_archived", JsonPrimitive(!includeArchived))
            },
        )
        val page = paginator.collectAll(
            workspaceKey = workspaceKey,
            method = "conversations.list",
            initialParameters = parameters,
            pageSize = pageSize,
            cacheTtl = directoryCacheTtl,
            itemsField = "channels",
            decodeItem = ::decodeConversation,
        )
        val filtered = if (includeArchived) page.items else page.items.filterNot { it.isArchived }
        return page.toDirectoryPage(filtered)
    }

    fun listConversationMembers(
        conversationId: String,
        maxPages: Int = 100,
    ): SlackDirectoryPage<UserReference> {
        require(conversationId.isNotBlank()) { "Slack conversation ID must not be blank." }
        val parameters = JsonObject(mapOf("channel" to JsonPrimitive(conversationId)))
        val page = paginator.collectAll(
            workspaceKey = workspaceKey,
            method = "conversations.members",
            initialParameters = parameters,
            pageSize = pageSize,
            cacheTtl = directoryCacheTtl,
            itemsField = "members",
            decodeItem = { element ->
                val userId = element.jsonPrimitive.content
                require(USER_ID_PATTERN.matches(userId)) { "Slack returned an invalid participant ID." }
                UserReference(workspace, UserId(userId))
            },
        )
        return page.toDirectoryPage()
    }

    fun readGroupParticipants(conversation: ScopedConversationReference): SlackDirectoryPage<UserReference> {
        require(conversation.workspace == workspace) { "Slack conversation belongs to another workspace." }
        require(conversation.kind == ConversationKind.GROUP_DIRECT_MESSAGE) {
            "Participant enumeration is supported only for group direct messages."
        }
        return listConversationMembers(conversation.id.value)
    }

    /**
     * Resolve user IDs, usernames, display names, real names and email addresses to candidates.
     * An incomplete directory is an error rather than a false empty/unique result.
     */
    fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution> {
        if (query.workspace != workspace) {
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "WORKSPACE_MISMATCH",
                    detail = "Destination resolution was requested for a different Slack workspace.",
                ),
            )
        }
        return when (query.kind) {
            DestinationKind.USER -> {
                val result = searchUsers(query.searchTerm, limit = query.limit)
                if (!result.complete) return incompleteDirectoryFailure(result.error)
                ConnectorResult.Success(
                    DestinationResolution(
                        result.candidates.map { match ->
                            MessagingDestination.User(
                                workspace = workspace,
                                userId = UserId(match.user.id),
                                displayName = match.user.displayName ?: match.user.realName ?: match.user.username,
                                username = match.user.username,
                            )
                        },
                    ),
                )
            }
            DestinationKind.CHANNEL -> {
                val result = listConversations(
                    types = setOf(SlackConversationType.PUBLIC_CHANNEL, SlackConversationType.PRIVATE_CHANNEL),
                )
                if (!result.complete) return incompleteDirectoryFailure(result.error)
                val candidates = result.items.filter { entry ->
                    matchesName(query.searchTerm, entry.reference.displayName)
                }.take(query.limit).map { entry ->
                    MessagingDestination.Channel(
                        workspace = workspace,
                        conversationId = entry.reference.id,
                        displayName = entry.reference.displayName,
                        channelName = entry.reference.displayName,
                    )
                }
                ConnectorResult.Success(DestinationResolution(candidates))
            }
            DestinationKind.GROUP_DIRECT_MESSAGE -> {
                val result = listConversations(types = setOf(SlackConversationType.GROUP_DIRECT_MESSAGE))
                if (!result.complete) return incompleteDirectoryFailure(result.error)
                val candidates = result.items.filter { entry ->
                    matchesName(query.searchTerm, entry.reference.displayName) ||
                        entry.reference.id.value.equals(query.searchTerm.trim(), ignoreCase = true)
                }.take(query.limit).map { entry ->
                    MessagingDestination.GroupDirectMessage(
                        workspace = workspace,
                        conversationId = entry.reference.id,
                        displayName = entry.reference.displayName,
                        participants = entry.reference.participants,
                    )
                }
                ConnectorResult.Success(DestinationResolution(candidates))
            }
        }
    }

    fun openDirectMessage(user: UserReference): SlackDirectoryOpenResult {
        if (user.workspace != workspace) {
            return SlackDirectoryOpenResult.Failure(
                SlackApiError(
                    code = SlackApiErrorCode.SLACK_API_ERROR,
                    message = "Cannot open a Slack direct message for a user in another workspace.",
                ),
            )
        }
        if (!USER_ID_PATTERN.matches(user.id.value) || user.id == currentUser.id) {
            return SlackDirectoryOpenResult.Failure(
                SlackApiError(
                    code = SlackApiErrorCode.SLACK_API_ERROR,
                    message = "A direct message requires another exact Slack user ID.",
                ),
            )
        }
        return openConversation(listOf(user.id.value))
    }

    fun openGroupDirectMessage(participants: List<UserReference>): SlackDirectoryOpenResult {
        if (participants.size !in 2..8) {
            return SlackDirectoryOpenResult.Failure(
                SlackApiError(
                    code = SlackApiErrorCode.SLACK_API_ERROR,
                    message = "A Slack group direct message requires between two and eight other participants.",
                ),
            )
        }
        if (participants.any { it.workspace != workspace }) {
            return SlackDirectoryOpenResult.Failure(
                SlackApiError(
                    code = SlackApiErrorCode.SLACK_API_ERROR,
                    message = "All Slack group participants must belong to the configured workspace.",
                ),
            )
        }
        val ids = participants.map { it.id.value }
        if (ids.any { !USER_ID_PATTERN.matches(it) } ||
            ids.contains(currentUser.id.value) ||
            ids.distinct().size != ids.size
        ) {
            return SlackDirectoryOpenResult.Failure(
                SlackApiError(
                    code = SlackApiErrorCode.SLACK_API_ERROR,
                    message = "Slack group participants must be unique, exact user IDs other than the current user.",
                ),
            )
        }
        return openConversation(ids)
    }

    private fun openConversation(userIds: List<String>): SlackDirectoryOpenResult {
        val response = client.execute(
            SlackApiRequest(
                method = "conversations.open",
                workspaceKey = workspaceKey,
                operation = SlackApiOperation.WRITE,
                parameters = JsonObject(
                    mapOf(
                        "users" to JsonPrimitive(userIds.joinToString(",")),
                        "return_im" to JsonPrimitive(true),
                    ),
                ),
            ),
        )
        return when (response) {
            is SlackApiResult.Failure -> SlackDirectoryOpenResult.Failure(response.error)
            is SlackApiResult.Success -> {
                val channel = response.body.obj("channel")
                    ?: return SlackDirectoryOpenResult.Failure(
                        invalidResponse("Slack conversations.open response did not contain a channel object."),
                    )
                val reference = runCatching { decodeConversation(channel).reference }.getOrElse {
                    return SlackDirectoryOpenResult.Failure(
                        invalidResponse("Slack conversations.open returned an invalid conversation object."),
                    )
                }
                val expectedKind = if (userIds.size == 1) ConversationKind.DIRECT_MESSAGE else ConversationKind.GROUP_DIRECT_MESSAGE
                if (reference.kind != expectedKind) {
                    return SlackDirectoryOpenResult.Failure(
                        invalidResponse("Slack returned a conversation with an unexpected type."),
                    )
                }
                SlackDirectoryOpenResult.Success(
                    SlackConversationOpenResult(
                        conversation = reference,
                        isNew = response.body.boolean("no_op")?.not(),
                    ),
                )
            }
        }
    }

    private fun decodeUser(element: kotlinx.serialization.json.JsonElement): SlackDirectoryUser {
        val obj = element.jsonObject
        val profile = obj.obj("profile")
        return SlackDirectoryUser(
            id = obj.requiredString("id").also { require(USER_ID_PATTERN.matches(it)) },
            username = obj.string("name"),
            displayName = profile?.string("display_name_normalized")?.takeIf(String::isNotBlank)
                ?: profile?.string("display_name")?.takeIf(String::isNotBlank),
            realName = profile?.string("real_name_normalized")?.takeIf(String::isNotBlank)
                ?: profile?.string("real_name")?.takeIf(String::isNotBlank)
                ?: obj.string("real_name"),
            email = profile?.string("email"),
            isBot = obj.boolean("is_bot"),
            isDeleted = obj.boolean("deleted"),
            isRestricted = obj.boolean("is_restricted"),
            isUltraRestricted = obj.boolean("is_ultra_restricted"),
        )
    }

    private fun decodeConversation(element: kotlinx.serialization.json.JsonElement): SlackConversationDirectoryEntry {
        val obj = element.jsonObject
        val isIm = obj.boolean("is_im") == true
        val isMpim = obj.boolean("is_mpim") == true
        val isPrivate = obj.boolean("is_private") == true
        val isChannel = obj.boolean("is_channel") == true
        val kind = when {
            isIm -> ConversationKind.DIRECT_MESSAGE
            isMpim -> ConversationKind.GROUP_DIRECT_MESSAGE
            isPrivate -> ConversationKind.PRIVATE_CHANNEL
            isChannel -> ConversationKind.PUBLIC_CHANNEL
            else -> throw IllegalArgumentException("Slack conversation kind was not explicitly identified.")
        }
        val id = obj.requiredString("id")
        val name = obj.string("name")?.takeIf(String::isNotBlank)
        return SlackConversationDirectoryEntry(
            reference = ScopedConversationReference(
                workspace = workspace,
                id = dev.mariusz.sphinx.domain.ConversationId(id),
                kind = kind,
                displayName = name,
                permalink = obj.string("permalink"),
                participants = null,
            ),
            isArchived = obj.boolean("is_archived") == true,
            isMember = obj.boolean("is_member"),
            memberCount = obj.int("num_members"),
            peerUserId = obj.string("user")?.takeIf { USER_ID_PATTERN.matches(it) },
        )
    }

    private fun matchesName(query: String, name: String?): Boolean {
        val normalizedQuery = normalize(query)
        val normalizedName = name?.let(::normalize)?.takeIf(String::isNotBlank) ?: return false
        if (normalizedQuery.isBlank()) return false
        return normalizedName == normalizedQuery ||
            normalizedName.startsWith(normalizedQuery) ||
            normalizedName.contains(normalizedQuery)
    }

    private fun normalize(value: String): String =
        value.trim().removePrefix("@").lowercase(Locale.ROOT).replace(WHITESPACE, " ")

    private fun <T> SlackPaginationResult<T>.toDirectoryPage(items: List<T> = this.items): SlackDirectoryPage<T> =
        when (this) {
            is SlackPaginationResult.Complete -> SlackDirectoryPage(items, pagesFetched, complete = true)
            is SlackPaginationResult.Incomplete -> SlackDirectoryPage(
                items = items,
                pagesFetched = pagesFetched,
                complete = false,
                nextCursor = nextCursor,
            )
            is SlackPaginationResult.Failed -> SlackDirectoryPage(
                items = items,
                pagesFetched = pagesFetched,
                complete = false,
                nextCursor = nextCursor,
                error = error,
            )
        }

    private fun incompleteDirectoryFailure(error: SlackApiError?): ConnectorResult.Failure =
        ConnectorResult.Failure(
            ConnectorError.Failed(
                code = error?.code?.name ?: "DIRECTORY_INCOMPLETE",
                detail = error?.message ?: "Slack directory retrieval was incomplete; candidates were not treated as complete.",
                retryable = error?.code in RETRYABLE_ERRORS,
            ),
        )

    private fun invalidResponse(message: String): SlackApiError =
        SlackApiError(SlackApiErrorCode.INVALID_RESPONSE, message)

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.requiredString(key: String): String =
        string(key)?.takeIf(String::isNotBlank) ?: throw IllegalArgumentException("Required Slack field is missing.")

    private fun JsonObject.boolean(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.let {
            when (it.lowercase(Locale.ROOT)) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }

    private fun JsonObject.int(key: String): Int? =
        this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    private fun JsonObject.obj(key: String): JsonObject? =
        this[key]?.let { runCatching { it.jsonObject }.getOrNull() }

    private companion object {
        val USER_ID_PATTERN = Regex("^U[A-Z0-9]{4,30}$")
        val WHITESPACE = Regex("\\\\s+")
        val RETRYABLE_ERRORS = setOf(
            SlackApiErrorCode.RATE_LIMITED,
            SlackApiErrorCode.TIMEOUT,
            SlackApiErrorCode.NETWORK_ERROR,
            SlackApiErrorCode.PROVIDER_UNAVAILABLE,
        )
    }
}

sealed interface SlackDirectoryOpenResult {
    data class Success(val value: SlackConversationOpenResult) : SlackDirectoryOpenResult
    data class Failure(val error: SlackApiError) : SlackDirectoryOpenResult
}
