package dev.mariusz.sphinx.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadContextCompleteness
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.history.SlackApiHistoryClient
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SlackApiDirectoryApplicationApiTest {
    @Test
    fun userResolutionAndSearchToolShareOneCompleteDirectoryRead() = runBlocking {
        val calls = AtomicInteger()
        FakeSlackServer { exchange ->
            calls.incrementAndGet()
            exchange.respond(200, """{"ok":true,"team_id":"T123456","members":[
                {"id":"U111111","name":"alex.one","real_name":"Alex Doe","profile":{"display_name":"Alex"}},
                {"id":"U222222","name":"alex.two","real_name":"Alex Doe","profile":{"display_name":"Alex"}}
            ],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            val api = server.applicationApi()
            val resolved = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.DestinationResolution>>(
                api.resolveDestination(
                    DestinationQuery(server.workspace, DestinationKind.USER, "Alex", limit = 20),
                ),
            )

            assertEquals(2, resolved.value.candidates.size)
            assertTrue(resolved.value.candidates.all { it is MessagingDestination.User })
            val matches = api.searchUserDirectory("Alex", 20)
            assertEquals(setOf("U111111", "U222222"), matches.map { it.user.userId }.toSet())
            assertEquals(1, calls.get(), "MCP search should reuse the resolver's result instead of reading users twice")
            assertTrue(api.supportsLiveUserSearch)
            assertTrue(api.supports(ConnectorCapability.RESOLVE_USERS))
            assertTrue(api.supports(ConnectorCapability.RESOLVE_CHANNELS))
            assertTrue(api.supports(ConnectorCapability.RESOLVE_GROUP_DIRECT_MESSAGES))
            assertTrue(!api.supports(ConnectorCapability.SEND_MESSAGES))
        }
    }

    @Test
    fun channelAndMpimResolutionKeepTheirDomainDestinationKinds() = runBlocking {
        FakeSlackServer { exchange ->
            val types = exchange.query()["types"].orEmpty()
            if (types.contains("mpim")) {
                exchange.respond(200, """{"ok":true,"channels":[
                    {"id":"G123456","is_mpim":true,"name":"alex,sam","num_members":3,"members":["U111111","U222222","U333333"]}
                ],"response_metadata":{"next_cursor":""}}""")
            } else {
                exchange.respond(200, """{"ok":true,"channels":[
                    {"id":"C123456","name":"engineering","is_channel":true,"is_private":true,"is_archived":false}
                ],"response_metadata":{"next_cursor":""}}""")
            }
        }.use { server ->
            val api = server.applicationApi()
            val channel = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.DestinationResolution>>(
                api.resolveDestination(
                    DestinationQuery(server.workspace, DestinationKind.CHANNEL, "engineering"),
                ),
            ).value.candidates.single()
            assertIs<MessagingDestination.Channel>(channel)
            assertEquals("C123456", channel.conversationId.value)
            assertEquals("engineering", channel.channelName)

            val group = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.DestinationResolution>>(
                api.resolveDestination(
                    DestinationQuery(server.workspace, DestinationKind.GROUP_DIRECT_MESSAGE, "alex,sam"),
                ),
            ).value.candidates.single()
            assertIs<MessagingDestination.GroupDirectMessage>(group)
            assertEquals("G123456", group.conversationId.value)
            assertEquals(setOf("U111111", "U222222", "U333333"), group.participants?.map { it.id.value }?.toSet())
        }
    }

    @Test
    fun incompleteDirectoryIsNotReportedAsAnEmptyOrDefinitiveResult() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"members":[{"id":"U111111","name":"alex"}],"response_metadata":{"next_cursor":"more"}}""")
        }.use { server ->
            val api = server.applicationApi(maxPages = 1)
            val failure = assertIs<ConnectorResult.Failure>(
                api.resolveDestination(
                    DestinationQuery(server.workspace, DestinationKind.USER, "alex"),
                ),
            )
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DIRECTORY_INCOMPLETE", error.code)
            assertTrue(error.retryable)
        }
    }

    @Test
    fun missingEmailScopeIsMappedToActionableConnectorFailure() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":false,"error":"missing_scope","needed":"users:read.email"}""")
        }.use { server ->
            val failure = assertIs<ConnectorResult.Failure>(
                server.applicationApi().resolveDestination(
                    DestinationQuery(server.workspace, DestinationKind.USER, "alex@example.com"),
                ),
            )
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_MISSING_SCOPE", error.code)
            assertTrue(error.detail.contains("users:read.email"))
        }
    }

    @Test
    fun conversationHistoryAndThreadsAreAdvertisedAndReturnedThroughTheSharedMcpApi() = runBlocking {
        var methods = mutableListOf<String>()
        FakeSlackServer { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            methods += method
            when (method) {
                "conversations.history" -> exchange.respond(
                    200,
                    """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","thread_ts":"1735689600.000000","reply_count":1,"user":"U111111","text":"root"}
                    ],"response_metadata":{"next_cursor":""}}""",
                )
                "conversations.replies" -> exchange.respond(
                    200,
                    """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","user":"U111111","text":"root"},
                        {"ts":"1735689601.000000","thread_ts":"1735689600.000000","user":"U222222","text":"reply"}
                    ],"response_metadata":{"next_cursor":""}}""",
                )
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val api = server.applicationApi()
            val result = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.MessagePage>>(
                api.getConversationHistory(
                    ConversationHistoryQuery(
                        conversation = ScopedConversationReference(
                            workspace = server.workspace,
                            id = ConversationId("C123456"),
                            kind = ConversationKind.PUBLIC_CHANNEL,
                        ),
                    ),
                ),
            )

            assertTrue(api.supports(ConnectorCapability.READ_CONVERSATION_HISTORY))
            assertTrue(api.supports(ConnectorCapability.READ_THREADS))
            assertEquals("root", result.value.messages.single().body)
            assertEquals(ThreadContextCompleteness.COMPLETE, result.value.messages.single().threadContext?.completeness)
            assertEquals("reply", result.value.messages.single().threadContext?.replies?.single()?.body)
            assertEquals(
                listOf("conversations.history", "conversations.replies", "chat.getPermalink"),
                methods,
            )
            assertTrue(!api.supports(ConnectorCapability.READ_RECENT_MESSAGES))
        }
    }

    @Test
    fun inaccessibleConversationHistoryMapsToTypedConnectorFailure() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":false,"error":"channel_not_found"}""")
        }.use { server ->
            val failure = assertIs<ConnectorResult.Failure>(
                server.applicationApi().getConversationHistory(
                    ConversationHistoryQuery(
                        ScopedConversationReference(
                            server.workspace,
                            ConversationId("G123456"),
                            ConversationKind.PRIVATE_CHANNEL,
                        ),
                    ),
                ),
            )
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_HISTORY_INACCESSIBLE", error.code)
            assertTrue(!error.retryable)
        }
    }

    @Test
    fun nonDirectoryApiOperationsStayExplicitlyUnavailableAfterOAuthIsConnected() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"members":[],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            val api = server.applicationApi()
            val failure = assertIs<ConnectorResult.Failure>(
                api.getRecentMessages(RecentMessagesQuery(workspace = server.workspace)),
            )
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_API_OPERATION_NOT_IMPLEMENTED", error.code)
        }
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

        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T123456"),
            displayName = "Slack API test workspace",
        )

        fun applicationApi(maxPages: Int = 100): SlackApiDirectoryApplicationApi {
            val client = SlackWebApiClient(
                workspaceId = workspace.id.value,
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
            val user = UserReference(workspace, UserId("U999999"))
            val unavailable = SlackApiAuthenticationRequired(
                workspace = workspace,
                currentUser = user,
                outboundPolicy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing()),
                protectedOperationError = ConnectorError.Failed(
                    "SLACK_API_OPERATION_NOT_IMPLEMENTED",
                    "Not implemented in the API test adapter.",
                    false,
                ),
            )
            return SlackApiDirectoryApplicationApi(
                unavailableApi = unavailable,
                directory = SlackApiDirectoryClient(
                    workspaceId = workspace.id.value,
                    api = client,
                    paginator = SlackApiPaginator(maxPages),
                ),
                history = SlackApiHistoryClient(
                    workspace = workspace,
                    api = client,
                ),
                clock = FixedClock(Instant.parse("2026-12-31T00:00:00Z")),
            )
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private class FixedClock(private val current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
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
