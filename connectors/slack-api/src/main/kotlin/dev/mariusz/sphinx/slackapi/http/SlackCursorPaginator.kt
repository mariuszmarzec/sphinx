package dev.mariusz.sphinx.slackapi.http

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

sealed interface SlackPaginationResult<out T> {
    val items: List<T>
    val pagesFetched: Int

    data class Complete<T>(
        override val items: List<T>,
        override val pagesFetched: Int,
    ) : SlackPaginationResult<T>

    /** The page bound was reached while Slack still supplied a next_cursor. */
    data class Incomplete<T>(
        override val items: List<T>,
        override val pagesFetched: Int,
        val nextCursor: String,
    ) : SlackPaginationResult<T>

    data class Failed<T>(
        override val items: List<T>,
        override val pagesFetched: Int,
        val error: SlackApiError,
        val nextCursor: String? = null,
    ) : SlackPaginationResult<T>
}

/**
 * Cursor pagination follows response_metadata.next_cursor, never page length. Slack may
 * return fewer than the requested number of items — including an empty page — and still
 * provide a cursor for subsequent results.
 */
class SlackCursorPaginator(
    private val client: SlackWebApiClient,
    private val maxPages: Int = 100,
) {
    init {
        require(maxPages > 0) { "Maximum Slack pagination page count must be positive." }
    }

    fun <T> collectAll(
        workspaceKey: String,
        method: String,
        initialParameters: JsonObject = JsonObject(emptyMap()),
        itemsField: String,
        pageSize: Int? = null,
        cacheTtl: Duration? = null,
        decodeItem: (JsonElement) -> T,
    ): SlackPaginationResult<T> {
        require(workspaceKey.isNotBlank())
        require(itemsField.isNotBlank())
        require(pageSize == null || pageSize > 0)

        val items = mutableListOf<T>()
        val baseParameters = initialParameters.toMutableMap().apply { remove(CURSOR_PARAMETER) }
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0

        while (pages < maxPages) {
            val parameters = baseParameters.toMutableMap()
            if (pageSize != null) parameters["limit"] = JsonPrimitive(pageSize)
            if (!cursor.isNullOrBlank()) parameters[CURSOR_PARAMETER] = JsonPrimitive(cursor)

            when (val result = client.execute(
                SlackApiRequest(
                    method = method,
                    workspaceKey = workspaceKey,
                    parameters = JsonObject(parameters),
                    operation = SlackApiOperation.READ,
                    cacheTtl = cacheTtl,
                ),
            )) {
                is SlackApiResult.Failure -> return SlackPaginationResult.Failed(
                    items = items.toList(),
                    pagesFetched = pages,
                    error = result.error,
                    nextCursor = cursor,
                )
                is SlackApiResult.Success -> {
                    pages += 1
                    val values = result.body[itemsField] as? JsonArray
                        ?: return SlackPaginationResult.Failed(
                            items = items.toList(),
                            pagesFetched = pages,
                            error = SlackApiError(
                                code = SlackApiErrorCode.INVALID_RESPONSE,
                                message = "Slack pagination response did not contain the expected items array.",
                                httpStatus = result.httpStatus,
                                requestId = result.requestId,
                            ),
                            nextCursor = cursor,
                        )
                    try {
                        values.forEach { items += decodeItem(it) }
                    } catch (_: Exception) {
                        return SlackPaginationResult.Failed(
                            items = items.toList(),
                            pagesFetched = pages,
                            error = SlackApiError(
                                code = SlackApiErrorCode.INVALID_RESPONSE,
                                message = "A Slack pagination item could not be decoded.",
                                httpStatus = result.httpStatus,
                                requestId = result.requestId,
                            ),
                            nextCursor = cursor,
                        )
                    }
                    val next = result.body["response_metadata"]
                        ?.let { runCatching { it.jsonObject }.getOrNull() }
                        ?.get(NEXT_CURSOR_FIELD)
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?.takeIf(String::isNotBlank)

                    if (next == null) {
                        return SlackPaginationResult.Complete(items.toList(), pages)
                    }
                    if (!seenCursors.add(next)) {
                        return SlackPaginationResult.Failed(
                            items = items.toList(),
                            pagesFetched = pages,
                            error = SlackApiError(
                                code = SlackApiErrorCode.INVALID_RESPONSE,
                                message = "Slack returned a repeated pagination cursor. Pagination stopped to avoid a loop.",
                                httpStatus = result.httpStatus,
                                requestId = result.requestId,
                            ),
                            nextCursor = next,
                        )
                    }
                    cursor = next
                }
            }
        }

        return SlackPaginationResult.Incomplete(
            items = items.toList(),
            pagesFetched = pages,
            nextCursor = cursor.orEmpty(),
        )
    }

    private companion object {
        const val CURSOR_PARAMETER = "cursor"
        const val NEXT_CURSOR_FIELD = "next_cursor"
    }
}
