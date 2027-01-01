package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadState
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateSnapshot
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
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
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.history.SlackApiHistoryClient
import dev.mariusz.sphinx.slackapi.search.SlackApiSearchClient
import dev.mariusz.sphinx.slackapi.unread.SlackApiUnreadClient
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
    fun `API application facade advertises injected guarded send and thread-send capability`() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true}""")
        }.use { server ->
            val currentUser = UserReference(server.workspace, UserId("U999999"))
            val connector = SlackApiOutboundMessagingConnector(
                workspace = server.workspace,
                currentUser = currentUser,
                directory = SlackApiDirectoryClient(server.workspace.id.value, server.client()),
                mutations = dev.mariusz.sphinx.slackapi.mutations.SlackApiMutationClient(
                    server.workspace.id.value,
                    server.client(),
                ),
                outboundPolicy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing()),
                auditRecorder = OutboundAuditRecorder.NoOp,
                denialNotifier = OutboundDenialNotifier.NoOp,
                sendEnabled = true,
                reactionsEnabled = false,
            )
            val messaging = MessagingApplicationApi(
                connector = connector,
                workspace = server.workspace,
                currentUser = currentUser,
            )
            val api = server.applicationApi(outboundMessaging = messaging)

            assertTrue(api.supports(ConnectorCapability.SEND_MESSAGES))
            assertTrue(api.supportsThreadSend())
            assertTrue(!api.supports(ConnectorCapability.MODIFY_EMOJI_REACTIONS))
        }
    }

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
            assertTrue(!api.supportsThreadSend())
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
    fun apiHistoryUsesTheSelectedWorkspaceClientAndAdvertisesHistoryCapabilities() = runBlocking {
        var requestedOldest: String? = null
        var requestedLatest: String? = null
        var repliesCalls = 0
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> {
                    val query = exchange.query()
                    requestedOldest = query["oldest"]
                    requestedLatest = query["latest"]
                    exchange.respond(200, """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","thread_ts":"1735689600.000000","reply_count":1,"user":"U111111","text":"root","reactions":[{"name":"smile","count":1,"users":["U111111"],"me":true}]}
                    ],"response_metadata":{"next_cursor":""},"has_more":false}""")
                }
                "conversations.replies" -> {
                    repliesCalls++
                    exchange.respond(200, """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","user":"U111111","text":"root"},
                        {"ts":"1735689601.000000","thread_ts":"1735689600.000000","user":"U222222","text":"reply","files":[{"id":"F123456","name":"brief.pdf","mimetype":"application/pdf","size":12,"permalink":"https://files.slack.com/brief.pdf"}]}
                    ],"response_metadata":{"next_cursor":""},"has_more":false}""")
                }
                "chat.getPermalink" -> exchange.respond(200, """{"ok":true,"permalink":"https://team.slack.com/archives/C123456/p1735689600000000"}""")
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val api = server.applicationApi(withHistory = true)
            assertTrue(api.supports(ConnectorCapability.READ_CONVERSATION_HISTORY))
            assertTrue(api.supports(ConnectorCapability.READ_THREADS))
            val page = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.MessagePage>>(
                api.getConversationHistory(
                    dev.mariusz.sphinx.domain.ConversationHistoryQuery(
                        conversation = dev.mariusz.sphinx.domain.ScopedConversationReference(
                            workspace = server.workspace,
                            id = dev.mariusz.sphinx.domain.ConversationId("C123456"),
                            kind = dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL,
                            displayName = "general",
                        ),
                        oldest = Instant.parse("2025-01-01T00:00:00Z"),
                        latest = Instant.parse("2025-01-02T00:00:00Z"),
                    ),
                ),
            ).value

            assertEquals("1735689600.000000", requestedOldest)
            assertEquals("1735776000.000000", requestedLatest)
            assertEquals(1, repliesCalls)
            assertEquals("LIVE_SLACK_WEB_API", page.freshness?.sourceState)
            assertEquals("COMPLETE", page.metadata["completeness"])
            assertEquals(1, page.messages.single().reactions.size)
            val context = page.messages.single().threadContext
            assertEquals(dev.mariusz.sphinx.domain.ThreadContextCompleteness.COMPLETE, context?.completeness)
            assertEquals("brief.pdf", context?.replies?.single()?.attachments?.single()?.fileName)
        }
    }

    @Test
    fun apiMessageSearchUsesSelectedWorkspaceClientAndPreservesExactMessageIdentity() = runBlocking {
        var requested = emptyMap<String, String>()
        FakeSlackServer { exchange ->
            requested = exchange.query()
            exchange.respond(200, """{"ok":true,"messages":{"pagination":{"total_count":11,"page":2,"per_page":10,"page_count":2},"matches":[
                {"channel":{"id":"D123456","name":"dm-with-alex"},"ts":"1735689600.123456","user":"U111111","username":"alex","text":"exact hit","permalink":"https://team.slack.com/archives/D123456/p1735689600123456","thread_ts":"1735689500.000001"}
            ]}}""")
        }.use { server ->
            val api = server.applicationApi(withSearch = true)
            assertTrue(api.supports(ConnectorCapability.SEARCH_MESSAGES))
            val page = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.MessageSearchPage>>(
                api.searchMessages(
                    dev.mariusz.sphinx.domain.MessageSearchQuery(
                        text = "incident response",
                        conversationId = dev.mariusz.sphinx.domain.ConversationId("D123456"),
                        fromUserId = UserId("U111111"),
                        after = java.time.LocalDate.parse("2025-01-01"),
                        before = java.time.LocalDate.parse("2025-02-01"),
                        threadOnly = true,
                        page = 2,
                        pageSize = 10,
                    ),
                ),
            ).value
            assertEquals("incident response in:D123456 from:<@U111111> after:2025-01-01 before:2025-02-01 is:thread", requested["query"])
            assertEquals("2", requested["page"])
            assertEquals("10", requested["count"])
            assertEquals(2, page.page)
            assertEquals(2, page.totalPages)
            assertTrue(page.hasMore.not())
            val match = page.matches.single()
            assertEquals("D123456", match.conversation.id.value)
            assertEquals(dev.mariusz.sphinx.domain.ConversationKind.DIRECT_MESSAGE, match.conversation.kind)
            assertEquals("1735689600.123456", match.message.id.value)
            assertEquals("1735689500.000001", match.threadRootMessageId?.value)
            assertEquals("U111111", match.author?.id?.value)
            assertEquals("https://team.slack.com/archives/D123456/p1735689600123456", match.permalink)
            assertEquals(Instant.parse("2025-01-01T00:00:00.123456Z"), match.sentAt)
        }
    }

    @Test
    fun searchMissingScopeIsNotReportedAsAnEmptyPage() = runBlocking {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":false,"error":"missing_scope","needed":"search:read","provided":"users:read"}""")
        }.use { server ->
            val failure = assertIs<ConnectorResult.Failure>(
                server.applicationApi(withSearch = true).searchMessages(
                    dev.mariusz.sphinx.domain.MessageSearchQuery(text = "hello"),
                ),
            )
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_MISSING_SCOPE", error.code)
            assertTrue(error.detail.contains("search:read"))
        }
    }

    @Test
    fun apiUnreadInventoryMapsReadUnreadAndUnknownToSharedCapability() = runBlocking {
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "users.conversations" -> exchange.respond(200, """{"ok":true,"channels":[
                    {"id":"C123456","name":"engineering","is_channel":true},
                    {"id":"D123456","is_im":true,"user":"U111111"},
                    {"id":"C654321","name":"no-marker","is_channel":true}
                ],"response_metadata":{"next_cursor":""}}""")
                "conversations.info" -> {
                    val id = exchange.query()["channel"]
                    when (id) {
                        "C123456" -> exchange.respond(200, """{"ok":true,"channel":{"id":"C123456","last_read":"1700000000.000000"}}""")
                        "D123456" -> exchange.respond(200, """{"ok":true,"channel":{"id":"D123456","last_read":"1700000000.000000","unread_count":2}}""")
                        else -> exchange.respond(200, """{"ok":true,"channel":{"id":"C654321"}}""")
                    }
                }
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[],"has_more":false,"response_metadata":{"next_cursor":""}}""")
                else -> error("Unexpected API method: ${exchange.requestURI}")
            }
        }.use { server ->
            val api = server.applicationApi(withUnread = true)
            assertTrue(api.supports(ConnectorCapability.READ_UNREAD_STATE))
            val result = assertIs<ConnectorResult.Success<List<SlackConversationReadStateSnapshot>>>(
                api.readConversationReadStatesNow(),
            ).value
            val states = result.associate { it.conversationId to it.readState }
            assertEquals(SlackConversationReadState.READ, states["C123456"])
            assertEquals(SlackConversationReadState.UNREAD, states["D123456"])
            assertEquals(SlackConversationReadState.UNKNOWN, states["C654321"])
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

        fun client(): SlackWebApiClient = SlackWebApiClient(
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

        fun applicationApi(maxPages: Int = 100, withHistory: Boolean = false, withSearch: Boolean = false, outboundMessaging: MessagingApplicationApi? = null, withUnread: Boolean = false): SlackApiDirectoryApplicationApi {
            val client = client()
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
                history = if (withHistory) SlackApiHistoryClient(workspace, client) else null,
                search = if (withSearch) SlackApiSearchClient(client) else null,
                outboundMessaging = outboundMessaging,
                unread = if (withUnread) SlackApiUnreadClient(workspace.id.value, client) else null,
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
