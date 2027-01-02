package dev.mariusz.sphinx.slackapi.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class SlackApiPaginationResult<T>(
    val items: List<T>,
    val isComplete: Boolean,
    /** Cursor for the next page when the configured page bound was reached. */
    val nextCursor: String?,
    val pagesFetched: Int,
)

/**
 * Cursor pagination shared by Slack Web API adapters. It detects repeated cursors and
 * returns an explicit incomplete result when maxPages is reached instead of claiming
 * that a truncated result is complete.
 */
class SlackApiPaginator(
    private val maxPages: Int = 100,
) {
    init {
        require(maxPages in 1..1_000) { "Slack API page bound must be between 1 and 1000." }
    }

    fun <T> collect(
        request: (Map<String, String>) -> SlackApiResponse,
        decodeItems: (JsonObject) -> List<T>,
        baseParameters: Map<String, String> = emptyMap(),
        pageSize: Int = 200,
        cursorParameter: String = "cursor",
        initialCursor: String? = null,
    ): SlackApiPaginationResult<T> {
        require(pageSize in 1..1_000) { "Slack API page size must be between 1 and 1000." }
        require(cursorParameter.matches(Regex("^[a-z][a-z0-9_]{0,80}$"))) {
            "Slack API cursor parameter name is invalid."
        }
        require(cursorParameter !in baseParameters && "limit" !in baseParameters) {
            "Pagination cursor and limit are managed by SlackApiPaginator."
        }
        require(initialCursor == null || initialCursor.isNotBlank()) {
            "Initial Slack API cursor must not be blank."
        }

        val items = mutableListOf<T>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = initialCursor
        cursor?.let(seenCursors::add)
        var pagesFetched = 0

        while (pagesFetched < maxPages) {
            val parameters = LinkedHashMap(baseParameters).apply {
                put("limit", pageSize.toString())
                cursor?.let { put(cursorParameter, it) }
            }
            val response = request(parameters)
            pagesFetched += 1
            items += decodeItems(response.payload)

            val nextCursor = response.payload["response_metadata"]
                ?.let { runCatching { it.jsonObject["next_cursor"]?.jsonPrimitive?.contentOrNull }.getOrNull() }
                ?.takeIf(String::isNotBlank)

            if (nextCursor == null) {
                return SlackApiPaginationResult(
                    items = items,
                    isComplete = true,
                    nextCursor = null,
                    pagesFetched = pagesFetched,
                )
            }
            if (!seenCursors.add(nextCursor)) {
                throw SlackApiException(
                    SlackApiErrorCode.INVALID_PAGINATION,
                    "Slack returned a repeated pagination cursor.",
                    requestId = response.requestId,
                )
            }
            cursor = nextCursor
        }

        return SlackApiPaginationResult(
            items = items,
            isComplete = false,
            nextCursor = cursor,
            pagesFetched = pagesFetched,
        )
    }
}
