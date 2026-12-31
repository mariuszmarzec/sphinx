package dev.mariusz.sphinx.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundDenialNotificationStore
import dev.mariusz.sphinx.slackapi.directory.SlackApiDirectoryClient
import dev.mariusz.sphinx.slackapi.http.SlackAccessTokenProvider
import dev.mariusz.sphinx.slackapi.http.SlackApiEndpoints
import dev.mariusz.sphinx.slackapi.http.SlackApiRetryPolicy
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import dev.mariusz.sphinx.slackapi.mutations.SlackApiMutationClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SlackApiOutboundMessagingConnectorTest {
    @Test
    fun `deny all policy records denial and makes no Slack request`() = runBlocking {
        val hits = AtomicInteger()
        FakeSlackApi { exchange ->
            hits.incrementAndGet()
            exchange.respond("""{"ok":true}""")
        }.use { server ->
            val audit = mutableListOf<OutboundAuditRecord>()
            val denials = mutableListOf<OutboundAuditRecord>()
            val connector = server.connector(
                policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing()),
                audit = audit,
                denials = denials,
            )
            val result = connector.sendMessage(
                SendMessageCommand(
                    destination = server.channelDestination(),
                    body = "never sent",
                    requestId = "deny-no-network",
                ),
            )

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertIs<ConnectorError.OutboundDenied>(failure.error)
            assertEquals(0, hits.get())
            assertEquals(1, audit.size)
            assertEquals("DENIED", audit.single().outcome.name)
            assertEquals(1, denials.size)
        }
    }

    @Test
    fun `allowlisted channel send binds exact target and stable client message id`() = runBlocking {
        val calls = mutableListOf<String>()
        val sendBody = mutableMapOf<String, String>()
        FakeSlackApi { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            calls += method
            when (method) {
                "conversations.list" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"engineering","is_channel":true,"is_private":false,"is_archived":false,"is_member":true}],"response_metadata":{"next_cursor":""}}""",
                )
                "chat.postMessage" -> {
                    sendBody.putAll(exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8).jsonFields())
                    exchange.respond(
                        """{"ok":true,"channel":"C123456","message":{"ts":"1700000001.000002","user":"U999999","text":"hello API"}}""",
                    )
                }
                else -> exchange.respond("""{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val audit = mutableListOf<OutboundAuditRecord>()
            val connector = server.connector(
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(rules = listOf("slack://T123456/channel/C123456")),
                ),
                audit = audit,
                denials = mutableListOf(),
            )
            val requestId = "stable-send-request-1"
            val result = connector.sendMessage(
                SendMessageCommand(
                    destination = server.channelDestination(),
                    body = "hello API",
                    requestId = requestId,
                ),
            )

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result).value
            assertEquals(listOf("conversations.list", "chat.postMessage"), calls)
            assertEquals("C123456", sent.message.reference.conversation.id.value)
            assertEquals(ConversationKind.PUBLIC_CHANNEL, sent.message.reference.conversation.kind)
            assertEquals("1700000001.000002", sent.message.reference.id.value)
            assertEquals("hello API", sent.message.body)
            assertEquals(
                UUID.nameUUIDFromBytes("T123456:$requestId".toByteArray(StandardCharsets.UTF_8)).toString(),
                sendBody["client_msg_id"],
            )
            assertEquals(listOf("ALLOWED", "SENT"), audit.map { it.outcome.name })
        }
    }

    @Test
    fun `thread reply sends to exact root conversation and timestamp`() = runBlocking {
        var requestBody = emptyMap<String, String>()
        FakeSlackApi { exchange ->
            when (exchange.requestURI.path.substringAfterLast("/")) {
                "conversations.list" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"engineering","is_channel":true,"is_private":false,"is_archived":false,"is_member":true}],"response_metadata":{"next_cursor":""}}""",
                )
                "chat.postMessage" -> {
                    requestBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8).jsonFields()
                    exchange.respond(
                        """{"ok":true,"channel":"C123456","message":{"ts":"1700000002.000003","thread_ts":"1700000000.000001","user":"U999999","text":"thread reply"}}""",
                    )
                }
                else -> exchange.respond("""{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val connector = server.connector(
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(rules = listOf("slack://T123456/channel/C123456")),
                ),
                audit = mutableListOf(),
                denials = mutableListOf(),
            )
            val root = MessageReference(
                conversation = server.channelConversation(),
                id = MessageId("1700000000.000001"),
            )
            val result = connector.sendMessage(
                SendMessageCommand(
                    destination = server.channelDestination(),
                    body = "thread reply",
                    thread = ThreadReference(root),
                    requestId = "thread-send-1",
                ),
            )

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result).value
            assertEquals("C123456", requestBody["channel"])
            assertEquals("1700000000.000001", requestBody["thread_ts"])
            assertEquals("1700000000.000001", sent.message.reference.threadRootMessageId?.value)
            assertEquals("1700000000.000001", sent.message.thread?.rootMessage?.id?.value)
        }
    }

    @Test
    fun `reaction uses shared allowlist audit and exact conversation message target`() = runBlocking {
        val calls = mutableListOf<String>()
        var reactionBody = emptyMap<String, String>()
        FakeSlackApi { exchange ->
            val method = exchange.requestURI.path.substringAfterLast("/")
            calls += method
            when (method) {
                "conversations.list" -> exchange.respond(
                    """{"ok":true,"channels":[{"id":"C123456","name":"engineering","is_channel":true,"is_private":false,"is_archived":false,"is_member":true}],"response_metadata":{"next_cursor":""}}""",
                )
                "reactions.add" -> {
                    reactionBody = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8).jsonFields()
                    exchange.respond("""{"ok":true}""")
                }
                else -> exchange.respond("""{"ok":false,"error":"unknown_method"}""")
            }
        }.use { server ->
            val audit = mutableListOf<OutboundAuditRecord>()
            val connector = server.connector(
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(rules = listOf("slack://T123456/channel/C123456")),
                ),
                audit = audit,
                denials = mutableListOf(),
                reactionsEnabled = true,
            )
            val result = connector.modifyReaction(
                EmojiReactionCommand(
                    message = MessageReference(server.channelConversation(), MessageId("1700000001.000002")),
                    emoji = "smile",
                    action = EmojiReactionAction.ADD,
                    requestId = "reaction-add-1",
                ),
            )

            val success = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.EmojiReactionResult>>(result)
            assertEquals(listOf("conversations.list", "reactions.add"), calls)
            assertEquals("C123456", reactionBody["channel"])
            assertEquals("1700000001.000002", reactionBody["timestamp"])
            assertEquals("smile", reactionBody["name"])
            assertEquals("added", success.value.postActionState)
            assertEquals(listOf("ALLOWED", "ALLOWED"), audit.map { it.outcome.name })
        }
    }

    @Test
    fun `write capability is absent until its explicit switch is enabled`() {
        val server = FakeSlackApi { exchange -> exchange.respond("""{"ok":true}""") }
        server.use {
            val connector = server.connector(
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(rules = listOf("slack://T123456/channel/C123456")),
                ),
                audit = mutableListOf(),
                denials = mutableListOf(),
                sendEnabled = false,
                reactionsEnabled = false,
            )
            assertTrue(!connector.descriptor.capabilities.supports(dev.mariusz.sphinx.domain.ConnectorCapability.SEND_MESSAGES))
            assertTrue(!connector.descriptor.capabilities.supports(dev.mariusz.sphinx.domain.ConnectorCapability.MODIFY_EMOJI_REACTIONS))
        }
    }

    private fun FakeSlackApi.connector(
        policy: OutboundAuthorizationPolicy,
        audit: MutableList<OutboundAuditRecord>,
        denials: MutableList<OutboundAuditRecord>,
        sendEnabled: Boolean = true,
        reactionsEnabled: Boolean = false,
    ) = SlackApiOutboundMessagingConnector(
        workspace = workspace,
        currentUser = UserReference(workspace, UserId("U999999")),
        directory = SlackApiDirectoryClient(workspace.id.value, client()),
        mutations = SlackApiMutationClient(workspace.id.value, client()),
        outboundPolicy = policy,
        auditRecorder = OutboundAuditRecorder { audit += it },
        denialNotifier = OutboundDenialNotifier { denials += it },
        sendEnabled = sendEnabled,
        reactionsEnabled = reactionsEnabled,
    )

    private class FakeSlackApi(
        private val handler: (HttpExchange) -> Unit,
    ) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@FakeSlackApi.executor
            createContext("/api/") { exchange -> handler(exchange) }
            start()
        }

        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T123456"),
            displayName = "Slack API test workspace",
        )

        fun client() = SlackWebApiClient(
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

        fun channelDestination() = MessagingDestination.Channel(
            workspace = workspace,
            conversationId = ConversationId("C123456"),
            displayName = "engineering",
            channelName = "engineering",
        )

        fun channelConversation() = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C123456"),
            kind = ConversationKind.PUBLIC_CHANNEL,
            displayName = "engineering",
        )

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun String.jsonFields(): Map<String, String> =
        Json.parseToJsonElement(this).jsonObject.mapNotNull { (key, value) ->
            runCatching { key to value.jsonPrimitive.contentOrNull.orEmpty() }.getOrNull()
        }.toMap()

    private fun HttpExchange.respond(body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
