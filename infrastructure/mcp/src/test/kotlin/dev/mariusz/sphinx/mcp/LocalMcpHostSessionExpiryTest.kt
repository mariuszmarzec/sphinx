package dev.mariusz.sphinx.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class LocalMcpHostSessionExpiryTest {
    @Test
    fun `idle session expires and frees the only slot for a new client`() = runBlocking {
        val secret = "sphinx-session-idle-" + "i".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(
                port = 0,
                maxSessions = 1,
                sessionIdleTimeoutMillis = 1_000,
            ),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val httpClient = HttpClient(CIO)
        var firstClient: io.modelcontextprotocol.kotlin.sdk.client.Client? = null
        var secondClient: io.modelcontextprotocol.kotlin.sdk.client.Client? = null

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            firstClient = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            assertEquals(listOf("health"), firstClient.listTools().tools.map { it.name })
            assertEquals(1, host.diagnostics().activeSessions)

            withTimeout(5_000) {
                while (host.diagnostics().activeSessions != 0) delay(25)
            }
            assertEquals(0, host.diagnostics().activeSessions)

            secondClient = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            assertEquals(listOf("health"), secondClient.listTools().tools.map { it.name })
            assertEquals(1, host.diagnostics().activeSessions)
        } finally {
            firstClient?.let { client ->
                runCatching { (client.transport as StreamableHttpClientTransport).terminateSession() }
                runCatching { client.close() }
            }
            secondClient?.let { client ->
                runCatching { (client.transport as StreamableHttpClientTransport).terminateSession() }
                runCatching { client.close() }
            }
            httpClient.close()
            host.close()
        }
    }

    private fun newTestServer(): Server {
        val server = Server(
            Implementation(name = "sphinx-session-expiry-test", version = "1.0.0"),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(),
                ),
            ),
        )
        server.addTool(
            name = "health",
            description = "Returns a static health response",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
        ) {
            CallToolResult(content = listOf(TextContent("healthy")))
        }
        return server
    }
}
