package dev.mariusz.sphinx.mcp

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.routing.Route
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.modelcontextprotocol.kotlin.sdk.server.DnsRebindingProtection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val LOOPBACK_BIND_ADDRESS = "127.0.0.1"
private const val MCP_SESSION_ID_HEADER = "mcp-session-id"
private const val AUTH_REALM = "Sphinx local MCP"

/** Runtime configuration. The bind address is deliberately not configurable. */
data class McpHostConfig(
    val port: Int = 38_700,
    val endpointPath: String = "/mcp",
    val maxSessions: Int = 128,
    val sessionIdleTimeoutMillis: Long = 30 * 60 * 1_000L,
    val maxRequestBodySize: Long = 1_048_576L,
    val shutdownGracePeriodMillis: Long = 1_000L,
    val shutdownTimeoutMillis: Long = 5_000L,
) {
    init {
        require(port in 0..65_535) { "MCP port must be between 0 and 65535" }
        require(endpointPath.matches(Regex("^/[A-Za-z0-9._/-]*$"))) {
            "MCP endpoint path must be an absolute, plain path"
        }
        require(!endpointPath.contains("..") && !endpointPath.contains("//")) {
            "MCP endpoint path contains an unsafe segment"
        }
        require(maxSessions in 1..2_048) { "MCP maxSessions must be between 1 and 2048" }
        require(sessionIdleTimeoutMillis in 1_000L..86_400_000L) {
            "MCP session idle timeout must be between 1 second and 24 hours"
        }
        require(maxRequestBodySize in 1_024L..4_194_304L) {
            "MCP request body limit must be between 1 KiB and 4 MiB"
        }
        require(shutdownGracePeriodMillis >= 0 && shutdownTimeoutMillis > 0) {
            "Invalid MCP shutdown timeouts"
        }
    }
}

enum class McpHostState {
    STOPPED,
    STARTING,
    RUNNING,
    FAILED,
}

data class McpHostDiagnostics(
    val state: McpHostState,
    val bindAddress: String,
    val port: Int?,
    val endpointPath: String,
    val activeSessions: Int,
    val maxSessions: Int,
    val startedAtEpochMillis: Long?,
    /** Stable exception category only. Exception messages and HTTP headers are never exposed. */
    val lastFailureCode: String?,
    val providers: List<McpProviderDiagnostics> = emptyList(),
) {
    val endpointUrl: String?
        get() = port?.let { "http://$bindAddress:$it$endpointPath" }
}

/**
 * Stateful, loopback-only MCP Streamable HTTP host.
 *
 * The bearer secret is requested at start time and never appears in configuration,
 * diagnostics, exception messages or log output. A new SDK Server instance is created
 * per MCP session so handlers and notification subscriptions cannot leak between clients.
 */
