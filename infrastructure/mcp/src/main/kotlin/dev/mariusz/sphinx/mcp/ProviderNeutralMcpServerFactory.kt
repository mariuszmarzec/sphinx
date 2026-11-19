package dev.mariusz.sphinx.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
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

data class McpProviderDiagnostics(
    val providerId: String,
    val state: McpProviderState,
    /** Exception category only; arbitrary provider messages are not accepted. */
    val lastFailureCode: String? = null,
) {
    init {
        require(providerId.matches(PROVIDER_ID_PATTERN)) { "MCP provider ID must be a safe identifier" }
        require(lastFailureCode == null || lastFailureCode.matches(FAILURE_CODE_PATTERN)) {
            "MCP provider failure code must be a safe category"
        }
    }

    private companion object {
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

    /** Override to expose a safe health state; never include payloads, tokens or exception messages. */
    fun diagnostics(): McpProviderDiagnostics = McpProviderDiagnostics(providerId, McpProviderState.READY)

    fun registerTools(server: Server)
}

/** Provider lifecycle contract consumed by the generic local MCP host. */
interface McpProviderLifecycle {
    suspend fun start()

    suspend fun stop()

    fun diagnostics(): List<McpProviderDiagnostics>
}

/**
 * Creates one independent MCP SDK Server per transport session and composes all configured
 * provider modules. Provider resources themselves are started once and shared across sessions.
 * An empty list still exposes tools/list with no messaging operations registered.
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
                rollback(startedThisAttempt)
                throw cause
            } catch (cause: Exception) {
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                rollback(startedThisAttempt)
                throw IllegalStateException(
                    "MCP provider '${provider.providerId}' failed to start (${safeFailureCode(cause)})",
                )
            }
        }

        startedProviders.clear()
        startedProviders.addAll(startedThisAttempt)
        started = true
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        val toStop = startedProviders.toList().asReversed()
        var failed = false
        for (provider in toStop) {
            try {
                provider.stop()
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
            } catch (cause: CancellationException) {
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                failed = true
                throw cause
            } catch (cause: Exception) {
                lifecycleStates[provider.providerId] =
                    McpProviderDiagnostics(provider.providerId, McpProviderState.FAILED, safeFailureCode(cause))
                failed = true
            }
        }
        startedProviders.clear()
        started = false
        if (failed) throw IllegalStateException("One or more MCP providers failed to stop")
    }

    override fun diagnostics(): List<McpProviderDiagnostics> = providers.map { provider ->
        val lifecycle = lifecycleStates[provider.providerId]
            ?: McpProviderDiagnostics(provider.providerId, McpProviderState.STOPPED)
        if (lifecycle.state == McpProviderState.READY) {
            runCatching { provider.diagnostics() }
                .getOrElse { McpProviderDiagnostics(provider.providerId, McpProviderState.DEGRADED, safeFailureCode(it)) }
        } else {
            lifecycle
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
        val PROVIDER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        val FAILURE_CODE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    }
}
