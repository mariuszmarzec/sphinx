package dev.mariusz.sphinx.slackapi.search

import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SlackApiSearchClientTest {
    @Test
    fun searchEncodesFiltersAndReturnsBoundedPaginationMetadata() {
        var requested: Map<String, String> = emptyMap()
        FakeSlackServer { exchange ->
            requested = exchange.query()
            exchange.respond("""{"ok":true,"messages":{"pagination":{"total_count":21,"page":2,"per_page":10,"page_count":3},"matches":[{"channel":{"id":"C123456","name":"general"},"ts":"1735689600.000001","user":"U123456","text":"hello","permalink":"https://team.slack.com/archives/C123456/p1735689600000001","thread_ts":"1735689500.000001"}]}}""")
        }.use { server ->
            val query = SlackMessageSearchQuery(
                text = "incident response",
                conversationId = "C123456",
                fromUserId = "U123456",
                toUserId = "U654321",
                after = LocalDate.parse("2025-01-01"),
                before = LocalDate.parse("2025-02-01"),
                threadOnly = true,
                page = 2,
                pageSize = 10,
            )
            val result = server.client().search(query)

            assertEquals(query.toSlackQuery(), requested["query"])
            assertEquals("2", requested["page"])
            assertEquals("10", requested["count"])
            assertEquals(2, result.page)
            assertEquals(21, result.totalMatches)
            assertEquals(3, result.totalPages)
            assertTrue(result.hasMore)
            assertEquals("C123456", result.matches.single().conversationId)
            assertEquals("U123456", result.matches.single().userId)
            assertEquals("https://team.slack.com/archives/C123456/p1735689600000001", result.matches.single().permalink)
            assertEquals("1735689500.000001", result.matches.single().threadTimestamp)
        }
    }

    @Test
    fun rejectsInvalidIdsAndDateRangesBeforeCallingSlack() {
        assertFailsWith<IllegalArgumentException> {
            SlackMessageSearchQuery(text = "hello", conversationId = "not-a-channel")
        }
        assertFailsWith<IllegalArgumentException> {
            SlackMessageSearchQuery(text = "hello", fromUserId = "not-a-user")
        }
        assertFailsWith<IllegalArgumentException> {
            SlackMessageSearchQuery(
                text = "hello",
                after = LocalDate.parse("2025-02-01"),
                before = LocalDate.parse("2025-01-01"),
            )
        }
    }

    @Test
    fun permalinkParserAcceptsOnlyCanonicalSlackArchiveUrls() {
        val client = SlackApiSearchClient(FakeUnusedApi.client())
        val parsed = client.parsePermalink("https://team.slack.com/archives/C123456/p1735689600000001")
        assertEquals("C123456", parsed?.conversationId)
        assertEquals("1735689600.000001", parsed?.messageTimestamp)
        assertNull(client.parsePermalink("https://slack.com.evil.example/archives/C123456/p1735689600000001"))
        assertNull(client.parsePermalink("http://team.slack.com/archives/C123456/p1735689600000001"))
        assertNull(client.parsePermalink("https://team.slack.com/archives/C123456/p1735689600000001?redirect=evil"))
    }

    private class FakeSlackServer(
        private val handler: (HttpExchange) -> Unit,
    ) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeSlackServer.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        fun client(): SlackApiSearchClient = SlackApiSearchClient(
            SlackWebApiClient(
                workspaceId = "T123456",
                tokenProvider = SlackAccessTokenProvider { "xoxp-test-token" },
                endpoints = SlackApiEndpoints(URI("http://127.0.0.1:${server.address.port}/api/")),
                retryPolicy = SlackApiRetryPolicy(
                    maxAttempts = 1,
                    initialBackoff = Duration.ZERO,
                    maxBackoff = Duration.ZERO,
                    maxServerRetryDelay = Duration.ZERO,
                ),
                requestTimeout = Duration.ofSeconds(2),
            ),
        )

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private object FakeUnusedApi {
        fun client(): SlackWebApiClient = SlackWebApiClient(
            workspaceId = "T123456",
            tokenProvider = SlackAccessTokenProvider { "xoxp-test-token" },
        )
    }

    private fun HttpExchange.query(): Map<String, String> =
        requestURI.rawQuery.orEmpty().split("&")
            .filter(String::isNotBlank)
            .associate { item ->
                URLDecoder.decode(item.substringBefore("="), StandardCharsets.UTF_8) to
                    URLDecoder.decode(item.substringAfter("=", ""), StandardCharsets.UTF_8)
            }

    private fun HttpExchange.respond(body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
