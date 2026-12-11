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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val firstClient = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                assertEquals(listOf("health"), firstClient.listTools().tools.map { it.name })
                assertEquals(1, host.diagnostics().activeSessions)

                withTimeout(5_000) {
                    while (host.diagnostics().activeSessions != 0) delay(25)
                }
                assertEquals(0, host.diagnostics().activeSessions)
            } finally {
                runCatching { firstClient.close() }
            }

            val secondClient = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                assertEquals(listOf("health"), secondClient.listTools().tools.map { it.name })
                assertEquals(1, host.diagnostics().activeSessions)
            } finally {
                (secondClient.transport as StreamableHttpClientTransport).terminateSession()
                secondClient.close()
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `concurrent session initialization never exceeds max session capacity`() = runBlocking {
        val secret = "sphinx-session-race-" + "r".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxSessions = 1),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val httpClient = HttpClient(CIO)
        val startTogether = kotlinx.coroutines.CompletableDeferred<Unit>()

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            suspend fun connect() = runCatching {
                startTogether.await()
                httpClient.mcpStreamableHttp(
                    url = endpoint,
                    requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
                ).also { it.listTools() }
            }

            val outcomes = coroutineScope {
                val first = async(Dispatchers.IO) { connect() }
                val second = async(Dispatchers.IO) { connect() }
                startTogether.complete(Unit)
                listOf(first.await(), second.await())
            }
            assertEquals(1, outcomes.count { it.isSuccess }, "Only one concurrent initialization may reserve the sole slot")
            assertEquals(1, host.diagnostics().activeSessions)
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `idle cleanup does not close a session while a tool request is active`() = runBlocking {
        val secret = "sphinx-active-request-" + "a".repeat(40)
        val requestStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finishRequest = kotlinx.coroutines.CompletableDeferred<Unit>()
        val host = LocalMcpHost(
            config = McpHostConfig(
                port = 0,
                maxSessions = 1,
                sessionIdleTimeoutMillis = 1_000,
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

                // Keep the tool handler active beyond the idle timeout and at least one
                // cleanup sweep. activeRequests must prevent session disposal.
                delay(2_200)
                assertEquals(1, host.diagnostics().activeSessions)

                finishRequest.complete(Unit)
                assertIs<TextContent>(request.await().content.single())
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

    private fun newTestServer(onBlock: (suspend () -> Unit)? = null): Server {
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
        if (onBlock != null) {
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
        }
        return server
    }
}