class LocalMcpHost(
    private val config: McpHostConfig = McpHostConfig(),
    private val tokenProvider: () -> String? = { System.getenv("SPHINX_MCP_AUTH_TOKEN") },
    private val providerLifecycle: McpProviderLifecycle = EmptyMcpProviderLifecycle,
    private val serverFactory: () -> Server,
) : AutoCloseable {
    private val lifecycleMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entriesById = ConcurrentHashMap<String, SessionEntry>()
    private val allEntries = ConcurrentHashMap.newKeySet<SessionEntry>()
    private val reservedSessionCount = AtomicInteger(0)
    private val state = AtomicReference(McpHostState.STOPPED)
    private val lastFailureCode = AtomicReference<String?>(null)
    private val startedAtEpochMillis = AtomicLong(0L)

    private var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
    private var boundPort: Int? = null
    private var cleanupJob: Job? = null
    @Volatile private var tokenBytes: ByteArray? = null

    suspend fun start(): McpHostDiagnostics = lifecycleMutex.withLock {
        if (state.get() == McpHostState.RUNNING) return@withLock diagnostics()
        state.set(McpHostState.STARTING)
        lastFailureCode.set(null)
        try {
            val secret = tokenProvider()
            require(isStrongLocalSecret(secret)) {
                "MCP authentication is not configured with a valid local secret"
            }
            tokenBytes = requireNotNull(secret).toByteArray(StandardCharsets.UTF_8)
            providerLifecycle.start()

            val newEngine = embeddedServer(
                factory = Netty,
                host = LOOPBACK_BIND_ADDRESS,
                port = config.port,
            ) {
                configureMcpRoutes()
            }
            engine = newEngine
            newEngine.start(wait = false)
            boundPort = newEngine.engine.resolvedConnectors().single().port
            startedAtEpochMillis.set(System.currentTimeMillis())
            state.set(McpHostState.RUNNING)
            startSessionCleanup()
            diagnostics()
        } catch (error: CancellationException) {
            cleanupFailedStartup()
            state.set(McpHostState.FAILED)
            lastFailureCode.set("STARTUP_CANCELLED")
            throw error
        } catch (error: Exception) {
            cleanupFailedStartup()
            state.set(McpHostState.FAILED)
            lastFailureCode.set(safeFailureCode(error))
            throw IllegalStateException("Sphinx local MCP host failed to start (" + safeFailureCode(error) + ")")
        }
    }

    fun diagnostics(): McpHostDiagnostics = McpHostDiagnostics(
        state = state.get(),
        bindAddress = LOOPBACK_BIND_ADDRESS,
        port = boundPort,
        endpointPath = config.endpointPath,
        activeSessions = reservedSessionCount.get().coerceAtLeast(0),
        maxSessions = config.maxSessions,
        startedAtEpochMillis = startedAtEpochMillis.get().takeIf { it > 0L },
        lastFailureCode = lastFailureCode.get(),
        providers = providerLifecycle.diagnostics(),
    )

    suspend fun stop() = lifecycleMutex.withLock {
        try {
            cleanupJob?.cancelAndJoin()
            cleanupJob = null
            allEntries.toList().forEach { entry -> closeEntry(entry) }
        } finally {
            withContext(NonCancellable) {
                try {
                    engine?.stop(
                        gracePeriodMillis = config.shutdownGracePeriodMillis,
                        timeoutMillis = config.shutdownTimeoutMillis,
                    )
                } catch (error: Exception) {
                    recordFailure(error)
                } finally {
                    engine = null
                    boundPort = null
                    clearTokenBytes()
                    try {
                        providerLifecycle.stop()
                    } catch (error: Exception) {
                        recordFailure(error)
                    }
                    state.set(McpHostState.STOPPED)
                }
            }
        }
    }

    override fun close() {
        runBlocking { stop() }
        scope.cancel()
    }

    private fun Application.configureMcpRoutes() {
        install(SSE)
        install(ContentNegotiation) {
            json(McpJson)
        }
        install(Authentication) {
            bearer("mcp-local-bearer") {
                realm = AUTH_REALM
                authenticate { credential ->
                    val expected = tokenBytes
                    val presented = credential.token.toByteArray(StandardCharsets.UTF_8)
                    if (expected != null && MessageDigest.isEqual(expected, presented)) {
                        UserIdPrincipal("sphinx-local-client")
                    } else {
                        null
                    }
                }
            }
        }

        routing {
            authenticate("mcp-local-bearer") {
                route(config.endpointPath) {
                    install(DnsRebindingProtection) {
                        allowedHosts = listOf("127.0.0.1", "localhost", "[::1]")
                        allowedOrigins = listOf(
                            "http://127.0.0.1",
                            "http://localhost",
                            "http://[::1]",
                        )
                    }

                    installGetSessionGuard()
                    sse {
                        val sessionId = call.request.header(MCP_SESSION_ID_HEADER) ?: return@sse
                        val entry = entriesById[sessionId] ?: return@sse
                        if (!entry.touch()) return@sse
                        handleSafely(call) {
                            entry.transport.handleRequest(this, call)
                        }
                    }

                    post {
                        handlePost(call)
                    }

                    delete {
                        val entry = findSession(call) ?: return@delete
                        if (!entry.beginRequest()) {
                            call.respond(HttpStatusCode.NotFound, "MCP session not found")
                            return@delete
                        }
                        try {
                            handleSafely(call) {
                                entry.transport.handleRequest(null, call)
                            }
                        } finally {
                            entry.endRequest()
                            closeEntry(entry)
                        }
                    }
                }
            }
        }
    }

    /**
     * SSE sends status and content headers before executing its handler. Validate the
     * session in the route call pipeline so malformed/unknown GETs still receive 400/404.
     * This follows the guard used by the official Kotlin SDK Streamable HTTP route.
     */
    private fun Route.installGetSessionGuard() {
        val guard = createRouteScopedPlugin("SphinxMcpGetSessionGuard") {
            onCall { call ->
                if (call.request.httpMethod != HttpMethod.Get || call.isHandled) return@onCall
                val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
                if (sessionId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, "MCP session ID is required")
                    return@onCall
                }
                val entry = entriesById[sessionId]
                if (entry == null || !entry.touch()) {
                    call.respond(HttpStatusCode.NotFound, "MCP session not found")
                    return@onCall
                }
                call.response.header(MCP_SESSION_ID_HEADER, sessionId)
            }
        }
        install(guard)
    }

    private suspend fun handlePost(call: io.ktor.server.application.ApplicationCall) {
        val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
        if (!sessionId.isNullOrBlank()) {
            val entry = entriesById[sessionId]
            if (entry == null) {
                call.respond(HttpStatusCode.NotFound, "MCP session not found")
                return
            }
            if (!entry.beginRequest()) {
                call.respond(HttpStatusCode.NotFound, "MCP session not found")
                return
            }
            try {
                handleSafely(call) { entry.transport.handleRequest(null, call) }
            } finally {
                entry.endRequest()
            }
            return
        }

        val entry = createSessionEntry(call) ?: return
        if (!entry.beginRequest()) {
            closeEntry(entry)
            call.respond(HttpStatusCode.NotFound, "MCP session initialization was interrupted")
            return
        }
        try {
            handleSafely(call) { entry.transport.handleRequest(null, call) }
        } finally {
            entry.endRequest()
            // A first POST which never initializes an MCP session must not consume a slot.
            if (entry.transport.sessionId == null) closeEntry(entry)
        }
    }

    private suspend fun createSessionEntry(
        call: io.ktor.server.application.ApplicationCall,
    ): SessionEntry? {
        val reserved = reservedSessionCount.incrementAndGet()
        if (reserved > config.maxSessions) {
            reservedSessionCount.decrementAndGet()
            call.respond(HttpStatusCode.ServiceUnavailable, "MCP session capacity reached")
            return null
        }

        val transport = StreamableHttpServerTransport(
            StreamableHttpServerTransport.Configuration(
                enableJsonResponse = true,
                maxRequestBodySize = config.maxRequestBodySize,
            ),
        )
        val server = try {
            serverFactory()
        } catch (error: CancellationException) {
            reservedSessionCount.decrementAndGet()
            throw error
        } catch (error: Exception) {
            reservedSessionCount.decrementAndGet()
            recordFailure(error)
            call.respond(HttpStatusCode.InternalServerError, "MCP server initialization failed")
            return null
        }
        val entry = SessionEntry(transport, server)
        entry.onReleased = {
            entry.sessionId?.let { id -> entriesById.remove(id, entry) }
            allEntries.remove(entry)
        }
        // Install callbacks before creating the SDK session so early close/initialization is observed.
        transport.setOnSessionInitialized { id ->
            entry.sessionId = id
            entry.touch()
            entriesById[id] = entry
        }
        transport.setOnSessionClosed { id ->
            // The DELETE route closes the owning SDK Server after the transport finishes
            // handling the request; do not race a concurrent close against handleDeleteRequest.
            entriesById.remove(id, entry)
        }
        server.onClose {
            entry.sessionId?.let { id -> entriesById.remove(id, entry) }
            entry.releaseSlot()
        }
        allEntries.add(entry)

        try {
            entry.session = server.createSession(transport)
            return entry
        } catch (error: CancellationException) {
            closeEntry(entry)
            throw error
        } catch (error: Exception) {
            recordFailure(error)
            closeEntry(entry)
            call.respond(HttpStatusCode.InternalServerError, "MCP session initialization failed")
            return null
        }
    }

    private suspend fun findSession(
        call: io.ktor.server.application.ApplicationCall,
    ): SessionEntry? {
        val sessionId = call.request.header(MCP_SESSION_ID_HEADER)
        if (sessionId.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "MCP session ID is required")
            return null
        }
        val entry = entriesById[sessionId]
        if (entry == null) {
            call.respond(HttpStatusCode.NotFound, "MCP session not found")
            return null
        }
        return entry
    }

    private suspend fun handleSafely(
        call: io.ktor.server.application.ApplicationCall,
        operation: suspend () -> Unit,
    ) {
        try {
            operation()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            recordFailure(error)
            if (!call.response.isCommitted) {
                call.respond(HttpStatusCode.InternalServerError, "MCP transport error")
            }
        }
    }

    private fun startSessionCleanup() {
        cleanupJob = scope.launch {
            while (isActive) {
                delay((config.sessionIdleTimeoutMillis / 4).coerceIn(1_000L, 60_000L))
                val cutoff = System.nanoTime() - config.sessionIdleTimeoutMillis * 1_000_000L
                allEntries.toList()
                    .filter { it.isIdleBefore(cutoff) }
                    .forEach { closeEntry(it, onlyIfIdle = true) }
            }
        }
    }

    private suspend fun closeEntry(entry: SessionEntry, onlyIfIdle: Boolean = false) {
        if (!entry.beginClose(onlyIfIdle)) return
        try {
            try {
                entry.server.close()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                recordFailure(error)
            } finally {
                try {
                    entry.transport.close()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    recordFailure(error)
                }
            }
        } finally {
            entry.releaseSlot()
        }
    }

    private suspend fun cleanupFailedStartup() {
        withContext(NonCancellable) {
            try {
                cleanupJob?.cancelAndJoin()
            } catch (_: Exception) {
                // Preserve the original startup error.
            } finally {
                cleanupJob = null
            }
            try {
                engine?.stop(
                    gracePeriodMillis = config.shutdownGracePeriodMillis,
                    timeoutMillis = config.shutdownTimeoutMillis,
                )
            } catch (_: Exception) {
                // Preserve the original startup error and never expose server details.
            } finally {
                engine = null
                boundPort = null
                try {
                    providerLifecycle.stop()
                } catch (_: Exception) {
                    // Provider cleanup failures are visible through provider diagnostics.
                }
                clearTokenBytes()
            }
        }
    }

    private fun clearTokenBytes() {
        tokenBytes?.fill(0)
        tokenBytes = null
    }

    private fun recordFailure(error: Throwable) {
        lastFailureCode.set(safeFailureCode(error))
    }

    private fun isStrongLocalSecret(value: String?): Boolean =
        value != null &&
            value.length >= MIN_SECRET_LENGTH &&
            value.all { it.code in 33..126 }

    private fun safeFailureCode(error: Throwable): String =
        error::class.simpleName?.takeIf { it.isNotBlank() }?.take(64) ?: "UNKNOWN_ERROR"

    private inner class SessionEntry(
        val transport: StreamableHttpServerTransport,
        val server: Server,
    ) {
        private val lifecycleLock = Any()
        private var closed = false
        private var activeRequests = 0
        private val slotReleased = AtomicBoolean(false)
        val lastTouchedNanos = AtomicLong(System.nanoTime())
        @Volatile var sessionId: String? = null
        @Volatile var session: io.modelcontextprotocol.kotlin.sdk.server.ServerSession? = null
        @Volatile var onReleased: (() -> Unit)? = null

        fun touch(): Boolean = synchronized(lifecycleLock) {
            if (closed) return@synchronized false
            lastTouchedNanos.set(System.nanoTime())
            true
        }

        fun beginRequest(): Boolean = synchronized(lifecycleLock) {
            if (closed) return@synchronized false
            activeRequests += 1
            lastTouchedNanos.set(System.nanoTime())
            true
        }

        fun endRequest() = synchronized(lifecycleLock) {
            activeRequests = (activeRequests - 1).coerceAtLeast(0)
            if (activeRequests == 0) {
                // A long-running request is activity; start the idle timeout when it finishes.
                lastTouchedNanos.set(System.nanoTime())
            }
        }

        fun isIdleBefore(cutoffNanos: Long): Boolean = synchronized(lifecycleLock) {
            !closed && activeRequests == 0 && lastTouchedNanos.get() < cutoffNanos
        }

        fun beginClose(onlyIfIdle: Boolean): Boolean = synchronized(lifecycleLock) {
            if (closed || (onlyIfIdle && activeRequests > 0)) return@synchronized false
            closed = true
            true
        }

        fun releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) {
                onReleased?.invoke()
                reservedSessionCount.decrementAndGet()
            }
        }
    }

    private companion object {
        const val MIN_SECRET_LENGTH = 32
    }
}
