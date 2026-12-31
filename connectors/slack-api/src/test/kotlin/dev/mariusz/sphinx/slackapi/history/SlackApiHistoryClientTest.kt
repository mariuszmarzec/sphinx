package dev.mariusz.sphinx.slackapi.history

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MentionKind
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadContextCompleteness
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SlackApiHistoryClientTest {
    @Test
    fun historyNormalizesMessageMetadataAndCollectsAllThreadReplyPages() {
        val historyQuery = mutableMapOf<String, String>()
        val replyQueries = mutableListOf<Map<String, String>>()
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> {
                    historyQuery.putAll(exchange.query())
                    exchange.respond(200, """{"ok":true,"messages":[{
                        "ts":"1735689600.000000","user":"U111111","username":"Alex",
                        "text":"hello <@U222222> <!here>","thread_ts":"1735689600.000000","reply_count":2,
                        "edited":{"ts":"1735689601.000000"},
                        "permalink":"https://team.slack.com/archives/C123456/p1735689600000000",
                        "files":[{"id":"F123456","name":"spec.pdf","mimetype":"application/pdf","size":12,
                            "permalink":"https://files.slack.com/spec.pdf"}],
                        "reactions":[{"name":"smile","count":1,"users":["U222222"],"me":true}]
                    }],"response_metadata":{"next_cursor":"history-next"},"has_more":true}""")
                }
                "conversations.replies" -> {
                    val query = exchange.query()
                    replyQueries += query
                    if (query["cursor"] == null) {
                        exchange.respond(200, """{"ok":true,"messages":[
                            {"ts":"1735689600.000000","user":"U111111","text":"root"},
                            {"ts":"1735689602.000000","thread_ts":"1735689600.000000","user":"U222222","text":"reply one","edited":{"ts":"1735689602.500000"},"files":[{"id":"F222222","name":"reply.png","mimetype":"image/png","size":20}],"reactions":[{"name":"heart","count":1,"users":["U333333"],"me":true}]}
                        ],"response_metadata":{"next_cursor":"reply-next"},"has_more":true}""")
                    } else {
                        exchange.respond(200, """{"ok":true,"messages":[
                            {"ts":"1735689603.000000","thread_ts":"1735689600.000000","user":"U333333","text":"reply two"}
                        ],"response_metadata":{"next_cursor":""},"has_more":false}""")
                    }
                }
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val query = ConversationHistoryQuery(
                conversation = server.conversation(ConversationKind.PUBLIC_CHANNEL),
                page = MessagePageRequest(limit = 25),
                direction = PageDirection.OLDER,
                oldest = Instant.parse("2025-01-01T00:00:00Z"),
                latest = Instant.parse("2025-01-02T00:00:00Z"),
            )
            val page = server.history().readConversationHistory(query)
            val message = page.messages.single()

            assertEquals("C123456", historyQuery["channel"])
            assertEquals("25", historyQuery["limit"])
            assertEquals("1735689600.000000", historyQuery["oldest"])
            assertEquals("1735776000.000000", historyQuery["latest"])
            assertEquals("true", historyQuery["inclusive"])
            assertEquals("history-next", page.nextCursor)
            assertEquals("PARTIAL", page.metadata["completeness"])

            assertEquals("1735689600.000000", message.reference.id.value)
            assertEquals("U111111", message.author.id.value)
            assertEquals("Alex", message.author.displayName)
            assertEquals("hello <@U222222> <!here>", message.body)
            assertEquals("https://team.slack.com/archives/C123456/p1735689600000000", message.permalink)
            assertEquals(Instant.parse("2025-01-01T00:00:01Z"), message.mutation.editedAt)
            assertEquals("spec.pdf", message.attachments.single().fileName)
            assertEquals("application/pdf", message.attachments.single().mediaType)
            assertEquals(12L, message.attachments.single().sizeBytes)
            assertEquals("smile", message.reactions.single().name)
            assertEquals(1, message.reactions.single().count)
            assertEquals(true, message.reactions.single().reactedByCurrentUser)
            assertEquals("U222222", message.mentions.first().user?.id?.value)
            assertTrue(message.mentions.any { it.kind == MentionKind.HERE })

            val thread = assertNotNull(message.threadContext)
            assertEquals(ThreadContextCompleteness.COMPLETE, thread.completeness)
            assertEquals(2, thread.replies.size)
            assertEquals(listOf("reply one", "reply two"), thread.replies.map { it.body })
            assertEquals("reply.png", thread.replies.first().attachments.single().fileName)
            assertEquals(20L, thread.replies.first().attachments.single().sizeBytes)
            assertEquals(Instant.parse("2025-01-01T00:00:02.500Z"), thread.replies.first().mutation.editedAt)
            assertEquals("heart", thread.replies.first().reactions.single().name)
            assertEquals(true, thread.replies.first().reactions.single().reactedByCurrentUser)
            assertEquals(2, replyQueries.size)
            assertEquals("1735689600.000000", replyQueries.first()["ts"])
            assertEquals("reply-next", replyQueries.last()["cursor"])
        }
    }

    @Test
    fun threadResolutionFromAnyReplyUsesTheCanonicalRootTimestamp() {
        val requestedThreadTimestamp = mutableListOf<String?>()
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[{
                    "ts":"1735689602.000000","thread_ts":"1735689600.000000",
                    "user":"U222222","text":"a reply"
                }],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> {
                    requestedThreadTimestamp += exchange.query()["ts"]
                    exchange.respond(200, """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","user":"U111111","text":"root"},
                        {"ts":"1735689602.000000","thread_ts":"1735689600.000000","user":"U222222","text":"a reply"}
                    ],"response_metadata":{"next_cursor":""}}""")
                }
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val message = server.history().readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.DIRECT_MESSAGE)),
            ).messages.single()

            assertEquals("1735689600.000000", message.reference.threadRootMessageId?.value)
            assertEquals("1735689600.000000", message.thread?.rootMessage?.id?.value)
            assertEquals(listOf("1735689600.000000"), requestedThreadTimestamp.filterNotNull())
            assertEquals(ThreadContextCompleteness.COMPLETE, message.threadContext?.completeness)
        }
    }

    @Test
    fun directThreadLookupAcceptsAnyReplyTimestampAndExcludesTheActualRoot() {
        var requestedTimestamp: String? = null
        FakeSlackServer { exchange ->
            requestedTimestamp = exchange.query()["ts"]
            exchange.respond(200, """{"ok":true,"messages":[
                {"ts":"1735689600.000000","user":"U111111","text":"root"},
                {"ts":"1735689602.000000","thread_ts":"1735689600.000000","user":"U222222","text":"reply"}
            ],"response_metadata":{"next_cursor":""},"has_more":false}""")
        }.use { server ->
            val context = server.history().readThreadContext(
                conversationId = "C123456",
                messageTimestamp = "1735689602.000000",
            )
            assertEquals("1735689602.000000", requestedTimestamp)
            assertEquals(ThreadContextCompleteness.COMPLETE, context.completeness)
            assertEquals(1, context.replies.size)
            assertEquals("reply", context.replies.single().body)
            assertEquals("1735689602.000000", context.replies.single().messageId?.value)
        }
    }

    @Test
    fun historyCursorIsPassedThroughUnchangedAcrossCalls() {
        val requestedCursors = mutableListOf<String?>()
        FakeSlackServer { exchange ->
            if (exchange.requestURI.path.endsWith("/conversations.history")) {
                requestedCursors += exchange.query()["cursor"]
            }
            exchange.respond(
                200,
                """{"ok":true,"messages":[
                    {"ts":"1735689600.000000","user":"U111111","text":"page"}
                ],"response_metadata":{"next_cursor":${
                    if (requestedCursors.size == 1) "\"cursor-next\"" else "\"\""
                }},"has_more":${requestedCursors.size == 1}}""",
            )
        }.use { server ->
            val history = server.history()
            val conversation = server.conversation(ConversationKind.PUBLIC_CHANNEL)
            val first = history.readConversationHistory(ConversationHistoryQuery(conversation))
            val second = history.readConversationHistory(
                ConversationHistoryQuery(
                    conversation = conversation,
                    page = MessagePageRequest(limit = 50, cursor = first.nextCursor),
                ),
            )
            assertEquals(listOf(null, "cursor-next"), requestedCursors)
            assertEquals(null, second.nextCursor)
            assertEquals("COMPLETE", second.metadata["completeness"])
        }
    }

    @Test
    fun explicitlyEmptyThreadIsCompleteAndDoesNotTriggerRepliesRequest() {
        val repliesCalls = AtomicInteger()
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[{
                    "ts":"1735689600.000000","thread_ts":"1735689600.000000",
                    "reply_count":0,"user":"U111111","text":"no replies"
                }],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> {
                    repliesCalls.incrementAndGet()
                    exchange.respond(200, """{"ok":true,"messages":[]}""")
                }
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val message = server.history().readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.GROUP_DIRECT_MESSAGE)),
            ).messages.single()

            assertEquals(ThreadContextCompleteness.COMPLETE, message.threadContext?.completeness)
            assertTrue(message.threadContext?.replies.orEmpty().isEmpty())
            assertEquals(0, repliesCalls.get())
        }
    }

    @Test
    fun rootWithExplicitZeroRepliesIsCompleteEvenWithoutThreadTs() {
        val repliesCalls = AtomicInteger()
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[{
                    "ts":"1735689600.000000","reply_count":0,"user":"U111111","text":"no replies"
                }],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> {
                    repliesCalls.incrementAndGet()
                    exchange.respond(200, """{"ok":true,"messages":[]}""")
                }
                "chat.getPermalink" -> exchange.respond(200, """{"ok":true,"permalink":"https://team.slack.com/archives/C123456/p1735689600000000"}""")
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val message = server.history().readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.PUBLIC_CHANNEL)),
            ).messages.single()

            assertEquals(ThreadContextCompleteness.COMPLETE, message.threadContext?.completeness)
            assertTrue(message.threadContext?.replies.orEmpty().isEmpty())
            assertEquals("https://team.slack.com/archives/C123456/p1735689600000000", message.permalink)
            assertEquals(0, repliesCalls.get())
        }
    }

    @Test
    fun inaccessibleThreadContextIsUnknownRatherThanCompleteEmpty() {
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[{
                    "ts":"1735689600.000000","thread_ts":"1735689600.000000",
                    "reply_count":1,"user":"U111111","text":"root"
                }],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> exchange.respond(200, """{"ok":false,"error":"not_in_channel"}""")
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val message = server.history().readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.PRIVATE_CHANNEL)),
            ).messages.single()

            assertEquals(ThreadContextCompleteness.UNKNOWN, message.threadContext?.completeness)
            assertTrue(message.threadContext?.replies.orEmpty().isEmpty())
        }
    }

    @Test
    fun threadsBeyondPerPageInspectionBoundAreExplicitlyUnknown() {
        val requestedRoots = mutableListOf<String?>()
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[
                    {"ts":"1735689600.000000","thread_ts":"1735689600.000000","reply_count":1,"user":"U111111","text":"root one"},
                    {"ts":"1735689700.000000","thread_ts":"1735689700.000000","reply_count":1,"user":"U222222","text":"root two"}
                ],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> {
                    requestedRoots += exchange.query()["ts"]
                    exchange.respond(200, """{"ok":true,"messages":[
                        {"ts":"1735689600.000000","user":"U111111","text":"root"}
                    ],"response_metadata":{"next_cursor":""}}""")
                }
                "chat.getPermalink" -> exchange.respond(200, """{"ok":true,"permalink":"https://team.slack.com/archives/C123456/p1735689600000000"}""")
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val page = server.history(maxThreadsPerHistoryPage = 1).readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.PUBLIC_CHANNEL)),
            )
            assertEquals(1, requestedRoots.size)
            assertEquals("1735689600.000000", requestedRoots.single())
            val contextsByTimestamp = page.messages.associate { message ->
                message.reference.id.value to message.threadContext?.completeness
            }
            assertEquals(ThreadContextCompleteness.COMPLETE, contextsByTimestamp["1735689600.000000"])
            assertEquals(ThreadContextCompleteness.UNKNOWN, contextsByTimestamp["1735689700.000000"])
        }
    }

    @Test
    fun threadPageBoundReturnsPartialContextWithOpaqueContinuation() {
        FakeSlackServer { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.history" -> exchange.respond(200, """{"ok":true,"messages":[{
                    "ts":"1735689600.000000","thread_ts":"1735689600.000000",
                    "reply_count":3,"user":"U111111","text":"root"
                }],"response_metadata":{"next_cursor":""}}""")
                "conversations.replies" -> exchange.respond(200, """{"ok":true,"messages":[
                    {"ts":"1735689600.000000","user":"U111111","text":"root"},
                    {"ts":"1735689601.000000","thread_ts":"1735689600.000000","user":"U222222","text":"reply"}
                ],"response_metadata":{"next_cursor":"continue-thread"},"has_more":true}""")
                else -> exchange.respond(404, """{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val message = server.history(maxThreadPages = 1).readConversationHistory(
                ConversationHistoryQuery(server.conversation(ConversationKind.PUBLIC_CHANNEL)),
            ).messages.single()

            val context = assertNotNull(message.threadContext)
            assertEquals(ThreadContextCompleteness.PARTIAL, context.completeness)
            assertEquals("continue-thread", context.nextCursor)
            assertEquals(1, context.replies.size)
        }
    }

    @Test
    fun inaccessibleConversationHistoryReturnsTheProviderFailure() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":false,"error":"channel_not_found"}""")
        }.use { server ->
            val error = assertFailsWith<SlackApiException> {
                server.history().readConversationHistory(
                    ConversationHistoryQuery(server.conversation(ConversationKind.PRIVATE_CHANNEL)),
                )
            }
            assertEquals("channel_not_found", error.slackError)
        }
    }

    @Test
    fun historyWorksAcrossChannelDmAndMpimConversationKinds() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"messages":[{
                "ts":"1735689600.000000","user":"U111111","text":"hello"
            }],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            ConversationKind.entries.forEach { kind ->
                val message = server.history().readConversationHistory(
                    ConversationHistoryQuery(server.conversation(kind)),
                ).messages.single()
                assertEquals(kind, message.reference.conversation.kind)
            }
        }
    }

    @Test
    fun historyRejectsWorkspaceMismatchAndUnboundedNewerDirection() {
        FakeSlackServer { exchange ->
            exchange.respond(200, """{"ok":true,"messages":[],"response_metadata":{"next_cursor":""}}""")
        }.use { server ->
            val original = server.conversation(ConversationKind.PUBLIC_CHANNEL)
            val otherWorkspace = original.copy(
                workspace = original.workspace.copy(id = WorkspaceId("T999999")),
            )
            assertFailsWith<IllegalArgumentException> {
                server.history().readConversationHistory(ConversationHistoryQuery(otherWorkspace))
            }
            val error = assertFailsWith<SlackApiException> {
                server.history().readConversationHistory(
                    ConversationHistoryQuery(original, direction = PageDirection.NEWER),
                )
            }
            assertEquals("history_direction_unsupported", error.slackError)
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
            displayName = "History test workspace",
        )

        fun conversation(kind: ConversationKind): ScopedConversationReference {
            val id = when (kind) {
                ConversationKind.PUBLIC_CHANNEL -> "C123456"
                ConversationKind.PRIVATE_CHANNEL -> "G123456"
                ConversationKind.DIRECT_MESSAGE -> "D123456"
                ConversationKind.GROUP_DIRECT_MESSAGE -> "G654321"
            }
            return ScopedConversationReference(
                workspace = workspace,
                id = ConversationId(id),
                kind = kind,
                displayName = "history-test",
            )
        }

        fun history(maxThreadPages: Int = 10, maxThreadsPerHistoryPage: Int = 20): SlackApiHistoryClient {
            val api = SlackWebApiClient(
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
            return SlackApiHistoryClient(
                workspace = workspace,
                api = api,
                maxThreadPages = maxThreadPages,
                maxThreadsPerHistoryPage = maxThreadsPerHistoryPage,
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
