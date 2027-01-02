package dev.mariusz.sphinx.slackapi.http

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackWebApiClientTest {
    @Test
    fun refusesNonSlackHttpsHostsAndNonLoopbackHttpEndpoints() {
        assertFailsWith<IllegalArgumentException> {
            SlackApiEndpoints(URI("https://example.com/api/"))
        }
        assertFailsWith<IllegalArgumentException> {
            SlackApiEndpoints(URI("https://slack.com.evil.example/api/"))
        }
        assertFailsWith<IllegalArgumentException> {
            SlackApiEndpoints(URI("http://192.0.2.10:8765/api/"))
        }
        assertFailsWith<IllegalArgumentException> {
            SlackApiEndpoints(URI("https://slack.com/other/"))
        }
    }

    @Test
    fun sendsBearerAuthenticatedJsonAndReturnsSafeResponseMetadata() {
        var authorization: String? = null
        var contentType: String? = null
        var requestBody = ""
        FakeSlackServer { exchange ->
            authorization = exchange.requestHeaders.getFirst("Authorization")
            contentType = exchange.requestHeaders.getFirst("Content-Type")
            requestBody = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            exchange.responseHeaders.add("x-slack-req-id", "request-123")
            exchange.responseHeaders.add("x-oauth-scopes", "channels:read,chat:write")
            exchange.responseHeaders.add("x-accepted-oauth-scopes", "channels:history")
            exchange.respond(200, """{"ok":true,"team_id":"T123","channel":"C123"}""")
        }.use { server ->
            val response = server.client().call(
                method = "conversations.history",
                parameters = mapOf("channel" to "C123", "limit" to "10"),
                safety = SlackRequestSafety.READ_ONLY,
            )

            assertEquals("Bearer xoxp-test-token", authorization)
            assertTrue(contentType.orEmpty().startsWith("application/json"))
            assertTrue(requestBody.contains(""""channel":"C123""""))
            assertTrue(requestBody.contains(""""limit":"10""""))
            assertEquals("request-123", response.requestId)
            assertEquals(setOf("channels:read", "chat:write"), response.grantedScopes)
            assertEquals(setOf("channels:history"), response.acceptedScopes)
            assertEquals("C123", response.payload["channel"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun mapsMissingScopeAndDoesNotExposeRawSlackPayload() {
        FakeSlackServer { exchange ->
            exchange.responseHeaders.add("x-slack-req-id", "missing-scope-request")
            exchange.responseHeaders.add("x-accepted-oauth-scopes", "channels:history")
            exchange.respond(
                200,
                """{"ok":false,"error":"missing_scope","needed":"channels:history","provided":"channels:read","private":"message body must not enter the exception"}""",
            )
        }.use { server ->
            val error = assertFailsWith<SlackApiException> {
                server.client().call("conversations.history", safety = SlackRequestSafety.READ_ONLY)
            }
            assertEquals(SlackApiErrorCode.MISSING_SCOPE, error.code)
            assertEquals("missing_scope", error.slackError)
            assertEquals(setOf("channels:history"), error.missingScopes)
            assertEquals("missing-scope-request", error.requestId)
            assertFalse(error.message.orEmpty().contains("message body"))
        }
    }

    @Test
    fun retriesReadAfter429UsingRetryAfterHeader() {
        val calls = AtomicInteger()
        FakeSlackServer { exchange ->
            if (calls.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.respond(429, """{"ok":false,"error":"ratelimited"}""")
            } else {
                exchange.respond(200, """{"ok":true,"team_id":"T123"}""")
            }
        }.use { server ->
            val client = server.client(
                retryPolicy = SlackApiRetryPolicy(
                    maxAttempts = 2,
                    initialBackoff = Duration.ZERO,
                    maxBackoff = Duration.ZERO,
                    maxServerRetryDelay = Duration.ofSeconds(1),
                ),
            )

            val response = client.call("conversations.list", safety = SlackRequestSafety.READ_ONLY)

            assertEquals(2, calls.get())
            assertEquals(200, response.httpStatus)
        }
    }

    @Test
    fun preservesRetryAfterLongerThanOneDayAndDoesNotRetryEarly() {
        val calls = AtomicInteger()
        FakeSlackServer { exchange ->
            calls.incrementAndGet()
            exchange.responseHeaders.add("Retry-After", "86401")
            exchange.respond(429, """{"ok":false,"error":"ratelimited"}""")
        }.use { server ->
            val client = server.client(
                retryPolicy = SlackApiRetryPolicy(
                    maxAttempts = 3,
                    initialBackoff = Duration.ZERO,
                    maxBackoff = Duration.ZERO,
                    maxServerRetryDelay = Duration.ofSeconds(30),
                ),
            )

            val error = assertFailsWith<SlackApiException> {
                client.call("conversations.list", safety = SlackRequestSafety.READ_ONLY)
            }

            assertEquals(1, calls.get())
            assertEquals(SlackApiErrorCode.RATE_LIMITED, error.code)
            assertEquals(Duration.ofSeconds(86_401), error.retryAfter)
        }
    }

    @Test
    fun neverRetriesMutationAfterServerError() {
        val calls = AtomicInteger()
        FakeSlackServer { exchange ->
            calls.incrementAndGet()
            exchange.respond(500, """{"ok":false,"error":"server_error"}""")
        }.use { server ->
            val error = assertFailsWith<SlackApiException> {
                server.client().call(
                    method = "chat.postMessage",
                    parameters = mapOf("channel" to "C123", "text" to "hello"),
                    safety = SlackRequestSafety.MUTATING,
                )
            }

            assertEquals(1, calls.get())
            assertEquals(SlackApiErrorCode.HTTP_ERROR, error.code)
            assertEquals(500, error.httpStatus)
        }
    }

    @Test
    fun refusesResponseFromAnotherWorkspace() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"team_id":"T999"}""")
        }.use { server ->
            val error = assertFailsWith<SlackApiException> {
                server.client().call("auth.test", safety = SlackRequestSafety.READ_ONLY)
            }
            assertEquals(SlackApiErrorCode.WORKSPACE_MISMATCH, error.code)
        }
    }

    @Test
    fun paginationUsesOpaqueCursorsAndReportsCompleteness() {
        val requests = mutableListOf<Map<String, String>>()
        val pages = listOf(
            """{"ok":true,"members":[{"id":"U1"}],"response_metadata":{"next_cursor":"opaque-next"}}""",
            """{"ok":true,"members":[{"id":"U2"}],"response_metadata":{"next_cursor":""}}""",
        )
        val result = SlackApiPaginator(maxPages = 2).collect(
            request = { parameters ->
                requests += parameters
                val payload = Json.parseToJsonElement(pages[requests.size - 1]).jsonObject
                SlackApiResponse(payload, httpStatus = 200, requestId = "page-${requests.size}")
            },
            decodeItems = { payload -> payload["members"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content } },
            baseParameters = mapOf("types" to "public_channel,private_channel"),
            pageSize = 100,
        )

        assertEquals(listOf("U1", "U2"), result.items)
        assertTrue(result.isComplete)
        assertNull(result.nextCursor)
        assertEquals(2, result.pagesFetched)
        assertEquals("100", requests[0]["limit"])
        assertNull(requests[0]["cursor"])
        assertEquals("opaque-next", requests[1]["cursor"])
    }

    @Test
    fun paginationCanResumeFromAnOpaqueInitialCursor() {
        val requests = mutableListOf<Map<String, String>>()
        val result = SlackApiPaginator(maxPages = 2).collect(
            request = { parameters ->
                requests += parameters
                SlackApiResponse(
                    Json.parseToJsonElement(
                        """{"ok":true,"items":[2],"response_metadata":{"next_cursor":""}}""",
                    ).jsonObject,
                    httpStatus = 200,
                )
            },
            decodeItems = { payload -> payload["items"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() } },
            pageSize = 25,
            initialCursor = "opaque-resume-token",
        )

        assertEquals(listOf(2), result.items)
        assertTrue(result.isComplete)
        assertEquals(1, result.pagesFetched)
        assertEquals("opaque-resume-token", requests.single()["cursor"])
        assertEquals("25", requests.single()["limit"])
    }
    @Test
    fun paginationReturnsExplicitContinuationWhenPageBoundIsReached() {
        val result = SlackApiPaginator(maxPages = 1).collect(
            request = {
                SlackApiResponse(
                    Json.parseToJsonElement(
                        """{"ok":true,"items":[1],"response_metadata":{"next_cursor":"continue-here"}}""",
                    ).jsonObject,
                    httpStatus = 200,
                )
            },
            decodeItems = { payload -> payload["items"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() } },
        )

        assertEquals(listOf(1), result.items)
        assertFalse(result.isComplete)
        assertEquals("continue-here", result.nextCursor)
        assertEquals(1, result.pagesFetched)
    }

    @Test
    fun paginationRejectsRepeatedCursorInsteadOfLooping() {
        val error = assertFailsWith<SlackApiException> {
            SlackApiPaginator(maxPages = 5).collect(
                request = {
                    SlackApiResponse(
                        Json.parseToJsonElement(
                            """{"ok":true,"response_metadata":{"next_cursor":"same"}}""",
                        ).jsonObject,
                        httpStatus = 200,
                    )
                },
                decodeItems = { emptyList<String>() },
            )
        }
        assertEquals(SlackApiErrorCode.INVALID_PAGINATION, error.code)
    }

    @Test
    fun cacheIsWorkspaceScopedExpiresAndCanBeInvalidated() {
        val clock = MutableClock(Instant.parse("2026-12-31T00:00:00Z"))
        val cache = SlackApiResponseCache(clock)
        val value = Json.parseToJsonElement("""{"ok":true,"value":"cached"}""").jsonObject
        cache.put("T123", "users.list", value, Duration.ofSeconds(10))

        assertEquals(value, cache.get("T123", "users.list"))
        assertNull(cache.get("T999", "users.list"))

        clock.advance(Duration.ofSeconds(11))
        assertNull(cache.get("T123", "users.list"))

        cache.put("T123", "users.list", value, Duration.ofMinutes(1))
        cache.put("T123", "conversations.list", value, Duration.ofMinutes(1))
        cache.invalidate("T123", "users.list")
        assertNull(cache.get("T123", "users.list"))
        assertEquals(value, cache.get("T123", "conversations.list"))

        cache.invalidateWorkspace("T123")
        assertNull(cache.get("T123", "conversations.list"))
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

        fun client(
            retryPolicy: SlackApiRetryPolicy = SlackApiRetryPolicy(
                maxAttempts = 1,
                initialBackoff = Duration.ZERO,
                maxBackoff = Duration.ZERO,
                maxServerRetryDelay = Duration.ZERO,
            ),
        ): SlackWebApiClient = SlackWebApiClient(
            workspaceId = "T123",
            tokenProvider = SlackAccessTokenProvider { "xoxp-test-token" },
            endpoints = SlackApiEndpoints(URI("http://127.0.0.1:${server.address.port}/api/")),
            retryPolicy = retryPolicy,
            requestTimeout = Duration.ofSeconds(2),
        )

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) {
            current = current.plus(duration)
        }
    }
}
