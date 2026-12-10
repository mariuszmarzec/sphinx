package dev.mariusz.sphinx.desktop

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Persists uncaught desktop/runtime failures locally before delegating to the JVM handler.
 *
 * The report contains the exception stack only. It never captures Slack DOM, message
 * contents, browser storage, cookies, MCP tokens or application configuration values.
 */
internal object DesktopCrashDiagnostics {
    private const val MAX_STACK_TRACE_CHARS = 64 * 1024
    internal const val DEFAULT_ROTATION_SIZE_BYTES: Long = 5L * 1024 * 1024 // ~5 MiB
    internal const val DEFAULT_MAX_RETAINED_FILES: Int = 10
    private val installed = AtomicBoolean(false)

    // Correlation fields, each computed once per JVM launch and shared by every lifecycle record.
    private val sessionUuid: UUID = UUID.randomUUID()
    private val defaultParentPid: Long = ProcessHandle.current().parent().map { it.pid() }.orElse(-1L)
    private val defaultBuildCommit: String = System.getenv("SPHINX_BUILD_COMMIT")
        ?.takeIf { it.matches(Regex("^[a-fA-F0-9]{40}$")) }
        ?: "unknown"

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { recordLifecycleEvent("UNCAUGHT_EXCEPTION") }
                .onFailure { loggingError -> error.addSuppressed(loggingError) }
            runCatching {
                appendCrashReport(
                    logFile = SphinxDesktopRuntime.defaultAppDataDirectory()
                        .resolve("logs")
                        .resolve("desktop-crash.log"),
                    threadName = thread.name,
                    error = error,
                )
            }.onSuccess { path ->
                System.err.println("Sphinx crash details recorded in: $path")
            }.onFailure { loggingError ->
                error.addSuppressed(loggingError)
                System.err.println("Sphinx could not persist its crash report: ${loggingError.message}")
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                error.printStackTrace(System.err)
            }
        }
        runCatching {
            val path = recordLifecycleEvent("MAIN_ENTERED")
            System.err.println("Sphinx lifecycle diagnostics enabled: $path")
        }.onFailure { loggingError ->
            System.err.println("Sphinx could not write startup diagnostics: ${loggingError.message}")
        }
    }

    internal fun recordLifecycleEvent(event: String): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        return appendLifecycleEvent(
            logFile = defaultLifecycleLogFile(),
            event = event,
            threadName = Thread.currentThread().name,
            sessionId = sessionUuid,
            parentPid = defaultParentPid,
            buildCommit = defaultBuildCommit,
        )
    }

    internal fun recordShutdownStart(
        sessionId: UUID = sessionUuid,
        logFile: Path = defaultLifecycleLogFile(),
    ): Path =
        appendShutdownEvent("SHUTDOWN_START", sessionId = sessionId, logFile = logFile)

    internal fun recordShutdownComplete(
        sessionId: UUID = sessionUuid,
        logFile: Path = defaultLifecycleLogFile(),
    ): Path =
        appendShutdownEvent("SHUTDOWN_COMPLETE", sessionId = sessionId, logFile = logFile)

    internal fun recordShutdownFailure(
        sessionId: UUID = sessionUuid,
        error: Throwable,
        logFile: Path = defaultLifecycleLogFile(),
    ): Path =
        appendShutdownEvent("SHUTDOWN_FAILURE", sessionId = sessionId, errorDetail = error.toString(), logFile = logFile)

    private fun appendShutdownEvent(
        event: String,
        sessionId: UUID,
        logFile: Path,
        errorDetail: String? = null,
    ): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        return appendLifecycleEvent(
            logFile = logFile,
            event = event,
            threadName = Thread.currentThread().name,
            sessionId = sessionId,
            parentPid = defaultParentPid,
            buildCommit = defaultBuildCommit,
            errorDetail = errorDetail,
        )
    }

    internal fun defaultLifecycleLogFile(): Path =
        SphinxDesktopRuntime.defaultAppDataDirectory()
            .resolve("logs")
            .resolve("desktop-lifecycle.log")

    internal fun appendLifecycleEvent(
        logFile: Path,
        event: String,
        threadName: String,
        sessionId: UUID = sessionUuid,
        parentPid: Long = -1L,
        buildCommit: String = "unknown",
        occurredAt: Instant = Instant.now(),
        rotationSize: Long = DEFAULT_ROTATION_SIZE_BYTES,
        maxFiles: Int = DEFAULT_MAX_RETAINED_FILES,
        errorDetail: String? = null,
    ): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        val record = buildString {
            appendLine("occurredAt=$occurredAt")
            appendLine("event=$event")
            appendLine("thread=$threadName")
            appendLine("sessionId=$sessionId")
            appendLine("parentPid=$parentPid")
            appendLine("buildCommit=${if (buildCommit.isBlank()) "unknown" else buildCommit}")
            appendLine("processId=${ProcessHandle.current().pid()}")
            appendLine("javaVersion=${System.getProperty("java.version").orEmpty()}")
            if (errorDetail != null) appendLine("error=$errorDetail")
            appendLine()
        }
        // Serialize append + rotation on the singleton so concurrent appends from the
        // main thread and the shutdown hook cannot race on file moves.
        synchronized(this) {
            Files.createDirectories(logFile.parent)
            Files.writeString(
                logFile,
                record,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            )
            rotateIfNeeded(logFile, rotationSize, maxFiles)
        }
        return logFile
    }

    /**
     * Bounds [logFile] to [rotationSize] bytes and retains at most [maxFiles] rotated
     * files (`<name>.1` newest through `<name>.maxFiles` oldest). The event just
     * written is promoted to `.1` and therefore always survives rotation.
     */
    private fun rotateIfNeeded(logFile: Path, rotationSize: Long, maxFiles: Int) {
        if (!Files.isRegularFile(logFile) || Files.size(logFile) <= rotationSize) return
        val parent = logFile.parent
        val base = logFile.fileName.toString()
        val oldest = parent.resolve("$base.$maxFiles")
        if (Files.isRegularFile(oldest)) Files.delete(oldest)
        for (i in (maxFiles - 1) downTo 1) {
            val current = parent.resolve("$base.$i")
            if (Files.isRegularFile(current)) {
                Files.move(current, parent.resolve("$base.${i + 1}"), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        Files.move(logFile, parent.resolve("$base.1"), StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun appendCrashReport(
        logFile: Path,
        threadName: String,
        error: Throwable,
        occurredAt: Instant = Instant.now(),
    ): Path {
        val stackTrace = StringWriter().also { writer ->
            error.printStackTrace(PrintWriter(writer))
        }.toString()
        val report = buildString {
            appendLine("=== SPHINX DESKTOP FAILURE ===")
            appendLine("occurredAt=$occurredAt")
            appendLine("thread=$threadName")
            appendLine("javaVersion=${System.getProperty("java.version").orEmpty()}")
            appendLine("os=${System.getProperty("os.name").orEmpty()} ${System.getProperty("os.version").orEmpty()}")
            appendLine("skikoRenderApi=${System.getProperty("skiko.renderApi").orEmpty()}")
            appendLine(stackTrace.take(MAX_STACK_TRACE_CHARS))
            if (stackTrace.length > MAX_STACK_TRACE_CHARS) appendLine("[stack trace truncated]")
            appendLine()
        }
        Files.createDirectories(logFile.parent)
        Files.writeString(
            logFile,
            report,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        )
        return logFile
    }
}

/**
 * Shutdown hook that ensures SphinxDesktopRuntime.close() is called exactly once
 * during JVM shutdown, regardless of whether shutdown is triggered by:
 * - Compose Window.onCloseRequest (normal exit)
 * - SIGTERM / SIGINT (process termination)
 * - Uncaught exception (crash)
 *
 * Uses AtomicBoolean for idempotency and aggregates cleanup errors with bounded waits.
 */
internal class DesktopShutdownHook private constructor(
    private val runtime: SphinxDesktopRuntime,
    private val logFile: Path = DesktopCrashDiagnostics.defaultLifecycleLogFile(),
    private val shutdownTimeout: Duration = Duration.ofSeconds(10),
) {
    private val closeInvoked = AtomicBoolean(false)
    private val shutdownErrors = AtomicReference<List<Throwable>>(emptyList())
    private val shutdownLatch = CountDownLatch(1)

    /**
     * Attempts to close the runtime. Returns true if this call performed the close,
     * false if close was already performed by another thread.
     */
    @Synchronized
    fun attemptClose(): Boolean {
        if (!closeInvoked.compareAndSet(false, true)) {
            return false // Already closed or closing
        }

        // Record shutdown start in lifecycle log
        DesktopCrashDiagnostics.recordShutdownStart(logFile = logFile)

        // Run close in a separate coroutine scope to avoid blocking shutdown hook thread
        val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        closeScope.launch {
            val errors = mutableListOf<Throwable>()
            try {
                runtime.close()
                DesktopCrashDiagnostics.recordShutdownComplete(logFile = logFile)
            } catch (error: Throwable) {
                errors += error
                DesktopCrashDiagnostics.recordShutdownFailure(error = error, logFile = logFile)
            } finally {
                shutdownErrors.set(errors.toList())
                shutdownLatch.countDown()
            }
        }

        return true
    }

    /**
     * Waits for shutdown to complete with a bounded timeout.
     * Returns the list of errors that occurred during shutdown (empty if successful).
     */
    fun awaitShutdown(): List<Throwable> {
        val completed = shutdownLatch.await(shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)
        if (!completed) {
            val timeoutError = IllegalStateException(
                "Shutdown hook timed out after ${shutdownTimeout.toSeconds()} seconds"
            )
            shutdownErrors.updateAndGet { it + timeoutError }
            DesktopCrashDiagnostics.recordShutdownFailure(error = timeoutError, logFile = logFile)
        }
        return shutdownErrors.get()
    }

    companion object {
        @Volatile private var instance: DesktopShutdownHook? = null

        /**
         * Registers the shutdown hook for the given runtime. Safe to call multiple times;
         * only the first call registers the hook.
         */
        fun register(runtime: SphinxDesktopRuntime): DesktopShutdownHook {
            return instance ?: synchronized(this) {
                instance ?: DesktopShutdownHook(runtime).also {
                    instance = it
                    Runtime.getRuntime().addShutdownHook(Thread(it::attemptClose, "Sphinx-ShutdownHook"))
                }
            }
        }

        /**
         * Registers the shutdown hook with a custom log file path (used by tests).
         */
        fun register(runtime: SphinxDesktopRuntime, logFile: Path): DesktopShutdownHook {
            return instance ?: synchronized(this) {
                instance ?: DesktopShutdownHook(runtime, logFile).also {
                    instance = it
                    Runtime.getRuntime().addShutdownHook(Thread(it::attemptClose, "Sphinx-ShutdownHook"))
                }
            }
        }

        /**
         * Gets the registered instance, if any.
         */
        fun getInstance(): DesktopShutdownHook? = instance
    }
}
