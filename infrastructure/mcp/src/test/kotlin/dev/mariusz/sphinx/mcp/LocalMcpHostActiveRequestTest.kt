package dev.mariusz.sphinx.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class LocalMcpHostActiveRequestTest {
    @Test
    fun `idle cleanup does not close a session while a tool request is active`() = runBlocking {
        val secret = "sphinx-active-request-" + "a".repeat(40)
        val requestStarted = CompletableDeferred<Unit>()
        val finishRequest = CompletableDeferred<Unit>()
        val host = LocalMcpHost(
            config = McpHostConfig(
                port = 0,
                maxSessions = 1,
                sessionIdleTimeoutMillis = 2_000,
            ),
            tokenProvider = { secret },
            serverFactory = {
                newTestServer {
                    requestStarted.complete(Unit)
                    finishRequest.await()
                }
            },
        )
        val httpClient = HttpClient(CIO)

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val client = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                assertEquals(listOf("block", "health"), client.listTools().tools.map { it.name }.sorted())
                val request = async { client.callTool(name = "block", arguments = emptyMap()) }
                withTimeout(2_000) { requestStarted.await() }

                // Keep the tool handler active beyond the idle timeout and multiple
                // cleanup sweeps. activeRequests must prevent session disposal.
                delay(3_200)
                assertEquals(1, host.diagnostics().activeSessions)

                finishRequest.complete(Unit)
                assertIs<TextContent>(request.await().content.single())

                // The idle lease starts when the last active request completes, not when
                // it started. Wait for the next cleanup sweep to prove the lease was reset.
                delay(1_100)
                assertEquals(
                    1,
                    host.diagnostics().activeSessions,
                    "A completed long-running request must reset the session idle lease",
                )
                Unit
            } finally {
                finishRequest.complete(Unit)
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    private fun newTestServer(onBlock: suspend () -> Unit): Server {
        val server = Server(
            Implementation(name = "sphinx-active-request-test", version = "1.0.0"),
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
        server.addTool(
            name = "block",
            description = "Waits for the test to release this active request",
            inputSchema = ToolSchema(
                properties = buildJsonObject { },
                required = emptyList(),
            ),
        ) {
            onBlock()
            CallToolResult(content = listOf(TextContent("completed")))
        }
        return server
    }
}
