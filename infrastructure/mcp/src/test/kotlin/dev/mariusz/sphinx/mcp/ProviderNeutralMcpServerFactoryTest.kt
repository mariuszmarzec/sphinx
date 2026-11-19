package dev.mariusz.sphinx.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProviderNeutralMcpServerFactoryTest {
    @Test
    fun `composes multiple provider modules without provider-specific host branching`() {
        val factory = ProviderNeutralMcpServerFactory(
            providerModules = listOf(
                TestProviderModule("slack"),
                TestProviderModule("future-provider"),
            ),
        )

        val server = factory.create()

        assertEquals(setOf("slack-health", "future-provider-health"), server.tools.keys)
    }

    @Test
    fun `rejects duplicate provider module identifiers`() {
        assertFailsWith<IllegalArgumentException> {
            ProviderNeutralMcpServerFactory(
                providerModules = listOf(
                    TestProviderModule("slack"),
                    TestProviderModule("slack"),
                ),
            )
        }
    }

    private class TestProviderModule(
        override val providerId: String,
    ) : McpProviderModule {
        override fun registerTools(server: Server) {
            server.addTool(
                name = "$providerId-health",
                description = "Test tool registered by $providerId",
                inputSchema = ToolSchema(),
            ) {
                CallToolResult(content = listOf(TextContent("ok")))
            }
        }
    }
}
