package dev.mariusz.sphinx.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class LocalMcpHostTest {
    @Test
    fun `defaults to the documented local MCP port`() {
        assertEquals(38_700, McpHostConfig().port)
    }

    @Test
    fun `binds loopback and completes initialize tools list and call over Streamable HTTP`() = runBlocking {
        val secret = "sphinx-test-token-" + "x".repeat(40)
        val host = newHost(secret)
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals(McpHostState.RUNNING, diagnostics.state)
            assertEquals("127.0.0.1", diagnostics.bindAddress)
            assertNotNull(diagnostics.port)
            assertTrue(diagnostics.port in 1..65_535)
            assertEquals("/mcp", diagnostics.endpointPath)
            assertTrue(diagnostics.endpointUrl.orEmpty().startsWith("http://127.0.0.1:"))
            assertFalse(diagnostics.toString().contains(secret))

            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                val tools = client.listTools()
                assertEquals(listOf("health"), tools.tools.map { it.name })
                val result = client.callTool(name = "health", arguments = emptyMap())
                val content = assertIs<TextContent>(result.content.single())
                assertEquals("healthy", content.text)
                assertEquals(1, host.diagnostics().activeSessions)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }

            withTimeout(3_000) {
                while (host.diagnostics().activeSessions != 0) delay(25)
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `provider health is available through Streamable HTTP without provider secrets`() = runBlocking {
        val bearer = "sphinx-health-tool-" + "t".repeat(40)
        val providerSecret = "cookie-value-must-not-leak"
        val registry = ProviderNeutralMcpServerFactory(
            providerModules = listOf(
                object : McpProviderModule {
                    override val providerId = "slack"

                    override fun diagnostics(): McpProviderDiagnostics {
                        throw IllegalStateException("cookie=$providerSecret")
                    }

                    override fun registerTools(server: Server) = Unit
                },
            ),
        )
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            tokenProvider = { bearer },
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals(McpProviderState.DEGRADED, diagnostics.providers.single().state)
            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $bearer") },
            )
            try {
                val tools = client.listTools()
                assertEquals(listOf("sphinx_providers_health"), tools.tools.map { it.name })
                val response = client.callTool(name = "sphinx_providers_health", arguments = emptyMap())
                val report = assertIs<TextContent>(response.content.single()).text
                assertEquals("slack\tDEGRADED\tIllegalStateException", report)
                assertFalse(report.contains(providerSecret))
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
    fun `missing or weak bearer secret fails closed before binding`() = runBlocking {
        val missing = LocalMcpHost(
            config = McpHostConfig(port = 0),
            tokenProvider = { null },
            serverFactory = ::newTestServer,
        )
        val missingError = assertFailsWith<IllegalStateException> { missing.start() }
        assertEquals(McpHostState.FAILED, missing.diagnostics().state)
        assertNull(missing.diagnostics().port)
        assertFalse(missingError.message.orEmpty().contains("null"))
        missing.close()

        val weakSecret = "too-short-secret"
        val weak = LocalMcpHost(
            config = McpHostConfig(port = 0),
            tokenProvider = { weakSecret },
            serverFactory = ::newTestServer,
        )
        val weakError = assertFailsWith<IllegalStateException> { weak.start() }
        assertEquals(McpHostState.FAILED, weak.diagnostics().state)
        assertNull(weak.diagnostics().port)
        assertFalse(weakError.message.orEmpty().contains(weakSecret))
        weak.close()
    }

    @Test
    fun `rejects missing bearer token and hostile host or origin`() = runBlocking {
        val secret = "sphinx-auth-check-" + "z".repeat(40)
        val host = newHost(secret)
        val httpClient = HttpClient(CIO)
        try {
            val diagnostics = host.start()
            val url = requireNotNull(diagnostics.endpointUrl)

            val missingAuth = httpClient.post(url) {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Unauthorized, missingAuth.status)

            val wrongAuth = httpClient.post(url) {
                header(HttpHeaders.Authorization, "Bearer wrong-token")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Unauthorized, wrongAuth.status)

            val missingSession = httpClient.get(url) {
                header(HttpHeaders.Authorization, "Bearer $secret")
            }
            assertEquals(HttpStatusCode.BadRequest, missingSession.status)

            val unknownSession = httpClient.get(url) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                header("Mcp-Session-Id", "not-a-real-session")
            }
            assertEquals(HttpStatusCode.NotFound, unknownSession.status)

            val hostileOrigin = httpClient.post(url) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                header(HttpHeaders.Origin, "http://evil.example")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileOrigin.status)

            val hostileHost = httpClient.post(url) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                header(HttpHeaders.Host, "evil.example")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Forbidden, hostileHost.status)
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `rejects request bodies larger than configured limit`() = runBlocking {
        val secret = "sphinx-size-limit-" + "q".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxRequestBodySize = 1_024),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val client = HttpClient(CIO)
        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val response = client.post(endpoint) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                contentType(ContentType.Application.Json)
                setBody("""{"padding":"${"x".repeat(2_048)}"}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertFalse(response.bodyAsText().contains(secret))
        } finally {
            client.close()
            host.close()
        }
    }

    @Test
    fun `close is idempotent and clears runtime diagnostics`() = runBlocking {
        val host = newHost("sphinx-close-test-" + "c".repeat(40))
        val initial = host.start()
        assertEquals(McpHostState.RUNNING, initial.state)
        host.stop()
        host.stop()
        val stopped = host.diagnostics()
        assertEquals(McpHostState.STOPPED, stopped.state)
        assertNull(stopped.port)
        assertEquals(0, stopped.activeSessions)
        host.close()
    }

    @Test
    fun `host can restart after a graceful stop`() = runBlocking {
        val host = newHost("sphinx-restart-test-" + "r".repeat(40))
        try {
            val firstStart = host.start()
            assertEquals(McpHostState.RUNNING, firstStart.state)
            host.stop()

            val secondStart = host.start()
            assertEquals(McpHostState.RUNNING, secondStart.state)
            assertNotNull(secondStart.port)
            assertEquals("127.0.0.1", secondStart.bindAddress)
            host.stop()
            assertEquals(McpHostState.STOPPED, host.diagnostics().state)
        } finally {
            host.close()
        }
    }

    @Test
    fun `enforces maximum concurrent MCP sessions before allocating another server session`() = runBlocking {
        val secret = "sphinx-session-capacity-" + "m".repeat(40)
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0, maxSessions = 1),
            tokenProvider = { secret },
            serverFactory = ::newTestServer,
        )
        val httpClient = HttpClient(CIO)

        try {
            val endpoint = requireNotNull(host.start().endpointUrl)
            val client = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            try {
                assertEquals(listOf("health"), client.listTools().tools.map { it.name })
                assertEquals(1, host.diagnostics().activeSessions)

                // Capacity is rejected before the request body is parsed or another
                // Server/session is created, so the body can be deliberately minimal.
                val overflow = httpClient.post(endpoint) {
                    header(HttpHeaders.Authorization, "Bearer $secret")
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.ServiceUnavailable, overflow.status)
                assertEquals(1, host.diagnostics().activeSessions)
                assertFalse(overflow.bodyAsText().contains(secret))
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
    fun `idle MCP sessions expire and release their reserved capacity`() = runBlocking {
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
            val client = httpClient.mcpStreamableHttp(
                url = endpoint,
                requestBuilder = { header(HttpHeaders.Authorization, "Bearer $secret") },
            )
            assertEquals(listOf("health"), client.listTools().tools.map { it.name })
            assertEquals(1, host.diagnostics().activeSessions)

            withTimeout(5_000) {
                while (host.diagnostics().activeSessions != 0) delay(25)
            }
            assertEquals(0, host.diagnostics().activeSessions)
            runCatching { client.close() }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `rejects unsafe MCP host bounds and endpoint paths at configuration time`() {
        assertFailsWith<IllegalArgumentException> { McpHostConfig(port = -1) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(port = 65_536) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(endpointPath = "/api/../mcp") }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(endpointPath = "//mcp") }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(maxSessions = 0) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(maxSessions = 2_049) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(sessionIdleTimeoutMillis = 999) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(maxRequestBodySize = 1_023) }
        assertFailsWith<IllegalArgumentException> { McpHostConfig(shutdownTimeoutMillis = 0) }
    }

    private fun newHost(secret: String) = LocalMcpHost(
        config = McpHostConfig(port = 0),
        tokenProvider = { secret },
        serverFactory = ::newTestServer,
    )

    private fun newTestServer(): Server {
        val server = Server(
            Implementation(name = "sphinx-mcp-test", version = "1.0.0"),
            ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(),
                ),
            ),
        )
        server.addTool(
            name = "health",
            description = "Returns a static host health response",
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
