package dev.mariusz.sphinx.slackapi.mutations

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SlackApiMutationClientTest {
    @Test
    fun `post message sends exact channel and thread root without retry`() {
        val hits = AtomicInteger()
        FakeSlackApi { exchange ->
            hits.incrementAndGet()
            assertEquals("chat.postMessage", exchange.requestURI.path.substringAfterLast('/'))
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(body.contains("\"channel\":\"C123456\""))
            assertTrue(body.contains("\"thread_ts\":\"1700000000.000001\""))
            assertTrue(body.contains("\"client_msg_id\":\"123e4567-e89b-12d3-a456-426614174000\""))
            exchange.respond("""{"ok":true,"channel":"C123456","message":{"ts":"1700000001.000002","thread_ts":"1700000000.000001","user":"U999999","text":"reply"}}""")
        }.use { server ->
            val result = server.client().postMessage(
                "C123456",
                "reply",
                "1700000000.000001",
                "123e4567-e89b-12d3-a456-426614174000",
            )
            assertEquals("T123456", result.workspaceId)
            assertEquals("C123456", result.conversationId)
            assertEquals("1700000001.000002", result.messageTimestamp)
            assertEquals("1700000000.000001", result.threadRootTimestamp)
            assertEquals("U999999", result.userId)
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun `top level message omits thread root`() {
        FakeSlackApi { exchange ->
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(!body.contains("thread_ts"))
            exchange.respond("""{"ok":true,"channel":"D123456","message":{"ts":"1700000001.000002","user":"U999999","text":"hello"}}""")
        }.use { server ->
            val result = server.client().postMessage("D123456", "hello")
            assertNull(result.threadRootTimestamp)
        }
    }


    @Test
    fun `mark conversation read sends exact channel and timestamp without retry`() {
        val hits = AtomicInteger()
        FakeSlackApi { exchange ->
            hits.incrementAndGet()
            assertEquals("conversations.mark", exchange.requestURI.path.substringAfterLast('/'))
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(body.contains("\"channel\":\"D123456\""))
            assertTrue(body.contains("\"ts\":\"1700000001.000002\""))
            exchange.respond("""{"ok":true}""")
        }.use { server ->
            val result = server.client().markConversationRead("D123456", "1700000001.000002")
            assertEquals("T123456", result.workspaceId)
            assertEquals("D123456", result.conversationId)
            assertEquals("1700000001.000002", result.messageTimestamp)
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun `mark conversation read rejects malformed target before network`() {
        val hits = AtomicInteger()
        FakeSlackApi { exchange ->
            hits.incrementAndGet()
            exchange.respond("""{"ok":true}""")
        }.use { server ->
            val api = server.client()
            assertFailsWith<IllegalArgumentException> { api.markConversationRead("U123456", "1700000001.000002") }
            assertFailsWith<IllegalArgumentException> { api.markConversationRead("C123456", "bad") }
            assertEquals(0, hits.get())
        }
    }

    @Test
    fun `reaction add and remove use Slack write methods and exact target`() {
        val methods = mutableListOf<String>()
        FakeSlackApi { exchange ->
            methods += exchange.requestURI.path.substringAfterLast('/')
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(body.contains("\"channel\":\"G123456\""))
            assertTrue(body.contains("\"timestamp\":\"1700000001.000002\""))
            assertTrue(body.contains("\"name\":\"smile\""))
            exchange.respond("""{"ok":true}""")
        }.use { server ->
            val api = server.client()
            assertTrue(api.addReaction("G123456", "1700000001.000002", "smile").added)
            assertTrue(!api.removeReaction("G123456", "1700000001.000002", "smile").added)
            assertEquals(listOf("reactions.add", "reactions.remove"), methods)
        }
    }

    @Test
    fun `malformed ids and reaction names are rejected before network`() {
        val hits = AtomicInteger()
        FakeSlackApi { exchange ->
            hits.incrementAndGet()
            exchange.respond("""{"ok":true}""")
        }.use { server ->
            val api = server.client()
            assertFailsWith<IllegalArgumentException> { api.postMessage("U123456", "hello") }
            assertFailsWith<IllegalArgumentException> { api.postMessage("C123456", "  ") }
            assertFailsWith<IllegalArgumentException> {
                api.postMessage("C123456", "hello", clientMessageId = "not-a-uuid")
            }
            assertFailsWith<IllegalArgumentException> { api.addReaction("C123456", "bad", "smile") }
            assertFailsWith<IllegalArgumentException> { api.addReaction("C123456", "1700000001.000002", "bad emoji") }
            assertEquals(0, hits.get())
        }
    }

    @Test
    fun `response conversation mismatch is rejected`() {
        FakeSlackApi { exchange ->
            exchange.respond("""{"ok":true,"channel":"C654321","message":{"ts":"1700000001.000002","user":"U999999"}}""")
        }.use { server ->
            assertFailsWith<IllegalArgumentException> {
                server.client().postMessage("C123456", "hello")
            }
        }
    }

    private class FakeSlackApi(
        handler: (HttpExchange) -> Unit,
    ) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeSlackApi.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        fun client() = SlackApiMutationClient(
            workspaceId = "T123456",
            api = SlackWebApiClient(
                workspaceId = "T123456",
                tokenProvider = SlackAccessTokenProvider { "xoxp-test-token" },
                endpoints = SlackApiEndpoints(URI("http://127.0.0.1:${server.address.port}/api/")),
                retryPolicy = SlackApiRetryPolicy(
                    maxAttempts = 5,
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

    private fun HttpExchange.respond(body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
