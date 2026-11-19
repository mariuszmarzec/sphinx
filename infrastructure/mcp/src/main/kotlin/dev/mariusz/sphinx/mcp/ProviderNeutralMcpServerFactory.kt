package dev.mariusz.sphinx.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

/**
 * A provider module registers its own provider-neutral MCP tools against the common SDK server.
 * The MCP host does not branch on provider identity or depend on a specific connector.
 */
interface McpProviderModule {
    /** Stable, provider-neutral module identifier used for diagnostics and duplicate detection. */
    val providerId: String

    fun registerTools(server: Server)
}

/**
 * Creates one independent MCP SDK Server per transport session and composes all configured
 * provider modules. An empty list still exposes the protocol's tools/list capability with no
 * messaging operations registered.
 */
class ProviderNeutralMcpServerFactory(
    providerModules: List<McpProviderModule> = emptyList(),
    private val implementationName: String = "sphinx",
    private val implementationVersion: String = "0.1.0",
) {
    private val providers = providerModules.toList()

    init {
        require(implementationName.isNotBlank()) { "MCP implementation name must not be blank" }
        require(implementationVersion.isNotBlank()) { "MCP implementation version must not be blank" }
        require(providers.all { it.providerId.isNotBlank() }) { "MCP provider IDs must not be blank" }
        require(providers.map { it.providerId }.distinct().size == providers.size) {
            "MCP provider module IDs must be unique"
        }
    }

    fun create(): Server = Server(
        serverInfo = Implementation(
            name = implementationName,
            version = implementationVersion,
        ),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(),
            ),
        ),
    ).also { server ->
        providers.forEach { provider -> provider.registerTools(server) }
    }
}
