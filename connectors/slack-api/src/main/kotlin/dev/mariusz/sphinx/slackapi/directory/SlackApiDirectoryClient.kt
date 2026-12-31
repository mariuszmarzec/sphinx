package dev.mariusz.sphinx.slackapi.directory

import dev.mariusz.sphinx.slackapi.http.*
import kotlinx.serialization.json.*
import java.time.Duration

data class SlackApiUser(
    val id: String,
    val username: String,
    val displayName: String?,
    val realName: String?,
    val email: String?,
    val isBot: Boolean?,
    val isDeleted: Boolean?,
    val isRestricted: Boolean?,
)

enum class SlackApiConversationKind { CHANNEL, DIRECT_MESSAGE, GROUP_DIRECT_MESSAGE }
enum class SlackApiResolutionStatus { UNIQUE, AMBIGUOUS, NOT_FOUND, INCOMPLETE }
enum class SlackApiUserMatchField { USER_ID, USERNAME, DISPLAY_NAME, REAL_NAME, EMAIL }

data class SlackApiConversation(
    val id: String,
    val kind: SlackApiConversationKind,
    val name: String?,
    val isPrivate: Boolean?,
    val isArchived: Boolean,
    val isMember: Boolean?,
    val userId: String?,
    val memberIds: List<String>?,
    val memberCount: Int?,
)

data class SlackApiDirectoryPage<T>(
    val items: List<T>,
    val isComplete: Boolean,
    val nextCursor: String?,
    val pagesFetched: Int,
    val fromCache: Boolean = false,
)

data class SlackApiUserMatch(
    val user: SlackApiUser,
    val matchType: String,
    val matchedFields: Set<SlackApiUserMatchField>,
)

data class SlackApiUserSearchResult(
    val query: String,
    val matches: List<SlackApiUserMatch>,
    val status: SlackApiResolutionStatus,
    val isComplete: Boolean,
    val nextCursor: String?,
)

data class SlackApiConversationSearchResult(
    val query: String,
    val conversations: List<SlackApiConversation>,
    val status: SlackApiResolutionStatus,
    val isComplete: Boolean,
    val nextCursor: String?,
)

