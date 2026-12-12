package dev.mariusz.sphinx.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LocalMcpHostStopTest {
    @Test
    fun `host stop closes active sessions and releases all capacity`() = runBlocking {
        val secret = "sphinx-stop-active-session-" + "s".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxSessions = 2),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val httpClient = HttpClient(CIO)

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val first = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            val second = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            assertEquals(listOf("health"), first.listTools().tools.map { it.name })
            assertEquals(listOf("health"), second.listTools().tools.map { it.name })
            assertEquals(2, host.diagnostics().activeSessions)

            host.stop()

            assertEquals(McpHostState.STOPPED, host.diagnostics().state)
            assertEquals(0, host.diagnostics().activeSessions)
            assertEquals(null, host.diagnostics().port)
            runCatching { first.close() }
            runCatching { second.close() }
            Unit
        } finally {
            httpClient.close()
            host.close()
        }
        Unit
    }

    private fun newTestServer(): Server {
        val server = Server(
            Implementation(name = "sphinx-host-stop-test", version = "1.0.0"),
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
