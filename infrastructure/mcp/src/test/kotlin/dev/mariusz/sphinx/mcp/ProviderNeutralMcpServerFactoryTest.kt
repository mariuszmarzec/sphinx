package dev.mariusz.sphinx.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderNeutralMcpServerFactoryTest {
    @Test
    fun `starts providers once registers ready modules and stops in reverse order`() = runBlocking {
        val events = mutableListOf<String>()
        val factory = ProviderNeutralMcpServerFactory(
            providerModules = listOf(
                TestProviderModule("slack", events),
                TestProviderModule("calendar", events),
            ),
        )

        factory.start()
        factory.start()
        val server = factory.create()

        assertEquals(setOf("sphinx_providers_health", "slack-health", "calendar-health"), server.tools.keys)
        assertEquals(
            listOf(
                McpProviderDiagnostics("slack", McpProviderState.READY),
                McpProviderDiagnostics("calendar", McpProviderState.READY),
            ),
            factory.diagnostics(),
        )

        factory.stop()
        factory.stop()

        assertEquals(
            listOf("start:slack", "start:calendar", "stop:calendar", "stop:slack"),
            events,
        )
        assertTrue(factory.diagnostics().all { it.state == McpProviderState.STOPPED })
    }

    @Test
    fun `provider startup failure is isolated and only ready modules register tools`() = runBlocking {
        val events = mutableListOf<String>()
        val secret = "provider-token-must-not-leak"
        val broken = TestProviderModule("broken", events, startFailure = IllegalStateException("token=$secret"))
        val healthy = TestProviderModule("healthy", events)
        val factory = ProviderNeutralMcpServerFactory(providerModules = listOf(broken, healthy))

        factory.start()

        val statuses = factory.diagnostics().associateBy { it.providerId }
        assertEquals(McpProviderState.FAILED, statuses.getValue("broken").state)
        assertEquals("IllegalStateException", statuses.getValue("broken").lastFailureCode)
        assertEquals(McpProviderState.READY, statuses.getValue("healthy").state)
        assertFalse(factory.diagnostics().toString().contains(secret))

        val server = factory.create()
        assertEquals(setOf("sphinx_providers_health", "healthy-health"), server.tools.keys)
        factory.stop()

        // The failing provider is stopped to clean partial initialization before continuing.
        assertEquals(
            listOf("start:broken", "stop:broken", "start:healthy", "stop:healthy"),
            events,
        )
    }

    @Test
    fun `tool registration failure is isolated and does not leak partial tools`() = runBlocking {
        val events = mutableListOf<String>()
        val broken = TestProviderModule(
            providerId = "broken",
            events = events,
            registerFailure = IllegalStateException("token=registration-secret"),
        )
        val healthy = TestProviderModule("healthy", events)
        val factory = ProviderNeutralMcpServerFactory(providerModules = listOf(broken, healthy))

        factory.start()
        val server = factory.create()

        assertEquals(setOf("sphinx_providers_health", "healthy-health"), server.tools.keys)
        val statuses = factory.diagnostics().associateBy { it.providerId }
        assertEquals(McpProviderState.DEGRADED, statuses.getValue("broken").state)
        assertEquals("IllegalStateException", statuses.getValue("broken").lastFailureCode)
        assertEquals(McpProviderState.READY, statuses.getValue("healthy").state)
        assertFalse(statuses.toString().contains("registration-secret"))
        factory.stop()
    }

    @Test
    fun `provider health can report degraded without leaking arbitrary messages`() = runBlocking {
        val events = mutableListOf<String>()
        val secret = "session-cookie-should-never-appear"
        val provider = TestProviderModule(
            providerId = "slack",
            events = events,
            health = {
                throw IllegalStateException("cookie=$secret")
            },
        )
        val factory = ProviderNeutralMcpServerFactory(providerModules = listOf(provider))

        factory.start()
        val status = factory.diagnostics().single()

        assertEquals(McpProviderState.DEGRADED, status.state)
        assertEquals("IllegalStateException", status.lastFailureCode)
        assertFalse(status.toString().contains(secret))
        assertEquals(setOf("sphinx_providers_health"), factory.create().tools.keys)
        factory.stop()
    }

    @Test
    fun `duplicate or unsafe provider identifiers are rejected`() {
        assertFailsWith<IllegalArgumentException> {
            ProviderNeutralMcpServerFactory(
                providerModules = listOf(
                    TestProviderModule("slack", mutableListOf()),
                    TestProviderModule("slack", mutableListOf()),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ProviderNeutralMcpServerFactory(
                providerModules = listOf(TestProviderModule("slack/token", mutableListOf())),
            )
        }
    }

    @Test
    fun `duplicate tool names degrade only the later provider`() = runBlocking {
        val events = mutableListOf<String>()
        val first = TestProviderModule("first", events, toolNameOverride = "shared-health")
        val second = TestProviderModule("second", events, toolNameOverride = "shared-health")
        val third = TestProviderModule("third", events)
        val factory = ProviderNeutralMcpServerFactory(providerModules = listOf(first, second, third))

        factory.start()
        val server = factory.create()

        assertEquals(setOf("sphinx_providers_health", "shared-health", "third-health"), server.tools.keys)
        val statuses = factory.diagnostics().associateBy { it.providerId }
        assertEquals(McpProviderState.READY, statuses.getValue("first").state)
        assertEquals(McpProviderState.DEGRADED, statuses.getValue("second").state)
        assertEquals("IllegalArgumentException", statuses.getValue("second").lastFailureCode)
        assertEquals(McpProviderState.READY, statuses.getValue("third").state)
        factory.stop()
    }

    @Test
    fun `provider stop failure does not prevent remaining modules from stopping`() = runBlocking {
        val events = mutableListOf<String>()
        val first = TestProviderModule("first", events, stopFailure = IllegalStateException("secret text"))
        val second = TestProviderModule("second", events)
        val factory = ProviderNeutralMcpServerFactory(providerModules = listOf(first, second))

        factory.start()
        factory.stop()

        assertEquals(listOf("start:first", "start:second", "stop:second", "stop:first"), events)
        assertEquals(McpProviderState.FAILED, factory.diagnostics().first().state)
        assertEquals(McpProviderState.STOPPED, factory.diagnostics().last().state)
        assertFalse(factory.diagnostics().toString().contains("secret text"))
    }

    @Test
    fun `provider registry can be wired into host diagnostics and lifecycle`() = runBlocking {
        val events = mutableListOf<String>()
        val registry = ProviderNeutralMcpServerFactory(
            providerModules = listOf(TestProviderModule("slack", events)),
        )
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            tokenProvider = { "sphinx-provider-lifecycle-" + "h".repeat(40) },
            providerLifecycle = registry,
            serverFactory = registry::create,
        )

        try {
            val started = host.start()
            assertEquals(McpHostState.RUNNING, started.state)
            assertEquals("slack", started.providers.single().providerId)
            assertEquals(McpProviderState.READY, started.providers.single().state)

            host.stop()
            assertEquals(McpProviderState.STOPPED, host.diagnostics().providers.single().state)
        } finally {
            host.close()
        }
        assertEquals(listOf("start:slack", "stop:slack"), events)
    }

    private class TestProviderModule(
        override val providerId: String,
        private val events: MutableList<String>,
        private val startFailure: Exception? = null,
        private val stopFailure: Exception? = null,
        private val registerFailure: Exception? = null,
        private val health: (() -> McpProviderDiagnostics)? = null,
        private val toolNameOverride: String? = null,
    ) : McpProviderModule {
        override suspend fun start() {
            events += "start:$providerId"
            startFailure?.let { throw it }
        }

        override suspend fun stop() {
            events += "stop:$providerId"
            stopFailure?.let { throw it }
        }

        override fun diagnostics(): McpProviderDiagnostics =
            health?.invoke() ?: super<McpProviderModule>.diagnostics()

        override fun registerTools(server: Server) {
            server.addTool(
                name = toolNameOverride ?: "$providerId-health",
                description = "Test tool registered by $providerId",
                inputSchema = ToolSchema(),
            ) {
                CallToolResult(content = listOf(TextContent("ok")))
            }
            registerFailure?.let { throw it }
        }
    }
}
