package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.connectors.slack.SlackAttachmentSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackMessageSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.connectors.slack.SlackSnapshotReader
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.mcp.LocalMcpHost
import dev.mariusz.sphinx.mcp.McpHostConfig
import dev.mariusz.sphinx.mcp.ProviderNeutralMcpServerFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SlackMcpProviderModuleTest {
    @Test
    fun `exposes only read-only tools and completes read resolver and history calls over MCP`() = runBlocking {
        val connector = SlackMessagingConnector(
            source = FakeReader(
                listOf(
                    message(
                        id = "200.1",
                        sender = "U-ALEX-1",
                        senderName = "Alex",
                        kind = ConversationKind.DIRECT_MESSAGE,
                        conversation = "D-ALEX-1",
                    ),
                    message(
                        id = "200.2",
                        sender = "U-ALEX-2",
                        senderName = "Alex",
                        kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                        conversation = "G-ALEX-2",
                    ),
                    message(
                        id = "200.3",
                        mentions = setOf("U-OPERATOR"),
                    ),
                ),
            ),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val module = SlackMcpProviderModule { connector }
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val bearer = "sphinx-mcp-contract-" + "x".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            tokenProvider = { bearer },
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals("READY", diagnostics.providers.single().state.name)
            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
                requestBuilder = { header("Authorization", "Bearer $bearer") },
            )
            try {
                val tools = client.listTools().tools
                assertEquals(
                    setOf(
                        "sphinx_providers_health",
                        "sphinx_recent_messages",
                        "sphinx_conversation_history",
                        "sphinx_resolve_destination",
                    ),
                    tools.map { it.name }.toSet(),
                )
                tools.filter { it.name.startsWith("sphinx_") && it.name != "sphinx_providers_health" }
                    .forEach { assertEquals(true, it.annotations?.readOnlyHint) }

                val recent = client.callTool(
                    name = "sphinx_recent_messages",
                    arguments = mapOf("workspaceId" to "T-TEST", "limit" to 10),
                )
                assertFalse(recent.isError == true)
                val recentJson = Json.parseToJsonElement(assertIs<TextContent>(recent.content.single()).text).jsonObject
                assertEquals(3, recentJson.getValue("messages").jsonArray.size)
                assertNotNull(recentJson.getValue("freshness"))

                val history = client.callTool(
                    name = "sphinx_conversation_history",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "conversationId" to "C-TEST",
                        "conversationKind" to "PUBLIC_CHANNEL",
                        "limit" to 10,
                    ),
                )
                assertFalse(history.isError == true)
                val historyJson = Json.parseToJsonElement(assertIs<TextContent>(history.content.single()).text).jsonObject
                assertEquals(1, historyJson.getValue("messages").jsonArray.size)
                val historyMessage = historyJson.getValue("messages").jsonArray.single().jsonObject
                assertEquals(
                    0,
                    historyMessage.getValue("threadContext").jsonObject.getValue("replies").jsonArray.size,
                )
                assertEquals(JsonNull, historyMessage.getValue("mutationStateAvailable"))

                val resolution = client.callTool(
                    name = "sphinx_resolve_destination",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "query" to "Alex",
                    ),
                )
                assertFalse(resolution.isError == true)
                val resolutionJson = Json.parseToJsonElement(assertIs<TextContent>(resolution.content.single()).text).jsonObject
                assertEquals(2, resolutionJson.getValue("candidates").jsonArray.size)

                val unread = client.callTool(
                    name = "sphinx_recent_messages",
                    arguments = mapOf("workspaceId" to "T-TEST", "unreadOnly" to true),
                )
                assertTrue(unread.isError == true)
                val unreadJson = Json.parseToJsonElement(assertIs<TextContent>(unread.content.single()).text).jsonObject
                assertEquals("UNSUPPORTED_CAPABILITY", unreadJson.getValue("error").jsonPrimitive.content)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `provider remains degraded when Slack connector is not configured`() = runBlocking {
        val module = SlackMcpProviderModule { null }
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        registry.start()
        assertEquals("FAILED", registry.diagnostics().single().state.name)
        assertEquals(setOf("sphinx_providers_health"), registry.create().tools.keys)
        registry.stop()
    }

    private class FakeReader(
        private val snapshots: List<SlackMessageSnapshot>,
    ) : SlackSnapshotReader {
        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = snapshots
    }

    private fun message(
        id: String,
        sender: String = "U-SENDER",
        senderName: String = "Sender",
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        mentions: Set<String> = emptySet(),
        conversation: String = "C-TEST",
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = conversation,
        conversationName = "general",
        conversationKind = kind,
        messageTs = id,
        senderId = sender,
        senderDisplayName = senderName,
        senderUsername = null,
        text = "Message $id",
        sentAt = Instant.parse("2026-11-19T10:00:00Z"),
        collectedAt = Instant.parse("2026-11-19T10:01:00Z"),
        permalink = "https://app.slack.com/client/T-TEST/$conversation/p$id",
        threadRootTs = null,
        threadContextText = null,
        threadMessages = emptyList(),
        mentionedUserIds = mentions,
        hasHereMention = false,
        attachments = listOf(SlackAttachmentSnapshot("brief.pdf", "https://files.slack.com/brief.pdf")),
    )
}
