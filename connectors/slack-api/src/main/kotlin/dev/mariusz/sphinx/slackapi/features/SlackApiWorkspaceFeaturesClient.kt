package dev.mariusz.sphinx.slackapi.features

import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackApiResponse
import dev.mariusz.sphinx.slackapi.http.SlackRequestSafety
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** User's Slack to-do status. Saved messages/files are represented by message/file to-dos. */
enum class SlackApiTodoStatus(val wireValue: String) {
    PENDING("pending"),
    COMPLETED("completed"),
    SNOOZED("snoozed"),
    ALL("all"),
}

data class SlackApiTodo(
    val id: String,
    val title: String?,
    val status: String,
    val dateCreated: Long?,
    val dateDue: Long?,
    val dateCompleted: Long?,
    val dateSnoozedUntil: Long?,
    val sourceType: String?,
    val channelId: String?,
    val messageTimestamp: String?,
    val fileId: String?,
    val permalink: String?,
)

data class SlackApiTodoPage(
    val todos: List<SlackApiTodo>,
    val isComplete: Boolean,
    val nextCursor: String?,
    val pagesFetched: Int,
)

data class SlackApiUserGroup(
    val id: String,
    val teamId: String?,
    val name: String,
    val description: String?,
    val handle: String?,
    val isDisabled: Boolean,
    val isExternal: Boolean?,
    val userCount: Int?,
    val memberIds: Set<String>?,
    val createdAt: Long?,
    val updatedAt: Long?,
)

data class SlackApiUserGroupPage(
    val groups: List<SlackApiUserGroup>,
    val isComplete: Boolean,
    val nextCursor: String?,
    val pagesFetched: Int,
)

data class SlackApiMembershipReplacement(
    val userGroupId: String,
    val previousMemberIds: Set<String>,
    val memberIds: Set<String>,
    val requestId: String?,
)

/**
 * Slack user-scoped to-dos and user groups.
 *
 * The client is workspace-bound and contains no MCP/UI policy. Reads are explicitly
 * READ_ONLY and may be retried. Every create/update/membership replacement is MUTATING
 * and is never automatically retried after an ambiguous outcome.
 */
