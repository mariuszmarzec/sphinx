package dev.mariusz.sphinx.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

enum class McpProviderState {
    STOPPED,
    STARTING,
    READY,
    DEGRADED,
    FAILED,
}

/**
 * Safe, operator-facing provider health. Deliberately has no free-form message, URL,
 * credentials, session identifiers, payload fragments or request headers.
 */
data class McpProviderDiagnostics(
    val providerId: String,
    val state: McpProviderState,
    val lastFailureCode: String? = null,
) {
    init {
        require(providerId.matches(PROVIDER_ID_PATTERN)) { "MCP provider ID must be a safe identifier" }
        require(lastFailureCode == null || lastFailureCode.matches(FAILURE_CODE_PATTERN)) {
            "MCP provider failure code must be a safe category"
        }
    }

    private companion object {
        const val PROVIDERS_HEALTH_TOOL = "sphinx_providers_health"
        val PROVIDER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        val FAILURE_CODE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    }
}

/**
 * A provider module owns its provider-specific resources and registers provider-neutral MCP tools.
 * The host starts modules once per server runtime, shares them across MCP transport sessions, and
 * stops them after closing sessions. Tool registration runs against a fresh SDK Server per session.
 */
interface McpProviderModule {
    /** Stable identifier used for diagnostics and duplicate detection. */
    val providerId: String

    suspend fun start() = Unit

    suspend fun stop() = Unit

    /** Override to expose safe operational health. Never include payloads, tokens or exception messages. */
    fun diagnostics(): McpProviderDiagnostics = McpProviderDiagnostics(providerId, McpProviderState.READY)

    fun registerTools(server: Server)
}

/** Provider lifecycle contract consumed by the generic local MCP host. */
interface McpProviderLifecycle {
    suspend fun start()

    suspend fun stop()

    fun diagnostics(): List<McpProviderDiagnostics>
}

/** Default lifecycle for hosts that do not configure any provider modules. */
object EmptyMcpProviderLifecycle : McpProviderLifecycle {
    override suspend fun start() = Unit

    override suspend fun stop() = Unit

    override fun diagnostics(): List<McpProviderDiagnostics> = emptyList()
}

/**
 * Creates one independent MCP SDK Server per transport session and composes all configured
 * provider modules. Provider resources are started once and shared across sessions.
 *
 * A provider failure is isolated: the host remains available, other providers may start, and
 * tools are registered only for modules that are currently READY. This lets diagnostics report
 * a degraded installation without taking down unrelated connectors.
 */
