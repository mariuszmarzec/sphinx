package dev.mariusz.sphinx.slackapi.search

import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackRequestSafety
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.time.LocalDate

/**
 * Supported filters for Slack's documented search.messages query syntax.
 * User and conversation values must be Slack IDs, never display names.
 */
data class SlackMessageSearchQuery(
    val text: String,
    val conversationId: String? = null,
    val fromUserId: String? = null,
    val toUserId: String? = null,
    val after: LocalDate? = null,
    val before: LocalDate? = null,
    val on: LocalDate? = null,
    val threadOnly: Boolean = false,
    val page: Int = 1,
    val pageSize: Int = 100,
) {
    init {
        require(text.isNotBlank()) { "Slack message search text is required." }
        require(text.length <= 1_000) { "Slack message search text is too long." }
        require(conversationId == null || CONVERSATION_ID.matches(conversationId)) {
            "Slack conversation filter must be a conversation ID."
        }
        require(fromUserId == null || USER_ID.matches(fromUserId)) { "Slack from-user filter must be a user ID." }
        require(toUserId == null || USER_ID.matches(toUserId)) { "Slack to-user filter must be a user ID." }
        require(page >= 1) { "Slack search page must be positive." }
        require(pageSize in 1..100) { "Slack search page size must be between 1 and 100." }
        require(listOfNotNull(after, before, on).distinct().size == listOfNotNull(after, before, on).size) {
            "Slack search date filters must be distinct; use one date mode at a time."
        }
        require(after == null || before == null || !after.isAfter(before)) {
            "Slack search after date cannot be later than before date."
        }
    }

    fun toSlackQuery(): String = buildList {
        add(text.trim())
        conversationId?.let { add("in:$it") }
        fromUserId?.let { add("from:<@$it>") }
        toUserId?.let { add("to:<@$it>") }
        after?.let { add("after:$it") }
        before?.let { add("before:$it") }
        on?.let { add("on:$it") }
        if (threadOnly) add("is:thread")
    }.joinToString(" ")
    
    private companion object {
        val CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{2,}$")
        val USER_ID = Regex("^U[A-Z0-9]{2,}$")
    }
}

data class SlackMessageSearchMatch(
    val conversationId: String,
    val conversationName: String?,
    val timestamp: String,
    val userId: String?,
    val username: String?,
    val text: String,
    val permalink: String?,
    val threadTimestamp: String?,
    val raw: JsonObject,
)

data class SlackMessageSearchPage(
    val matches: List<SlackMessageSearchMatch>,
    val page: Int,
    val pageSize: Int,
    val totalMatches: Int?,
    val totalPages: Int?,
    val hasMore: Boolean,
    val requestId: String?,
    val slackQuery: String,
)

/** Official Slack search.messages adapter. Search is read-only and uses bounded paging. */
class SlackApiSearchClient(
    private val api: SlackWebApiClient,
) {
    fun search(query: SlackMessageSearchQuery): SlackMessageSearchPage {
        val slackQuery = query.toSlackQuery()
        val response = api.call(
            method = "search.messages",
            parameters = mapOf(
                "query" to slackQuery,
                "count" to query.pageSize.toString(),
                "page" to query.page.toString(),
                "sort" to "timestamp",
                "sort_dir" to "desc",
            ),
            httpMethod = SlackApiHttpMethod.GET,
            safety = SlackRequestSafety.READ_ONLY,
        )
        val messages = response.payload.objectValue("messages")
        val pagination = messages?.objectValue("pagination")
        val matches = messages?.arrayValue("matches").orEmpty().map { item ->
            val channel = item.objectValue("channel")
            val channelId = channel?.stringValue("id")
                ?: throw SlackApiException(
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.INVALID_RESPONSE,
                    "Slack search match did not contain a conversation ID.",
                )
            val timestamp = item.stringValue("ts")
                ?: throw SlackApiException(
                    dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode.INVALID_RESPONSE,
                    "Slack search match did not contain a message timestamp.",
                )
            SlackMessageSearchMatch(
                conversationId = channelId,
                conversationName = channel.stringValue("name"),
                timestamp = timestamp,
                userId = item.stringValue("user"),
                username = item.stringValue("username"),
                text = item.stringValue("text").orEmpty(),
                permalink = item.stringValue("permalink")?.takeIf(::isTrustedSlackPermalink),
                threadTimestamp = item.stringValue("thread_ts"),
                raw = item,
            )
        }
        val returnedPage = pagination?.intValue("page") ?: query.page
        val totalPages = pagination?.intValue("page_count")
        val totalMatches = pagination?.intValue("total_count")
        return SlackMessageSearchPage(
            matches = matches,
            page = returnedPage,
            pageSize = pagination?.intValue("per_page") ?: query.pageSize,
            totalMatches = totalMatches,
            totalPages = totalPages,
            hasMore = totalPages?.let { returnedPage < it } ?: (matches.size >= query.pageSize),
            requestId = response.requestId,
            slackQuery = slackQuery,
        )
    }

    /**
     * Resolve only canonical Slack archive permalinks. Arbitrary URLs and lookalike hosts
     * are rejected; callers must still apply their normal workspace/destination policy.
     */
    fun parsePermalink(value: String): SlackPermalinkReference? {
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!isTrustedSlackPermalink(uri)) return null
        val parts = uri.path.trim('/').split('/')
        if (parts.size < 3 || parts[0] != "archives") return null
        val conversationId = parts[1].takeIf { it.matches(Regex("^[CDG][A-Z0-9]{2,}$")) } ?: return null
        val messageToken = parts[2].removePrefix("p")
        if (!messageToken.matches(Regex("^\\d{10,17}$"))) return null
        val timestamp = messageToken.dropLast(6) + "." + messageToken.takeLast(6)
        return SlackPermalinkReference(conversationId, timestamp, uri.toString())
    }

    private fun isTrustedSlackPermalink(value: String): Boolean =
        runCatching { URI(value) }.getOrNull()?.let(::isTrustedSlackPermalink) == true

    private fun isTrustedSlackPermalink(uri: URI): Boolean =
        uri.scheme.equals("https", true) &&
            (uri.host.equals("slack.com", true) || uri.host.endsWith(".slack.com", true)) &&
            uri.rawUserInfo == null && uri.port in setOf(-1, 443) &&
            uri.path.startsWith("/archives/") && uri.rawQuery == null && uri.rawFragment == null
}

data class SlackPermalinkReference(
    val conversationId: String,
    val messageTimestamp: String,
    val permalink: String,
)

private fun JsonObject.objectValue(key: String): JsonObject? =
    this[key]?.let { runCatching { it.jsonObject }.getOrNull() }

private fun JsonObject.arrayValue(key: String): List<JsonObject> =
    this[key]?.let { element -> runCatching { element.jsonArray.map { it.jsonObject } }.getOrNull() }.orEmpty()

private fun JsonObject.stringValue(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull

private fun JsonObject.intValue(key: String): Int? =
    this[key]?.jsonPrimitive?.intOrNull
