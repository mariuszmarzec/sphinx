package dev.mariusz.sphinx.slackapi.unread

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackApiUnreadClientTest {
    @Test
    fun listsUserConversationsAndComputesUnreadMessagesAfterLastRead() {
        val calls = mutableListOf<String>()
        FakeApi { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            calls += method
            when (method) {
                "users.conversations" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"general","is_channel":true}],"response_metadata":{"next_cursor":""}}"""
                )
                "conversations.info" -> exchange.respond(
                    """{"ok":true,"channel":{"id":"C123456","last_read":"1700000000.000000","latest":{"ts":"1700000002.000000"}}}"""
                )
                "conversations.history" -> exchange.respond(
                    """{"ok":true,"messages":[
                        {"ts":"1700000002.000000","text":"unread two","user":"U111111"},
                        {"ts":"1700000001.000000","text":"unread one","user":"U222222"},
                        {"ts":"1700000000.000000","text":"read marker","user":"U333333"}
                    ],"has_more":false,"response_metadata":{"next_cursor":""}}"""
                )
                else -> error("Unexpected Slack API method $method")
            }
        }.use { api ->
            val result = api.client().readUnreadInventory()
            assertTrue(result.isComplete)
            assertEquals(1, result.scannedConversations)
            val conversation = result.conversations.single()
            assertEquals("C123456", conversation.conversationId)
            assertEquals(dev.mariusz.sphinx.domain.MessageReadState.UNREAD, conversation.readState)
            assertEquals(2, conversation.unreadMessages.size)
            assertEquals(listOf("unread one", "unread two"), conversation.unreadMessages.map { it.text })
            assertEquals(listOf("users.conversations", "conversations.info", "conversations.history"), calls)
        }
    }

    @Test
    fun directMessageUiUnreadCountIsReportedSeparatelyFromMessageInventory() {
        FakeApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "users.conversations" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"D123456","is_im":true,"user":"U111111"}],"response_metadata":{"next_cursor":""}}"""
                )
                "conversations.info" -> exchange.respond(
                    """{"ok":true,"channel":{"id":"D123456","last_read":"1700000000.000000","unread_count":3}}"""
                )
                "conversations.history" -> exchange.respond(
                    """{"ok":true,"messages":[],"has_more":false,"response_metadata":{"next_cursor":""}}"""
                )
                else -> error("Unexpected Slack API method")
            }
        }.use { api ->
            val conversation = api.client().readUnreadInventory().conversations.single()
            assertEquals(dev.mariusz.sphinx.domain.MessageReadState.UNREAD, conversation.readState)
            assertEquals(3, conversation.dmUnreadCount)
            assertTrue(conversation.unreadMessages.isEmpty())
            assertTrue(conversation.isComplete)
        }
    }

    @Test
    fun missingLastReadMarkerIsNotReportedAsCompleteEmptyConversation() {
        FakeApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "users.conversations" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"general","is_channel":true}],"response_metadata":{"next_cursor":""}}"""
                )
                "conversations.info" -> exchange.respond(
                    """{"ok":true,"channel":{"id":"C123456","latest":{"ts":"1700000002.000000"}}}"""
                )
                else -> error("History should not be requested without last_read")
            }
        }.use { api ->
            val result = api.client().readUnreadInventory()
            assertFalse(result.isComplete)
            assertEquals(dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN, result.conversations.single().readState)
        }
    }

    @Test
    fun inaccessibleConversationIsReturnedAsUnknownAndPartial() {
        FakeApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "users.conversations" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"restricted","is_channel":true}],"response_metadata":{"next_cursor":""}}"""
                )
                "conversations.info" -> exchange.respond(
                    """{"ok":false,"error":"missing_scope","needed":"channels:read","provided":"users:read"}"""
                )
                else -> error("History should not be requested when conversations.info fails")
            }
        }.use { api ->
            val result = api.client().readUnreadInventory()
            assertFalse(result.isComplete)
            assertEquals(1, result.failedConversations.size)
            assertEquals(dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN, result.conversations.single().readState)
            assertFalse(result.conversations.single().isComplete)
        }
    }
    @Test
    fun historyPageBoundIsExplicitlyIncomplete() {
        FakeApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "users.conversations" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"general","is_channel":true}],"response_metadata":{"next_cursor":""}}"""
                )
                "conversations.info" -> exchange.respond(
                    """{"ok":true,"channel":{"id":"C123456","last_read":"1700000000.000000"}}"""
                )
                "conversations.history" -> exchange.respond(
                    """{"ok":true,"messages":[{"ts":"1700000002.000000","text":"unread"}],"has_more":true,"response_metadata":{"next_cursor":"history-next"}}"""
                )
                else -> error("Unexpected Slack API method")
            }
        }.use { api ->
            val result = api.client(maxPages = 1).readUnreadInventory()
            assertFalse(result.isComplete)
            val conversation = result.conversations.single()
            assertEquals(dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN, conversation.readState)
            assertFalse(conversation.isComplete)
            assertEquals("history-next", conversation.nextCursor)
        }
    }

    private class FakeApi(private val handler: (HttpExchange) -> Unit) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeApi.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        fun client(maxPages: Int = 10): SlackApiUnreadClient {
            val api = SlackWebApiClient(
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
            )
            return SlackApiUnreadClient(
                workspaceId = "T123456",
                api = api,
                paginator = SlackApiPaginator(maxPages = maxPages),
            )
        }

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