class ProviderNeutralMcpServerFactory(
    providerModules: List<McpProviderModule> = emptyList(),
    private val implementationName: String = "sphinx",
    private val implementationVersion: String = "0.1.0",
) : McpProviderLifecycle {
    private val providers = providerModules.toList()
    private val lifecycleMutex = Mutex()
    private val startedProviders = mutableListOf<McpProviderModule>()
    private val lifecycleStates = ConcurrentHashMap<String, McpProviderDiagnostics>()
    private var started = false

    init {
        require(implementationName.isNotBlank()) { "MCP implementation name must not be blank" }
        require(implementationVersion.isNotBlank()) { "MCP implementation version must not be blank" }
        require(providers.all { it.providerId.matches(PROVIDER_ID_PATTERN) }) {
            "MCP provider IDs must be safe identifiers"
        }
        require(providers.map { it.providerId }.distinct().size == providers.size) {
            "MCP provider module IDs must be unique"
        }
        providers.forEach { provider ->
            lifecycleStates[provider.providerId] =
                McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
        }
    }

    override suspend fun start() = lifecycleMutex.withLock {
        if (started) return@withLock

        val startedThisAttempt = mutableListOf<McpProviderModule>()
        for (provider in providers) {
            lifecycleStates[provider.providerId] =
                McpProviderDiagnostics(provider.providerId, McpProviderState.STARTING)
            try {
                provider.start()
                startedThisAttempt += provider
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.READY)
            } catch (cause: CancellationException) {
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                stopPartiallyStartedProvider(provider)
                rollback(startedThisAttempt)
                throw cause
            } catch (cause: Exception) {
                // A provider may allocate some resources before reporting startup failure.
                // Best-effort stop that provider, then continue starting independent providers.
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                stopPartiallyStartedProvider(provider)
            }
        }

        startedProviders.clear()
        startedProviders.addAll(startedThisAttempt)
        started = true
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        withContext(NonCancellable) {
            for (provider in startedProviders.asReversed()) {
                try {
                    provider.stop()
                    lifecycleStates[provider.providerId] =
                        McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
                } catch (cause: Exception) {
                    lifecycleStates[provider.providerId] =
                        McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                }
            }
            startedProviders.clear()
            started = false
        }
    }

    override fun diagnostics(): List<McpProviderDiagnostics> = providers.map { provider ->
        val lifecycle = lifecycleStates[provider.providerId]
            ?: McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
        if (lifecycle.state != McpProviderState.READY) {
            lifecycle
        } else {
            runCatching { provider.diagnostics() }
                .fold(
                    onSuccess = { reported ->
                        if (reported.providerId == provider.providerId) {
                            reported
                        } else {
                            McpProviderDiagnostics(
                                providerId = provider.providerId,
                                state = McpProviderState.DEGRADED,
                                lastFailureCode = "INVALID_HEALTH_REPORT",
                            )
                        }
                    },
                    onFailure = {
                        McpProviderDiagnostics(
                            providerId = provider.providerId,
                            state = McpProviderState.DEGRADED,
                            lastFailureCode = safeFailureCode(it),
                        )
                    },
                )
        }
    }

    /** Called by LocalMcpHost once per newly initialized transport session. */
    fun create(): Server = newServer().also { server ->
        val readyProviderIds = diagnostics()
            .filter { it.state == McpProviderState.READY }
            .mapTo(hashSetOf()) { it.providerId }
        providers.filter { it.providerId in readyProviderIds }.forEach { provider ->
            // Register against a temporary server so a provider throwing halfway through
            // registration cannot leave a partially populated tool set in this session.
            try {
                val providerServer = newServer(includeProvidersHealthTool = false)
                provider.registerTools(providerServer)
                val conflictingToolNames = providerServer.tools.keys.intersect(server.tools.keys)
                require(conflictingToolNames.isEmpty()) {
                    "MCP provider tool names must be unique across configured providers"
                }
                if (providerServer.tools.isNotEmpty()) {
                    server.addTools(providerServer.tools.values.toList())
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.DEGRADED, safeFailureCode(cause))
            }
        }
    }

    private fun newServer(includeProvidersHealthTool: Boolean = true): Server = Server(
        serverInfo = Implementation(
            name = implementationName,
            version = implementationVersion,
        ),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                // Sphinx registers a stable per-session tool catalogue; it does not emit
                // tools/list_changed notifications. The capability object itself is the
                // protocol declaration, not the catalogue of tool definitions.
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
        instructionsProvider = { MCP_SERVER_INSTRUCTIONS },
    ).also { server ->
        if (includeProvidersHealthTool) {
            server.addTool(
                name = PROVIDERS_HEALTH_TOOL,
                description = "Returns safe lifecycle health for configured MCP provider modules",
                inputSchema = ToolSchema(),
            ) {
                val snapshot = diagnostics()
                val report = snapshot.joinToString(separator = "\n") { provider ->
                    "${provider.providerId}\t${provider.state.name}\t${provider.lastFailureCode ?: "NONE"}"
                }.ifEmpty { "No MCP providers configured." }
                CallToolResult(content = listOf(TextContent(report)))
            }
        }
    }

    private suspend fun stopPartiallyStartedProvider(provider: McpProviderModule) {
        withContext(NonCancellable) {
            try {
                provider.stop()
            } catch (_: Exception) {
                // Preserve the original startup failure category.
            }
        }
    }

    private suspend fun rollback(startedThisAttempt: List<McpProviderModule>) {
        withContext(NonCancellable) {
            startedThisAttempt.asReversed().forEach { provider ->
                try {
                    provider.stop()
                    lifecycleStates[provider.providerId] =
                        McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
                } catch (cause: Exception) {
                    lifecycleStates[provider.providerId] =
                        McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                }
            }
        }
        startedProviders.clear()
        started = false
    }

    private fun safeFailureCode(error: Throwable): String =
        error::class.simpleName?.takeIf { it.matches(FAILURE_CODE_PATTERN) } ?: "PROVIDER_ERROR"

    private companion object {
        const val MCP_SERVER_INSTRUCTIONS =
            "Sphinx exposes tools through the MCP tools/list method. An empty capabilities.tools object " +
                "is a valid declaration that the server supports tools; it is not the tool catalogue. " +
                "Always discover exact tool names with tools/list. The base tool sphinx_providers_health " +
                "is always registered. Slack tools include concise namespaced-client aliases: " +
                "resolve_destination, prepare_manual_send, send_message and modify_emoji_reaction. " +
                "Legacy sphinx_* names remain available for compatibility. Direct sending is exposed " +
                "only when SEND_MESSAGES is enabled; reaction preparation is separately capability-gated. " +
                "Some tools are conditional on provider readiness and configured capabilities. " +
                "Use the exact names returned by tools/list; do not guess wrapper names."

        const val PROVIDERS_HEALTH_TOOL = "sphinx_providers_health"
        val PROVIDER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        val FAILURE_CODE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    }
}
