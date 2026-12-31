package dev.mariusz.sphinx.slackapi.http

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackWebApiClientTest {
    @Test
    fun rejectsNonSlackRemoteBaseUriToProtectBearerToken() {
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            SlackWebApiClient(
                tokenProvider = SlackAccessTokenProvider { "xoxp-test-user-token" },
                baseUri = URI("https://attacker.example/api/"),
                transport = ScriptedTransport(),
            )
        }
    }

    @Test
    fun malformedJsonAfterWriteIsAnAmbiguousOutcome() {
        val client = client(ScriptedTransport(response(200, "not-json")))
        val failure = assertIs<SlackApiResult.Failure>(client.execute(writeRequest()))
        assertEquals(SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME, failure.error.code)
        assertTrue(failure.error.outcomeMayBeUnknown)
    }

    @Test
    fun successfulReadUsesBearerTokenAndReturnsSlackRequestId() {
        val transport = ScriptedTransport(response(
            status = 200,
            body = """{"ok":true,"channels":[{"id":"C123"}]}""",
            headers = mapOf("x-slack-req-id" to listOf("req-123")),
        ))
        val client = client(transport)

        val result = client.execute(readRequest())

        val success = assertIs<SlackApiResult.Success>(result)
        assertEquals(200, success.httpStatus)
        assertEquals("req-123", success.requestId)
        assertEquals(1, success.attempts)
        assertEquals("C123", success.body["channels"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content)
        val sent = transport.requests.single()
        assertEquals("Bearer xoxp-test-user-token", sent.headers().firstValue("Authorization").orElse(null))
        assertEquals("application/json; charset=utf-8", sent.headers().firstValue("Content-Type").orElse(null))
        assertEquals("POST", sent.method())
        assertTrue(sent.uri().toString().endsWith("/conversations.list"))
        assertTrue(sent.bodyPublisher().isPresent)
    }

    @Test
    fun missingScopeIsTypedAndIncludesNeededAndProvidedScopes() {
        val client = client(ScriptedTransport(response(
            status = 200,
            body = """{"ok":false,"error":"missing_scope","needed":"channels:history,groups:history","provided":"channels:read"}""",
        )))

        val failure = assertIs<SlackApiResult.Failure>(client.execute(readRequest()))
        assertEquals(SlackApiErrorCode.MISSING_SCOPE, failure.error.code)
        assertEquals(setOf("channels:history", "groups:history"), failure.error.neededScopes)
        assertEquals(setOf("channels:read"), failure.error.providedScopes)
        assertFalse(failure.error.message.contains("xoxp"))
    }

    @Test
    fun http401IsMappedToAuthenticationRequired() {
        val client = client(ScriptedTransport(response(
            status = 401,
            body = """{"ok":false,"error":"invalid_auth"}""",
        )))
        val failure = assertIs<SlackApiResult.Failure>(client.execute(readRequest()))
        assertEquals(SlackApiErrorCode.AUTHENTICATION_REQUIRED, failure.error.code)
        assertEquals(401, failure.error.httpStatus)
    }

    @Test
    fun http403MissingScopePreservesRequiredScopes() {
        val client = client(ScriptedTransport(response(
            status = 403,
            body = """{"ok":false,"error":"missing_scope","needed":"users:read.email","provided":"users:read"}""",
        )))
        val failure = assertIs<SlackApiResult.Failure>(client.execute(readRequest()))
        assertEquals(SlackApiErrorCode.MISSING_SCOPE, failure.error.code)
        assertEquals(setOf("users:read.email"), failure.error.neededScopes)
        assertEquals(setOf("users:read"), failure.error.providedScopes)
    }

    @Test
    fun httpTimeoutAfterWriteIsAmbiguousAndNeverRetried() {
        val transport = ScriptedTransport(HttpTimeoutException("request timed out"))
        val client = client(transport, sleeper = SlackApiSleeper { error("writes must never be retried") })
        val failure = assertIs<SlackApiResult.Failure>(client.execute(writeRequest()))
        assertEquals(SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME, failure.error.code)
        assertTrue(failure.error.outcomeMayBeUnknown)
        assertEquals(1, failure.attempts)
    }

    @Test
    fun invalidAuthIsMappedToAuthenticationRequired() {
        val client = client(ScriptedTransport(response(
            status = 200,
            body = """{"ok":false,"error":"invalid_auth"}""",
        )))

        val failure = assertIs<SlackApiResult.Failure>(client.execute(readRequest()))
        assertEquals(SlackApiErrorCode.AUTHENTICATION_REQUIRED, failure.error.code)
        assertTrue(failure.error.message.contains("Reconnect"))
    }

    @Test
    fun readRateLimitHonorsRetryAfterAndRetriesWithinConfiguredBound() {
        val transport = ScriptedTransport(
            response(429, """{"ok":false,"error":"ratelimited"}""", mapOf("Retry-After" to listOf("3"))),
            response(200, """{"ok":true,"channels":[]}"""),
        )
        val delays = mutableListOf<Duration>()
        val client = client(transport, sleeper = SlackApiSleeper { delays += it })

        val success = assertIs<SlackApiResult.Success>(client.execute(readRequest()))
        assertEquals(2, success.attempts)
        assertEquals(listOf(Duration.ofSeconds(3)), delays)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun excessiveRetryAfterIsReturnedWithoutSleepingOrRetrying() {
        val transport = ScriptedTransport(
            response(429, """{"ok":false,"error":"ratelimited"}""", mapOf("Retry-After" to listOf("60"))),
            response(200, """{"ok":true}"""),
        )
        val delays = mutableListOf<Duration>()
        val client = client(transport, sleeper = SlackApiSleeper { delays += it })

        val failure = assertIs<SlackApiResult.Failure>(client.execute(readRequest()))
        assertEquals(SlackApiErrorCode.RATE_LIMITED, failure.error.code)
        assertEquals(Duration.ofSeconds(60), failure.error.retryAfter)
        assertTrue(delays.isEmpty())
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun writeRateLimitIsNotAutomaticallyRetried() {
        val transport = ScriptedTransport(
            response(429, """{"ok":false,"error":"ratelimited"}""", mapOf("Retry-After" to listOf("1"))),
            response(200, """{"ok":true,"ts":"123.456"}"""),
        )
        val client = client(transport, sleeper = SlackApiSleeper { error("writes must never be retried") })

        val failure = assertIs<SlackApiResult.Failure>(client.execute(writeRequest()))
        assertEquals(SlackApiErrorCode.RATE_LIMITED, failure.error.code)
        assertEquals(1, failure.attempts)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun readServerErrorRetriesButWriteServerErrorIsAmbiguousAndNotRetried() {
        val readTransport = ScriptedTransport(
            response(503, """{"ok":false,"error":"internal_error"}"""),
            response(200, """{"ok":true,"messages":[]}"""),
        )
        val delays = mutableListOf<Duration>()
        val read = client(readTransport, sleeper = SlackApiSleeper { delays += it })
        val readSuccess = assertIs<SlackApiResult.Success>(read.execute(readRequest()))
        assertEquals(2, readSuccess.attempts)
        assertEquals(listOf(Duration.ofMillis(250)), delays)

        val writeTransport = ScriptedTransport(
            response(503, """{"ok":false,"error":"internal_error"}"""),
            response(200, """{"ok":true}"""),
        )
        val write = client(writeTransport)
        val writeFailure = assertIs<SlackApiResult.Failure>(write.execute(writeRequest()))
        assertEquals(SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME, writeFailure.error.code)
        assertTrue(writeFailure.error.outcomeMayBeUnknown)
        assertEquals(1, writeFailure.attempts)
        assertEquals(1, writeTransport.requests.size)
    }

    @Test
    fun networkFailureForWriteIsAmbiguousAndNeverRetried() {
        val transport = ScriptedTransport(IOException("connection dropped"))
        val client = client(transport)

        val failure = assertIs<SlackApiResult.Failure>(client.execute(writeRequest()))
        assertEquals(SlackApiErrorCode.AMBIGUOUS_WRITE_OUTCOME, failure.error.code)
        assertTrue(failure.error.outcomeMayBeUnknown)
        assertEquals(1, failure.attempts)
        assertTrue(failure.error.message.contains("Verify"))
    }

    @Test
    fun networkFailureForReadIsRetryableInPrincipleButBounded() {
        val transport = ScriptedTransport(
            IOException("network unavailable"),
            response(200, """{"ok":true,"messages":[]}"""),
        )
        val delays = mutableListOf<Duration>()
        val client = client(transport, sleeper = SlackApiSleeper { delays += it })

        val success = assertIs<SlackApiResult.Success>(client.execute(readRequest()))
        assertEquals(2, success.attempts)
        assertEquals(listOf(Duration.ofMillis(250)), delays)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun malformedSlackJsonIsTypedAndDoesNotExposeRawBody() {
        val transport = ScriptedTransport(response(200, "super-secret-body"))
        val failure = assertIs<SlackApiResult.Failure>(client(transport).execute(readRequest()))
        assertEquals(SlackApiErrorCode.INVALID_RESPONSE, failure.error.code)
        assertFalse(failure.error.message.contains("super-secret"))
    }

    @Test
    fun oauthAuthenticationFailureMapsToTypedAuthenticationResult() {
        val noTokenClient = SlackWebApiClient(
            tokenProvider = SlackAccessTokenProvider { throw dev.mariusz.sphinx.slackapi.oauth.SlackOAuthException(
                "private detail must not leak xoxp-token", "AUTHENTICATION_REQUIRED",
            ) },
            transport = ScriptedTransport(),
        )

        val failure = assertIs<SlackApiResult.Failure>(noTokenClient.execute(readRequest()))
        assertEquals(SlackApiErrorCode.AUTHENTICATION_REQUIRED, failure.error.code)
        assertFalse(failure.error.message.contains("private detail"))
    }

    @Test
    fun clientCachesOnlyOptedInReadsAndWritesInvalidateWorkspaceCache() {
        val cache = SlackApiResponseCache(maxEntries = 8)
        val transport = ScriptedTransport(
            response(200, """{"ok":true,"channels":[{"id":"CACHED"}]}"""),
            response(200, """{"ok":true,"ts":"123.456"}"""),
            response(200, """{"ok":true,"channels":[{"id":"FRESH"}]}"""),
        )
        val client = client(transport, cache = cache)
        val cachedRequest = readRequest().copy(cacheTtl = Duration.ofMinutes(1))

        assertIs<SlackApiResult.Success>(client.execute(cachedRequest))
        val cached = assertIs<SlackApiResult.Success>(client.execute(cachedRequest))
        assertTrue(cached.fromCache)
        assertEquals(1, transport.requests.size)

        assertIs<SlackApiResult.Success>(client.execute(writeRequest()))
        val fresh = assertIs<SlackApiResult.Success>(client.execute(cachedRequest))
        assertFalse(fresh.fromCache)
        assertEquals("FRESH", fresh.body["channels"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(3, transport.requests.size)
    }

    @Test
    fun jdkTransportPostsToLoopbackServerWithBearerHeaderAndJsonBody() {
        var authorization: String? = null
        var method: String? = null
        var requestBody: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/conversations.list") { exchange ->
                authorization = exchange.requestHeaders.getFirst("Authorization")
                method = exchange.requestMethod
                requestBody = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                val bytes = """{"ok":true,"channels":[]}""".toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("x-slack-req-id", "loopback-req")
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val client = SlackWebApiClient(
                tokenProvider = SlackAccessTokenProvider { "xoxp-loopback" },
                baseUri = URI("http://127.0.0.1:${server.address.port}/api/"),
            )
            val success = assertIs<SlackApiResult.Success>(client.execute(readRequest()))
            assertEquals("loopback-req", success.requestId)
            assertEquals("Bearer xoxp-loopback", authorization)
            assertEquals("POST", method)
            assertTrue(requestBody.orEmpty().contains("\"limit\":100"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rateLimitWindowIsScopedToWorkspaceAndMethod() {
        val transport = ScriptedTransport(
            response(429, """{"ok":false,"error":"ratelimited"}""", mapOf("Retry-After" to listOf("2"))),
            response(200, """{"ok":true,"members":[]}"""),
            response(200, """{"ok":true,"members":[]}"""),
        )
        val delays = mutableListOf<Duration>()
        val client = SlackWebApiClient(
            tokenProvider = SlackAccessTokenProvider { "xoxp-test-user-token" },
                transport = transport,
            retryPolicy = SlackApiRetryPolicy(maxReadRetries = 0),
            sleeper = SlackApiSleeper { delays += it },
        )
        val request = SlackApiRequest(method = "users.list", workspaceKey = "T123:U456")

        val first = assertIs<SlackApiResult.Failure>(client.execute(request))
        assertEquals(SlackApiErrorCode.RATE_LIMITED, first.error.code)
        assertIs<SlackApiResult.Success>(client.execute(request))
        assertIs<SlackApiResult.Success>(client.execute(request.copy(workspaceKey = "T999:U888")))

        assertEquals(listOf(Duration.ofSeconds(2)), delays)
        assertEquals(3, transport.requests.size)
    }

    private fun client(
        transport: SlackHttpTransport,
        sleeper: SlackApiSleeper = SlackApiSleeper { },
        cache: SlackApiResponseCache? = null,
    ) = SlackWebApiClient(
        tokenProvider = SlackAccessTokenProvider { "xoxp-test-user-token" },
        baseUri = URI("https://slack.test/api/"),
        transport = transport,
        retryPolicy = SlackApiRetryPolicy(maxReadRetries = 2, baseDelay = Duration.ofMillis(250), maxDelay = Duration.ofSeconds(5)),
        sleeper = sleeper,
        cache = cache,
    )

    private fun readRequest() = SlackApiRequest(
        method = "conversations.list",
        workspaceKey = "T123:U456",
        parameters = Json.parseToJsonElement("""{"limit":100}""").jsonObject,
    )

    private fun writeRequest() = SlackApiRequest(
        method = "chat.postMessage",
        workspaceKey = "T123:U456",
        parameters = Json.parseToJsonElement("""{"channel":"C123","text":"hello"}""").jsonObject,
        operation = SlackApiOperation.WRITE,
    )

    private fun response(
        status: Int,
        body: String,
        headers: Map<String, List<String>> = emptyMap(),
    ) = SlackHttpResponse(status, headers, body)

    private class ScriptedTransport(vararg outcomes: Any) : SlackHttpTransport {
        private val scripted = ArrayDeque(outcomes.toList())
        val requests = mutableListOf<java.net.http.HttpRequest>()

        override fun send(request: java.net.http.HttpRequest): SlackHttpResponse {
            requests += request
            val outcome = scripted.removeFirst()
            return when (outcome) {
                is SlackHttpResponse -> outcome
                is IOException -> throw outcome
                is InterruptedException -> throw outcome
                else -> error("Unsupported scripted transport outcome.")
            }
        }
    }
}
