package dev.mariusz.sphinx.slackapi.directory

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackApiDirectoryClientTest {
    @Test
    fun usersListUsesCursorPagingAndAmbiguousNamesReturnEveryCandidate() {
        val cursors = mutableListOf<String?>()
        FakeSlackServer { exchange ->
            val cursor = exchange.query()["cursor"]
            cursors += cursor
            if (cursor == null) {
                exchange.respond(200, """{"ok":true,"members":[
                    {"id":"U111111","name":"alex.one","real_name":"Alex Doe","profile":{"display_name":"Alex"}},
                    {"id":"U222222","name":"alex.two","real_name":"Alex Doe","profile":{"display_name":"Alex"}}
                ],"response_metadata":{"next_cursor":"opaque-next"}}""")
            } else {
                exchange.respond(200, """{"ok":true,"members":[],"response_metadata":{"next_cursor":""}}""")
            }
        }.use { server ->
            val result = server.directory(pageSize = 2).searchUsers("Alex")
            assertEquals(SlackApiResolutionStatus.AMBIGUOUS, result.status)
            assertEquals(setOf("U111111", "U222222"), result.matches.map { it.user.id }.toSet())
            assertTrue(result.isComplete)
            assertEquals(listOf(null, "opaque-next"), cursors)
        }
    }

    @Test
    fun exactUserIdUsesUsersInfo() {
        val methods = mutableListOf<String>()
        FakeSlackServer { exchange ->
            methods += exchange.requestURI.path.substringAfterLast("/")
            exchange.respond(200, """{"ok":true,"user":{"id":"U123456","name":"alex","real_name":"Alex Doe","profile":{"display_name":"Alex","email":"alex@example.com"}}}""")
        }.use { server ->
            val result = server.directory().searchUsers("U123456")
            assertEquals(SlackApiResolutionStatus.UNIQUE, result.status)
            assertEquals("U123456", result.matches.single().user.id)
            assertEquals(listOf("users.info"), methods)
        }
    }

    @Test
    fun exactEmailUsesUsersLookupByEmail() {
        val methods = mutableListOf<String>()
        FakeSlackServer { exchange ->
            methods += exchange.requestURI.path.substringAfterLast("/")
            exchange.respond(200, """{"ok":true,"user":{"id":"U123456","name":"alex","profile":{"display_name":"Alex","email":"alex@example.com"}}}""")
        }.use { server ->
            val result = server.directory().searchUsers("alex@example.com")
            assertEquals(SlackApiResolutionStatus.UNIQUE, result.status)
            assertEquals("EXACT_EMAIL", result.matches.single().matchType)
            assertEquals(listOf("users.lookupByEmail"), methods)
        }
    }

    @Test
    fun missingEmailScopeIsReturnedAsTypedErrorWithoutFallback() {
        val methods = mutableListOf<String>()
        FakeSlackServer { exchange ->
            methods += exchange.requestURI.path.substringAfterLast("/")
            exchange.respond(200, """{"ok":false,"error":"missing_scope","needed":"users:read.email"}""")
        }.use { server ->
            val error = assertFailsWith<SlackApiException> {
                server.directory().searchUsers("alex@example.com")
            }
            assertEquals(SlackApiErrorCode.MISSING_SCOPE, error.code)
            assertEquals(setOf("users:read.email"), error.missingScopes)
            assertEquals(listOf("users.lookupByEmail"), methods)
        }
    }

    @Test
    fun conversationsListDistinguishesChannelDmAndMpim() {
        var requestedTypes: String? = null
        var excludeArchived: String? = null
        FakeSlackServer { exchange ->
            requestedTypes = exchange.query()["types"]
            excludeArchived = exchange.query()["exclude_archived"]
            exchange.respond(200, """{"ok":true,"channels":[
                {"id":"C123456","name":"general","is_channel":true,"is_private":false,"is_archived":false},
                {"id":"G123456","name":"private-team","is_group":true,"is_private":true,"is_archived":true},
                {"id":"D123456","is_im":true,"user":"U123456"},
                {"id":"G654321","is_mpim":true,"name":"alex,sam","num_members":3,"members":["U123456","U234567","U345678"]}
            ],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            val result = server.directory().listConversations(includeArchived = true)
            assertEquals("im,mpim,private_channel,public_channel", requestedTypes)
            assertEquals("false", excludeArchived)
            assertEquals(4, result.items.size)
            assertEquals(SlackApiConversationKind.CHANNEL, result.items[0].kind)
            assertTrue(result.items[1].isPrivate == true)
            assertTrue(result.items[1].isArchived)
            assertEquals(SlackApiConversationKind.DIRECT_MESSAGE, result.items[2].kind)
            assertEquals("U123456", result.items[2].userId)
            assertEquals(SlackApiConversationKind.GROUP_DIRECT_MESSAGE, result.items[3].kind)
            assertEquals(listOf("U123456", "U234567", "U345678"), result.items[3].memberIds)
            assertEquals(3, result.items[3].memberCount)
        }
    }

    @Test
    fun duplicateChannelNamesReturnAmbiguousCandidates() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"channels":[
                {"id":"C111111","name":"engineering","is_channel":true},
                {"id":"G222222","name":"engineering-private","is_group":true,"is_private":true}
            ],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            val result = server.directory().searchConversations("engineering", SlackApiConversationKind.CHANNEL)
            assertEquals(SlackApiResolutionStatus.AMBIGUOUS, result.status)
            assertEquals(2, result.conversations.size)
        }
    }

    @Test
    fun pageBoundProducesIncompleteResolutionNotFalseNotFound() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"members":[{"id":"U111111","name":"alex"}],"response_metadata":{"next_cursor":"more"}}""")
        }.use { server ->
            val result = server.directory(maxPages = 1).searchUsers("alex")
            assertEquals(SlackApiResolutionStatus.INCOMPLETE, result.status)
            assertFalse(result.isComplete)
            assertEquals("more", result.nextCursor)
            assertEquals(1, result.matches.size)
        }
    }

    @Test
    fun openingDmNeverCreatesByDefaultAndMutationsAreNotRetried() {
        val calls = AtomicInteger()
        var body = ""
        FakeSlackServer { exchange ->
            calls.incrementAndGet()
            body = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            exchange.respond(200, """{"ok":true,"channel":{"id":"D123456","is_im":true,"user":"U123456"}}""")
        }.use { server ->
            val result = server.directory().openDirectConversation(listOf("U123456"))
            assertEquals(SlackApiConversationKind.DIRECT_MESSAGE, result.kind)
            assertTrue(body.contains(""""users":"U123456""""))
            assertTrue(body.contains(""""prevent_creation":"true""""))
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun openingMpimRequiresUniqueCanonicalUserIds() {
        var body = ""
        FakeSlackServer { exchange ->
            body = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            exchange.respond(200, """{"ok":true,"channel":{"id":"G123456","is_mpim":true,"name":"alex,sam","num_members":3}}""")
        }.use { server ->
            val directory = server.directory()
            val result = directory.openDirectConversation(listOf("U123456", "U234567"))
            assertEquals(SlackApiConversationKind.GROUP_DIRECT_MESSAGE, result.kind)
            assertTrue(body.contains("U123456,U234567"))
            assertTrue(body.contains(""""prevent_creation":"true""""))
            assertFailsWith<IllegalArgumentException> { directory.openDirectConversation(listOf("U123456", "U123456")) }
            assertFailsWith<IllegalArgumentException> { directory.openDirectConversation(listOf("bad-id")) }
        }
    }

    private class FakeSlackServer(private val handler: (HttpExchange) -> Unit) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeSlackServer.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        fun directory(pageSize: Int = 200, maxPages: Int = 100): SlackApiDirectoryClient {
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
            return SlackApiDirectoryClient(
                workspaceId = "T123456",
                api = api,
                pageSize = pageSize,
                paginator = SlackApiPaginator(maxPages),
            )
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.query(): Map<String, String> =
        requestURI.rawQuery.orEmpty().split("&")
            .filter(String::isNotBlank)
            .associate { item ->
                URLDecoder.decode(item.substringBefore("="), StandardCharsets.UTF_8) to
                    URLDecoder.decode(item.substringAfter("=", ""), StandardCharsets.UTF_8)
            }

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