class SlackApiWorkspaceFeaturesClient(
    private val workspaceId: String,
    private val api: SlackWebApiClient,
    private val paginator: SlackApiPaginator = SlackApiPaginator(maxPages = 20),
) {
    init {
        require(workspaceId.isNotBlank())
    }

    /**
     * Lists the authorized user's to-dos, including saved messages and files.
     * status=all is the supported way to include completed items.
     */
    fun listTodos(
        status: SlackApiTodoStatus = SlackApiTodoStatus.ALL,
        sortBy: SlackApiTodoSort = SlackApiTodoSort.DATE_DUE,
        sortDirection: SlackApiSortDirection = SlackApiSortDirection.ASC,
        pageSize: Int = 50,
        cursor: String? = null,
    ): SlackApiTodoPage {
        require(pageSize in 1..50) { "Slack todos page size must be between 1 and 50." }
        val result = paginator.collect(
            request = { params ->
                api.call(
                    method = "todos.list",
                    parameters = params + mapOf(
                        "status" to status.wireValue,
                        "sort_by" to sortBy.wireValue,
                        "sort_direction" to sortDirection.wireValue,
                    ),
                    httpMethod = SlackApiHttpMethod.POST,
                    safety = SlackRequestSafety.READ_ONLY,
                )
            },
            decodeItems = { payload -> payload.arrayObjects("todos") },
            pageSize = pageSize,
            initialCursor = cursor,
        )
        return SlackApiTodoPage(
            todos = result.items.map(::decodeTodo),
            isComplete = result.isComplete,
            nextCursor = result.nextCursor,
            pagesFetched = result.pagesFetched,
        )
    }

    /**
     * Creates a personal manual to-do, or a to-do sourced from an accessible Slack message.
     * A message-sourced todo requires both channelId and messageTimestamp; title is not sent.
     * Slack rejects creating a second todo for a message that is already saved.
     */
    fun createTodo(
        title: String? = null,
        channelId: String? = null,
        messageTimestamp: String? = null,
        dateDueEpochSeconds: Long? = null,
    ): SlackApiTodo {
        val messageSource = channelId != null || messageTimestamp != null
        require(if (messageSource) {
            channelId != null && messageTimestamp != null && CHANNEL_ID.matches(channelId) &&
                SLACK_TIMESTAMP.matches(messageTimestamp) && title == null
        } else {
            title != null && title.isNotBlank() && title.length <= MAX_TODO_TITLE_LENGTH
        }) { "Create a manual todo with a title, or a message todo with both channelId and messageTimestamp (not both forms)." }
        require(dateDueEpochSeconds == null || dateDueEpochSeconds in MIN_SLACK_EPOCH_SECONDS..MAX_SLACK_EPOCH_SECONDS) {
            "Slack todo due date must be a Unix timestamp in seconds."
        }
        val parameters = linkedMapOf<String, String>()
        title?.let { parameters["title"] = it }
        channelId?.let { parameters["channel_id"] = it }
        messageTimestamp?.let { parameters["message_ts"] = it }
        dateDueEpochSeconds?.let { parameters["date_due"] = it.toString() }
        val response = api.call(
            method = "todos.create",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        val todo = response.payload.objectValue("todo")
            ?: invalidResponse("Slack todos.create response omitted todo.")
        return decodeTodo(todo)
    }
    /**
     * Updates one to-do. A due date of 0 clears the due date; null leaves it unchanged.
     * Slack has no delete operation for to-dos, and completed items remain in the list.
     */
    fun updateTodo(
        todoId: String,
        status: SlackApiTodoStatus? = null,
        dateDueEpochSeconds: Long? = null,
        dateSnoozedUntilEpochSeconds: Long? = null,
        title: String? = null,
    ): SlackApiTodo {
        require(todoId.isNotBlank() && todoId.length <= 512) { "A Slack todo ID is required." }
        require(status != SlackApiTodoStatus.ALL) { "The ALL status is a list filter, not an update status." }
        require(dateDueEpochSeconds == null || dateDueEpochSeconds == 0L ||
            dateDueEpochSeconds in MIN_SLACK_EPOCH_SECONDS..MAX_SLACK_EPOCH_SECONDS
        ) {
            "Slack todo due date must be 0 to clear it, or a Unix timestamp in seconds."
        }
        require(dateSnoozedUntilEpochSeconds == null ||
            dateSnoozedUntilEpochSeconds in MIN_SLACK_EPOCH_SECONDS..MAX_SLACK_EPOCH_SECONDS
        ) { "Slack snooze time must be a valid Unix timestamp in seconds." }
        require(title == null || title.isNotBlank() && title.length <= MAX_TODO_TITLE_LENGTH) {
            "Slack manual todo title must contain 1..$MAX_TODO_TITLE_LENGTH characters."
        }
        require(status != null || dateDueEpochSeconds != null ||
            dateSnoozedUntilEpochSeconds != null || title != null
        ) { "At least one Slack todo field must be updated." }
        require(status != SlackApiTodoStatus.SNOOZED || dateSnoozedUntilEpochSeconds != null) {
            "Snoozing a Slack todo requires date_snoozed_until."
        }

        val parameters = linkedMapOf("todo_id" to todoId)
        status?.let { parameters["status"] = it.wireValue }
        dateDueEpochSeconds?.let { parameters["date_due"] = it.toString() }
        dateSnoozedUntilEpochSeconds?.let { parameters["date_snoozed_until"] = it.toString() }
        title?.let { parameters["title"] = it }
        val response = api.call(
            method = "todos.update",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        val todo = response.payload.objectValue("todo")
            ?: invalidResponse("Slack todos.update response omitted todo.")
        return decodeTodo(todo)
    }

    fun listUserGroups(
        includeDisabled: Boolean = false,
        includeUsers: Boolean = false,
        includeCount: Boolean = true,
    ): SlackApiUserGroupPage {
        val response = api.call(
            method = "usergroups.list",
            parameters = mapOf(
                "include_disabled" to includeDisabled.toString(),
                "include_users" to includeUsers.toString(),
                "include_count" to includeCount.toString(),
            ),
            httpMethod = SlackApiHttpMethod.GET,
            safety = SlackRequestSafety.READ_ONLY,
        )
        return SlackApiUserGroupPage(
            groups = response.payload.arrayObjects("usergroups").map(::decodeUserGroup),
            isComplete = true,
            nextCursor = null,
            pagesFetched = 1,
        )
    }
    fun createUserGroup(
        name: String,
        handle: String? = null,
        description: String? = null,
        defaultChannelIds: Set<String> = emptySet(),
        additionalChannelIds: Set<String> = emptySet(),
    ): SlackApiUserGroup {
        require(name.isNotBlank() && name.length <= MAX_USER_GROUP_NAME_LENGTH) {
            "Slack user-group name must contain 1..$MAX_USER_GROUP_NAME_LENGTH characters."
        }
        validateHandle(handle)
        validateChannels(defaultChannelIds)
        validateChannels(additionalChannelIds)
        val parameters = linkedMapOf("name" to name)
        handle?.let { parameters["handle"] = it }
        description?.let { parameters["description"] = it }
        if (defaultChannelIds.isNotEmpty()) parameters["channels"] = defaultChannelIds.sorted().joinToString(",")
        if (additionalChannelIds.isNotEmpty()) {
            parameters["additional_channels"] = additionalChannelIds.sorted().joinToString(",")
        }
        val response = api.call(
            method = "usergroups.create",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        return response.userGroupResult("Slack usergroups.create")
    }

    fun updateUserGroup(
        userGroupId: String,
        name: String? = null,
        handle: String? = null,
        description: String? = null,
        defaultChannelIds: Set<String>? = null,
        additionalChannelIds: Set<String>? = null,
    ): SlackApiUserGroup {
        require(USER_GROUP_ID.matches(userGroupId)) { "A Slack user-group ID is required." }
        require(name == null || name.isNotBlank() && name.length <= MAX_USER_GROUP_NAME_LENGTH) {
            "Slack user-group name must contain 1..$MAX_USER_GROUP_NAME_LENGTH characters."
        }
        validateHandle(handle)
        defaultChannelIds?.let(::validateChannels)
        additionalChannelIds?.let(::validateChannels)
        require(name != null || handle != null || description != null ||
            defaultChannelIds != null || additionalChannelIds != null
        ) { "At least one Slack user-group field must be updated." }
        val parameters = linkedMapOf("usergroup" to userGroupId)
        name?.let { parameters["name"] = it }
        handle?.let { parameters["handle"] = it }
        description?.let { parameters["description"] = it }
        defaultChannelIds?.let { parameters["channels"] = it.sorted().joinToString(",") }
        additionalChannelIds?.let { parameters["additional_channels"] = it.sorted().joinToString(",") }
        val response = api.call(
            method = "usergroups.update",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        return response.userGroupResult("Slack usergroups.update")
    }

    fun listUserGroupMembers(userGroupId: String): Set<String> {
        require(USER_GROUP_ID.matches(userGroupId)) { "A Slack user-group ID is required." }
        val response = api.call(
            method = "usergroups.users.list",
            parameters = mapOf("usergroup" to userGroupId),
            httpMethod = SlackApiHttpMethod.GET,
            safety = SlackRequestSafety.READ_ONLY,
        )
        return response.payload.arrayStrings("users").toSet()
    }

    fun isCurrentUserMember(userGroupId: String, currentUserId: String): Boolean {
        require(USER_ID.matches(currentUserId)) { "A Slack current-user ID is required." }
        return currentUserId in listUserGroupMembers(userGroupId)
    }

    /**
     * Replaces the entire membership set. Requires a snapshot of the current members and an
     * exact confirmation phrase so callers cannot accidentally perform an unreviewed bulk
     * replacement. The preflight comparison prevents overwriting membership changed by others.
     */
    fun replaceUserGroupMembers(
        userGroupId: String,
        expectedCurrentMemberIds: Set<String>,
        newMemberIds: Set<String>,
        confirmationPhrase: String,
    ): SlackApiMembershipReplacement {
        require(USER_GROUP_ID.matches(userGroupId)) { "A Slack user-group ID is required." }
        validateUsers(expectedCurrentMemberIds)
        validateUsers(newMemberIds)
        require(newMemberIds.isNotEmpty()) { "Replacing a user group with an empty membership is not supported by this client." }
        require(confirmationPhrase == "REPLACE_MEMBERS:$userGroupId") {
            "Replacing user-group members requires confirmation phrase REPLACE_MEMBERS:$userGroupId."
        }
        val actualMembers = listUserGroupMembers(userGroupId)
        require(actualMembers == expectedCurrentMemberIds) {
            "Slack user-group membership changed since the confirmation snapshot; refusing replacement."
        }
        val response = api.call(
            method = "usergroups.users.update",
            parameters = mapOf(
                "usergroup" to userGroupId,
                "users" to newMemberIds.sorted().joinToString(","),
                "include_count" to "true",
            ),
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        val verifiedMembers = listUserGroupMembers(userGroupId)
        require(verifiedMembers == newMemberIds) {
            "Slack did not return the exact requested user-group membership after replacement."
        }
        return SlackApiMembershipReplacement(
            userGroupId = userGroupId,
            previousMemberIds = actualMembers,
            memberIds = verifiedMembers,
            requestId = response.requestId,
        )
    }

    private fun SlackApiResponse.userGroupResult(operation: String): SlackApiUserGroup =
        payload.objectValue("usergroup")?.let(::decodeUserGroup)
            ?: invalidResponse("$operation response omitted usergroup.")

    private fun decodeTodo(value: JsonObject): SlackApiTodo {
        val id = value.stringValue("id")?.takeIf(String::isNotBlank)
            ?: invalidResponse("Slack todo response omitted ID.")
        val status = value.stringValue("status")
            ?: invalidResponse("Slack todo response omitted status.")
        return SlackApiTodo(
            id = id,
            title = value.stringValue("title"),
            status = status,
            dateCreated = value.longValue("date_created"),
            dateDue = value.longValue("date_due"),
            dateCompleted = value.longValue("date_completed"),
            dateSnoozedUntil = value.longValue("date_snoozed_until"),
            sourceType = value.stringValue("source_type"),
            channelId = value.stringValue("channel_id"),
            messageTimestamp = value.stringValue("message_ts"),
            fileId = value.stringValue("file_id"),
            permalink = value.stringValue("permalink"),
        )
    }

    private fun decodeUserGroup(value: JsonObject): SlackApiUserGroup {
        val id = value.stringValue("id")?.takeIf { USER_GROUP_ID.matches(it) }
            ?: invalidResponse("Slack user-group response omitted a valid ID.")
        val name = value.stringValue("name")?.takeIf(String::isNotBlank)
            ?: invalidResponse("Slack user-group response omitted name.")
        val members = value.arrayStringsOrNull("users")
        return SlackApiUserGroup(
            id = id,
            teamId = value.stringValue("team_id"),
            name = name,
            description = value.stringValue("description"),
            handle = value.stringValue("handle"),
            isDisabled = (value.longValue("date_delete") ?: 0L) > 0L,
            isExternal = value.booleanValue("is_external"),
            userCount = value.longValue("user_count")?.toInt(),
            memberIds = members?.toSet(),
            createdAt = value.longValue("date_create"),
            updatedAt = value.longValue("date_update"),
        )
    }

    private fun validateHandle(handle: String?) {
        require(handle == null || handle.matches(HANDLE)) { "Slack user-group handle is invalid." }
    }

    private fun validateChannels(channelIds: Set<String>) {
        require(channelIds.all { CHANNEL_ID.matches(it) }) { "Slack user-group channel IDs are invalid." }
    }

    private fun validateUsers(userIds: Set<String>) {
        require(userIds.all { USER_ID.matches(it) }) { "Slack user-group member IDs are invalid." }
    }

    private fun invalidResponse(message: String): Nothing =
        throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, message)

    private companion object {
        const val MIN_SLACK_EPOCH_SECONDS = 2L
        const val MAX_SLACK_EPOCH_SECONDS = 4_294_967_295L
        const val MAX_TODO_TITLE_LENGTH = 500
        const val MAX_USER_GROUP_NAME_LENGTH = 80
        val USER_GROUP_ID = Regex("^S[A-Z0-9]{2,30}$")
        val SLACK_TIMESTAMP = Regex("^\\d{10}\\.\\d{6}$")
        val USER_ID = Regex("^U[A-Z0-9]{2,30}$")
        val CHANNEL_ID = Regex("^[CG][A-Z0-9]{2,30}$")
        val HANDLE = Regex("^[a-z0-9_-]{1,21}$")
    }
}

enum class SlackApiTodoSort(val wireValue: String) {
    DATE_DUE("date_due"),
    DATE_CREATED("date_created"),
}

enum class SlackApiSortDirection(val wireValue: String) {
    ASC("asc"),
    DESC("desc"),
}

private fun JsonObject.objectValue(key: String): JsonObject? =
    this[key]?.let { runCatching { it.jsonObject }.getOrNull() }

private fun JsonObject.arrayObjects(key: String): List<JsonObject> =
    this[key]?.let { runCatching { it.jsonArray.map { item -> item.jsonObject } }.getOrNull() }.orEmpty()

private fun JsonObject.arrayStrings(key: String): List<String> =
    this[key]?.let { runCatching { it.jsonArray.map { item -> item.jsonPrimitive.content } }.getOrNull() }.orEmpty()

private fun JsonObject.arrayStringsOrNull(key: String): List<String>? =
    this[key]?.let { runCatching { it.jsonArray.map { item -> item.jsonPrimitive.content } }.getOrNull() }

private fun JsonObject.stringValue(key: String): String? =
    this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

private fun JsonObject.longValue(key: String): Long? =
    this[key]?.let { runCatching { it.jsonPrimitive.longOrNull ?: it.jsonPrimitive.contentOrNull?.toLongOrNull() }.getOrNull() }

private fun JsonObject.booleanValue(key: String): Boolean? =
    this[key]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
