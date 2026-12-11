package dev.mariusz.sphinx.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalMcpHostFailurePathTest {
    @Test
    fun `malformed initialization request releases its reserved session slot`() = runBlocking {
        val secret = "sphinx-malformed-init-" + "m".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxSessions = 1),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val httpClient = HttpClient(CIO)

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val malformed = httpClient.post(endpoint) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                contentType(ContentType.Application.Json)
                setBody("{")
            }
            assertTrue(malformed.status.value in 400..599, "Malformed JSON-RPC initialization must fail closed")
            assertFalse(malformed.bodyAsText().contains(secret))
            withTimeout(3_000) {
                while (host.diagnostics().activeSessions != 0) delay(25)
            }
            assertEquals(0, host.diagnostics().activeSessions)

            // The bad first POST must not leave the sole session slot wedged.
            val client = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                assertEquals(listOf("health"), client.listTools().tools.map { it.name })
                assertEquals(1, host.diagnostics().activeSessions)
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
    fun `server factory failure releases reserved capacity and exposes no secret`() = runBlocking {
        val secret = "sphinx-factory-failure-" + "f".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxSessions = 1),
            tokenProvider = { secret },
            serverFactory = {
                throw IllegalStateException("provider-token=$secret")
            },
        )
        val httpClient = HttpClient(CIO)

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val response = httpClient.post(endpoint) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertFalse(response.bodyAsText().contains(secret))
            assertEquals(0, host.diagnostics().activeSessions)
            assertEquals("IllegalStateException", host.diagnostics().lastFailureCode)
        } finally {
            httpClient.close()
            host.close()
        }
    }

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
        } finally {
            httpClient.close()
            host.close()
        }
    }

    private fun newTestServer(): Server {
        val server = Server(
            Implementation(name = "sphinx-failure-path-test", version = "1.0.0"),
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