/** Workspace-bound directory resolver. Search never creates or opens a conversation. */
class SlackApiDirectoryClient(
    private val workspaceId: String,
    private val api: SlackWebApiClient,
    private val cache: SlackApiResponseCache = SlackApiResponseCache(),
    private val paginator: SlackApiPaginator = SlackApiPaginator(maxPages = 100),
    private val cacheTtl: Duration = Duration.ofMinutes(5),
    private val pageSize: Int = 200,
) {
    init {
        require(workspaceId.isNotBlank())
        require(!cacheTtl.isNegative && !cacheTtl.isZero)
        require(pageSize in 1..1_000)
    }

    fun listUsers(refresh: Boolean = true): SlackApiDirectoryPage<SlackApiUser> {
        val key = "directory:users"
        if (!refresh) cache.get(workspaceId, key)?.let {
            return SlackApiDirectoryPage(it.array("items").map { it.jsonObject }.map(::decodeUser), true, null, 0, true)
        }
        val page = paginator.collect(
            request = { params -> api.call("users.list", params, SlackApiHttpMethod.GET, SlackRequestSafety.READ_ONLY) },
            decodeItems = { it.array("members").map(JsonElement::jsonObject) },
            pageSize = pageSize,
        )
        val users = page.items.map(::decodeUser)
        if (page.isComplete) cachePage(key, page.items)
        return SlackApiDirectoryPage(users, page.isComplete, page.nextCursor, page.pagesFetched)
    }

    fun listConversations(
        refresh: Boolean = true,
        includeArchived: Boolean = false,
        kinds: Set<SlackApiConversationKind> = SlackApiConversationKind.entries.toSet(),
    ): SlackApiDirectoryPage<SlackApiConversation> {
        require(kinds.isNotEmpty())
        val types = kinds.flatMap {
            when (it) {
                SlackApiConversationKind.CHANNEL -> listOf("public_channel", "private_channel")
                SlackApiConversationKind.DIRECT_MESSAGE -> listOf("im")
                SlackApiConversationKind.GROUP_DIRECT_MESSAGE -> listOf("mpim")
            }
        }.sorted()
        val key = "directory:conversations:${types.joinToString(",")}:archived=$includeArchived"
        if (!refresh) cache.get(workspaceId, key)?.let {
            return SlackApiDirectoryPage(it.array("items").map { it.jsonObject }.map(::decodeConversation), true, null, 0, true)
        }
        val page = paginator.collect(
            request = { params ->
                api.call(
                    "conversations.list",
                    params + mapOf("types" to types.joinToString(","), "exclude_archived" to (!includeArchived).toString()),
                    SlackApiHttpMethod.GET,
                    SlackRequestSafety.READ_ONLY,
                )
            },
            decodeItems = { it.array("channels").map(JsonElement::jsonObject) },
            pageSize = pageSize,
        )
        val conversations = page.items.map(::decodeConversation)
        if (page.isComplete) cachePage(key, page.items)
        return SlackApiDirectoryPage(conversations, page.isComplete, page.nextCursor, page.pagesFetched)
    }

    /** Exact IDs and emails use Slack's dedicated lookup methods; names enumerate all accessible users. */
    fun searchUsers(query: String, limit: Int = 20, refresh: Boolean = true): SlackApiUserSearchResult {
        val term = query.trim()
        require(term.isNotEmpty() && limit in 1..100)
        val direct = when {
            USER_ID.matches(term) -> lookupUser("users.info", mapOf("user" to term))
                ?.let { listOf(SlackApiUserMatch(it, "EXACT_USER_ID", setOf(SlackApiUserMatchField.USER_ID))) } ?: emptyList()
            EMAIL.matches(term) -> lookupUser("users.lookupByEmail", mapOf("email" to term))
                ?.let { listOf(SlackApiUserMatch(it, "EXACT_EMAIL", setOf(SlackApiUserMatchField.EMAIL))) } ?: emptyList()
            else -> null
        }
        if (direct != null) {
            val matches = direct.take(limit)
            return SlackApiUserSearchResult(term, matches, matches.status(true), true, null)
        }

        val page = listUsers(refresh)
        val exact = page.items.mapNotNull { user ->
            val fields = buildSet {
                if (user.id.equals(term, true)) add(SlackApiUserMatchField.USER_ID)
                if (user.username.equals(term, true)) add(SlackApiUserMatchField.USERNAME)
                if (user.displayName.equals(term, true)) add(SlackApiUserMatchField.DISPLAY_NAME)
                if (user.realName.equals(term, true)) add(SlackApiUserMatchField.REAL_NAME)
                if (user.email.equals(term, true)) add(SlackApiUserMatchField.EMAIL)
            }
            if (fields.isEmpty()) null else SlackApiUserMatch(user, "EXACT_${fields.sortedBy { it.name }.first().name}", fields)
        }
        val partial = if (exact.isNotEmpty()) emptyList() else page.items.mapNotNull { user ->
            val q = term.lowercase()
            val fields = buildSet {
                if (user.username.lowercase().contains(q)) add(SlackApiUserMatchField.USERNAME)
                if (user.displayName?.lowercase()?.contains(q) == true) add(SlackApiUserMatchField.DISPLAY_NAME)
                if (user.realName?.lowercase()?.contains(q) == true) add(SlackApiUserMatchField.REAL_NAME)
                if (user.email?.lowercase()?.contains(q) == true) add(SlackApiUserMatchField.EMAIL)
            }
            if (fields.isEmpty()) null else SlackApiUserMatch(user, "PARTIAL_MATCH", fields)
        }
        val matches = (if (exact.isNotEmpty()) exact else partial)
            .sortedWith(compareBy<SlackApiUserMatch> { it.user.displayName.orEmpty().lowercase() }
                .thenBy { it.user.username.lowercase() }.thenBy { it.user.id })
            .take(limit)
        return SlackApiUserSearchResult(term, matches, matches.status(page.isComplete), page.isComplete, page.nextCursor)
    }

    fun searchConversations(
        query: String,
        kind: SlackApiConversationKind,
        limit: Int = 20,
        refresh: Boolean = true,
        includeArchived: Boolean = false,
    ): SlackApiConversationSearchResult {
        val term = query.trim()
        require(term.isNotEmpty() && limit in 1..100)
        val page = listConversations(refresh, includeArchived, setOf(kind))
        val exactId = page.items.filter { it.id.equals(term, true) }
        val exactName = if (exactId.isEmpty()) page.items.filter {
            it.name?.removePrefix("#")?.equals(term.removePrefix("#"), true) == true
        } else emptyList()
        val partial = if (exactId.isEmpty() && exactName.isEmpty()) page.items.filter {
            it.name?.contains(term.removePrefix("#"), true) == true
        } else emptyList()
        val matches = (exactId.ifEmpty { exactName.ifEmpty { partial } })
            .sortedWith(compareBy<SlackApiConversation> { it.name.orEmpty().lowercase() }.thenBy { it.id })
            .take(limit)
        return SlackApiConversationSearchResult(term, matches, matches.status(page.isComplete), page.isComplete, page.nextCursor)
    }

    /** Existing IM/MPIM only by default; creating a new conversation requires explicit opt-in. */
    fun openDirectConversation(userIds: List<String>, preventCreation: Boolean = true): SlackApiConversation {
        require(userIds.size in 1..8)
        require(userIds.all(USER_ID::matches))
        require(userIds.distinct().size == userIds.size)
        val response = api.call(
            "conversations.open",
            mapOf("users" to userIds.joinToString(","), "prevent_creation" to preventCreation.toString()),
            SlackApiHttpMethod.POST,
            SlackRequestSafety.MUTATING,
        )
        val raw = response.payload["channel"]?.jsonObject
            ?: throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, "Slack conversations.open response did not contain a channel.")
        val result = decodeConversation(raw)
        val expected = if (userIds.size == 1) SlackApiConversationKind.DIRECT_MESSAGE
            else SlackApiConversationKind.GROUP_DIRECT_MESSAGE
        if (result.kind != expected) throw SlackApiException(
            SlackApiErrorCode.INVALID_RESPONSE,
            "Slack returned a conversation with a different kind than the requested participant set.",
            response.httpStatus,
            requestId = response.requestId,
        )
        cache.invalidateWorkspace(workspaceId)
        return result
    }

    fun invalidateDirectoryCache() = cache.invalidateWorkspace(workspaceId)

    private fun lookupUser(method: String, params: Map<String, String>): SlackApiUser? = try {
        val response = api.call(method, params, SlackApiHttpMethod.GET, SlackRequestSafety.READ_ONLY)
        response.payload["user"]?.jsonObject?.let(::decodeUser)
            ?: throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, "Slack ${method} response did not contain a user.")
    } catch (error: SlackApiException) {
        if (error.slackError in NOT_FOUND_USER_ERRORS) null else throw error
    }

    private fun decodeUser(value: JsonObject): SlackApiUser {
        val profile = value["profile"]?.let { runCatching { it.jsonObject }.getOrNull() }
        val id = value.string("id")?.takeIf(String::isNotBlank)
            ?: throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, "Slack user record did not contain an ID.")
        val username = value.string("name")?.takeIf(String::isNotBlank) ?: id
        val real = value.string("real_name") ?: profile?.string("real_name")
        val display = profile?.string("display_name")?.takeIf(String::isNotBlank)
            ?: profile?.string("display_name_normalized")?.takeIf(String::isNotBlank)
            ?: real
        return SlackApiUser(
            id, username, display, real,
            profile?.string("email")?.takeIf(String::isNotBlank),
            value.boolean("is_bot"), value.boolean("deleted"),
            value.boolean("is_restricted") ?: value.boolean("is_ultra_restricted"),
        )
    }

    private fun decodeConversation(value: JsonObject): SlackApiConversation {
        val id = value.string("id")?.takeIf(String::isNotBlank)
            ?: throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, "Slack conversation record did not contain an ID.")
        val kind = when {
            value.boolean("is_im") == true -> SlackApiConversationKind.DIRECT_MESSAGE
            value.boolean("is_mpim") == true -> SlackApiConversationKind.GROUP_DIRECT_MESSAGE
            value.boolean("is_channel") == true || value.boolean("is_group") == true -> SlackApiConversationKind.CHANNEL
            else -> throw SlackApiException(SlackApiErrorCode.INVALID_RESPONSE, "Slack conversation record has no supported conversation kind.")
        }
        val members = value["members"]?.let { runCatching { it.jsonArray.map { member -> member.jsonPrimitive.content }.distinct() }.getOrNull() }
        return SlackApiConversation(
            id, kind, value.string("name"), value.boolean("is_private"),
            value.boolean("is_archived") ?: false, value.boolean("is_member"),
            value.string("user"), members, value.int("num_members"),
        )
    }

    private fun cachePage(key: String, items: List<JsonObject>) {
        cache.put(workspaceId, key, buildJsonObject { put("items", JsonArray(items)) }, cacheTtl)
    }

    private fun matchStatus(size: Int, complete: Boolean): SlackApiResolutionStatus = when {
        !complete -> SlackApiResolutionStatus.INCOMPLETE
        size == 0 -> SlackApiResolutionStatus.NOT_FOUND
        size == 1 -> SlackApiResolutionStatus.UNIQUE
        else -> SlackApiResolutionStatus.AMBIGUOUS
    }

    private fun <T> List<T>.status(complete: Boolean) = matchStatus(size, complete)

    private fun JsonObject.array(name: String): List<JsonElement> =
        this[name]?.let { runCatching { it.jsonArray.toList() }.getOrNull() }.orEmpty()
    private fun JsonObject.string(name: String): String? =
        this[name]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
    private fun JsonObject.boolean(name: String): Boolean? =
        this[name]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
    private fun JsonObject.int(name: String): Int? =
        this[name]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

    private companion object {
        val USER_ID = Regex("^[UW][A-Z0-9]{4,30}$")
        val EMAIL = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
        val NOT_FOUND_USER_ERRORS = setOf("user_not_found", "users_not_found")
    }
}
