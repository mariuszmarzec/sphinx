package dev.mariusz.sphinx.slackapi.http

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SlackCursorPaginatorTest {
    @Test
    fun followsNextCursorEvenWhenPageIsShortOrEmpty() {
        val capturedCursors = mutableListOf<String?>()
        var page = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/conversations.history") { exchange ->
                val requestBody = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val request = Json.parseToJsonElement(requestBody).jsonObject
                capturedCursors += request["cursor"]?.jsonPrimitive?.contentOrNull
                val response = when (page++) {
                    0 -> """{"ok":true,"messages":[{"text":"first"}],"response_metadata":{"next_cursor":"cursor-2"}}"""
                    1 -> """{"ok":true,"messages":[],"response_metadata":{"next_cursor":"cursor-3"}}"""
                    else -> """{"ok":true,"messages":[{"text":"third"}],"response_metadata":{"next_cursor":""}}"""
                }.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            start()
        }

        try {
            val client = SlackWebApiClient(
                tokenProvider = SlackAccessTokenProvider { "xoxp-test-user-token" },
                baseUri = URI("http://127.0.0.1:${server.address.port}/api/"),
            )
            val result = SlackCursorPaginator(client, maxPages = 5).collectAll(
                workspaceKey = "T123:U456",
                method = "conversations.history",
                itemsField = "messages",
                pageSize = 100,
                decodeItem = { it.jsonObject["text"]!!.jsonPrimitive.content },
            )

            val complete = assertIs<SlackPaginationResult.Complete<String>>(result)
            assertEquals(listOf("first", "third"), complete.items)
            assertEquals(3, complete.pagesFetched)
            assertEquals(listOf(null, "cursor-2", "cursor-3"), capturedCursors)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun reportsIncompleteWhenMaximumPageCountIsReachedWithCursorRemaining() {
        val client = scriptedClient(
            """{"ok":true,"members":[{"id":"U1"}],"response_metadata":{"next_cursor":"continue-here"}}""",
        )

        val result = SlackCursorPaginator(client, maxPages = 1).collectAll(
            workspaceKey = "T123:U456",
            method = "users.list",
            itemsField = "members",
            decodeItem = { it.jsonObject["id"]!!.jsonPrimitive.content },
        )

        val incomplete = assertIs<SlackPaginationResult.Incomplete<String>>(result)
        assertEquals(listOf("U1"), incomplete.items)
        assertEquals(1, incomplete.pagesFetched)
        assertEquals("continue-here", incomplete.nextCursor)
    }

    @Test
    fun refusesRepeatedCursorInsteadOfLoopingForever() {
        val client = scriptedClient(
            """{"ok":true,"members":[{"id":"U1"}],"response_metadata":{"next_cursor":"same"}}""",
            """{"ok":true,"members":[{"id":"U2"}],"response_metadata":{"next_cursor":"same"}}""",
        )

        val result = SlackCursorPaginator(client, maxPages = 10).collectAll(
            workspaceKey = "T123:U456",
            method = "users.list",
            itemsField = "members",
            decodeItem = { it.jsonObject["id"]!!.jsonPrimitive.content },
        )

        val failed = assertIs<SlackPaginationResult.Failed<String>>(result)
        assertEquals(listOf("U1", "U2"), failed.items)
        assertEquals(2, failed.pagesFetched)
        assertEquals(SlackApiErrorCode.INVALID_RESPONSE, failed.error.code)
        assertEquals("same", failed.nextCursor)
    }

    private fun scriptedClient(vararg responseBodies: String): SlackWebApiClient {
        val scripted = ArrayDeque(responseBodies.map { body ->
            SlackHttpResponse(200, emptyMap(), body)
        })
        return SlackWebApiClient(
            tokenProvider = SlackAccessTokenProvider { "xoxp-test-user-token" },
            baseUri = URI("https://slack.test/api/"),
            transport = SlackHttpTransport { scripted.removeFirst() },
        )
    }
}
