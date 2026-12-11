package dev.mariusz.sphinx.desktop

import com.sun.management.HotSpotDiagnosticMXBean
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.lang.management.ManagementFactory
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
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
    private val runStateStore by lazy {
        DesktopRunStateStore(
            SphinxDesktopRuntime.defaultAppDataDirectory()
                .resolve("logs")
                .resolve("desktop-run-state.properties"),
        )
    }
    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "Sphinx-RunHeartbeat").apply { isDaemon = true }
    }

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val previousRun = runCatching {
            val logsDirectory = SphinxDesktopRuntime.defaultAppDataDirectory().resolve("logs")
            Files.createDirectories(logsDirectory.resolve("heap-dumps"))
            runStateStore.beginRun(
                runId = sessionUuid,
                processId = ProcessHandle.current().pid(),
                appVersion = System.getProperty("sphinx.app.version")
                    ?: DesktopCrashDiagnostics::class.java.getPackage()?.implementationVersion
                    ?: "dev",
                buildCommit = defaultBuildCommit,
            )
        }.onFailure { error ->
            System.err.println("Sphinx could not persist its run marker: ${error.message}")
        }.getOrNull()
        runCatching { configureRuntimeHeapDumpPath() }
            .onFailure { error ->
                System.err.println("Sphinx could not configure the runtime heap-dump path: ${error::class.java.name}")
            }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                appendLifecycleEvent(
                    logFile = defaultLifecycleLogFile(),
                    event = "UNCAUGHT_EXCEPTION",
                    threadName = thread.name,
                    sessionId = sessionUuid,
                    parentPid = defaultParentPid,
                    buildCommit = defaultBuildCommit,
                    component = "SPHINX_DESKTOP",
                    errorDetail = "exceptionType=${error::class.java.name}",
                )
                runStateStore.recordEvent("UNCAUGHT_EXCEPTION")
            }.onFailure { loggingError ->
                error.addSuppressed(loggingError)
            }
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
            previousRun?.let(::recordPreviousRunAssessment)
            val path = recordLifecycleEvent("MAIN_ENTERED")
            heartbeatExecutor.scheduleAtFixedRate(
                { runCatching { runStateStore.heartbeat() }.onFailure { logToStderr("heartbeat", it) } },
                30,
                30,
                TimeUnit.SECONDS,
            )
            System.err.println("Sphinx lifecycle diagnostics enabled: $path")
        }.onFailure { loggingError ->
            System.err.println("Sphinx could not write startup diagnostics: ${loggingError.message}")
        }
    }

    private fun recordPreviousRunAssessment(previousRun: PreviousDesktopRun) {
        val event = when (previousRun.kind) {
            PreviousDesktopRunKind.NONE -> "NO_PREVIOUS_RUN_MARKER"
            PreviousDesktopRunKind.CLEAN -> "PREVIOUS_RUN_CLEAN_SHUTDOWN"
            PreviousDesktopRunKind.STILL_RUNNING -> "PREVIOUS_RUN_STILL_ACTIVE"
            PreviousDesktopRunKind.UNCLEAN -> "PREVIOUS_RUN_DID_NOT_SHUT_DOWN_CLEANLY"
        }
        val previousState = previousRun.state
        if (previousState != null && previousRun.kind == PreviousDesktopRunKind.UNCLEAN) {
            recoverPreviousHotSpotErrorLog(previousState.processId)
        }
        val detail = previousState?.let {
            "previousStatus=${it.status}; previousPid=${it.processId}; " +
                "previousLastEvent=${it.lastEvent}; previousLastEventAt=${it.lastEventAt}; " +
                "previousHeartbeatAt=${it.heartbeatAt}"
        }
        appendLifecycleEvent(
            logFile = defaultLifecycleLogFile(),
            event = event,
            threadName = Thread.currentThread().name,
            sessionId = sessionUuid,
            parentPid = defaultParentPid,
            buildCommit = defaultBuildCommit,
            errorDetail = detail,
        )
        runStateStore.recordEvent(event)
    }

    /**
     * HeapDumpPath and HeapDumpOnOutOfMemoryError are manageable HotSpot options.
     * Configure their destination after resolving the runtime user's app-data folder;
     * this avoids baking the build machine's home directory into a packaged launcher.
     */
    private fun configureRuntimeHeapDumpPath() {
        val bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
            ?: throw IllegalStateException("HotSpot diagnostic management bean is unavailable")
        val heapDumpDirectory = SphinxDesktopRuntime.defaultAppDataDirectory()
            .resolve("logs")
            .resolve("heap-dumps")
        Files.createDirectories(heapDumpDirectory)
        heapDumpDirectory.toFile().listFiles { file ->
            file.isFile && file.name.matches(Regex("^java_pid\\d+\\.hprof$"))
        }?.sortedByDescending { it.lastModified() }
            ?.drop(2)
            ?.forEach { oldDump -> runCatching { Files.deleteIfExists(oldDump.toPath()) } }

        val dumpOnOom = bean.getVMOption("HeapDumpOnOutOfMemoryError")
        if (dumpOnOom.isWriteable && !dumpOnOom.value.equals("true", ignoreCase = true)) {
            bean.setVMOption("HeapDumpOnOutOfMemoryError", "true")
        }
        val dumpPath = bean.getVMOption("HeapDumpPath")
        if (!dumpPath.isWriteable) {
            recordLifecycleEvent("HEAP_DUMP_PATH_NOT_WRITABLE")
            return
        }
        bean.setVMOption("HeapDumpPath", heapDumpDirectory.toAbsolutePath().toString())
        recordLifecycleEvent("HEAP_DUMP_PATH_CONFIGURED")
    }

    /**
     * A packaged launcher cannot reliably bake an absolute user-data path into
     * ErrorFile because it is built on another machine. It uses a relative
     * hs_err_pid%p.log path; HotSpot falls back to java.io.tmpdir if cwd is not
     * writable. Recover the exact prior PID's report on the next launch.
     */
    private fun recoverPreviousHotSpotErrorLog(previousPid: Long) {
        if (previousPid <= 0L) return
        val name = "hs_err_pid$previousPid.log"
        val target = SphinxDesktopRuntime.defaultAppDataDirectory().resolve("logs").resolve(name)
        if (Files.isRegularFile(target)) return
        val candidates = listOf(
            Path.of(System.getProperty("user.dir")).resolve(name),
            Path.of(System.getProperty("java.io.tmpdir")).resolve(name),
        ).distinct()
        val source = candidates.firstOrNull { candidate ->
            candidate.toAbsolutePath().normalize() != target.toAbsolutePath().normalize() &&
                Files.isRegularFile(candidate)
        } ?: return
        runCatching {
            Files.createDirectories(target.parent)
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
            appendLifecycleEvent(
                logFile = defaultLifecycleLogFile(),
                event = "PREVIOUS_JVM_FATAL_LOG_RECOVERED",
                threadName = Thread.currentThread().name,
                sessionId = sessionUuid,
                parentPid = defaultParentPid,
                buildCommit = defaultBuildCommit,
                errorDetail = if (source.toAbsolutePath().normalize() == candidates.first().toAbsolutePath().normalize()) {
                    "source=WORKING_DIRECTORY"
                } else {
                    "source=OS_TEMP_DIRECTORY"
                },
            )
        }.onFailure { logToStderr("recover previous JVM fatal log", it) }
    }

    private fun logToStderr(operation: String, error: Throwable) {
        System.err.println("Sphinx diagnostics failure during $operation: ${error::class.java.name}")
    }

    internal fun recordBackgroundFailure(component: String, operation: String, error: Throwable) {
        require(component.matches(Regex("^[A-Z0-9_]{1,48}$")))
        require(operation.matches(Regex("^[A-Z0-9_]{1,48}$")))
        runCatching {
            val path = appendLifecycleEvent(
                logFile = defaultLifecycleLogFile(),
                event = "BACKGROUND_FAILURE",
                threadName = Thread.currentThread().name,
                sessionId = sessionUuid,
                parentPid = defaultParentPid,
                buildCommit = defaultBuildCommit,
                component = component,
                errorDetail = "operation=$operation; exceptionType=${error::class.java.name}",
            )
            runCatching { runStateStore.recordEvent("BACKGROUND_FAILURE") }
            appendCrashReport(
                logFile = SphinxDesktopRuntime.defaultAppDataDirectory()
                    .resolve("logs")
                    .resolve("desktop-crash.log"),
                threadName = Thread.currentThread().name,
                error = error,
            )
            System.err.println("Sphinx background failure recorded in: $path")
        }.onFailure { loggingError ->
            System.err.println(
                "Sphinx could not persist background failure (${error::class.java.name}); " +
                    "diagnostic writer failed with ${loggingError::class.java.name}",
            )
            error.printStackTrace(System.err)
        }
    }

    internal fun recordMainReturnedCleanly() {
        // Once a runtime exists, its shutdown hook owns the final CLEAN_SHUTDOWN
        // marker so a failed resource close cannot be reported as a clean exit.
        if (DesktopShutdownHook.getInstance() != null) return
        runCatching {
            recordLifecycleEvent("PROCESS_EXITED_CLEANLY")
            heartbeatExecutor.shutdownNow()
            runStateStore.markCleanShutdown("PROCESS_EXITED_CLEANLY")
        }.onFailure { logToStderr("clean process exit", it) }
    }

    internal fun recordLifecycleEvent(event: String): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        val path = appendLifecycleEvent(
            logFile = defaultLifecycleLogFile(),
            event = event,
            threadName = Thread.currentThread().name,
            sessionId = sessionUuid,
            parentPid = defaultParentPid,
            buildCommit = defaultBuildCommit,
        )
        runCatching { runStateStore.recordEvent(event) }
            .onFailure { logToStderr("run-state update", it) }
        return path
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
    ): Path {
        val path = appendShutdownEvent(
            "SHUTDOWN_FAILURE",
            sessionId = sessionId,
            logFile = logFile,
            errorDetail = error.toString(),
        )
        if (logFile.toAbsolutePath().normalize() == defaultLifecycleLogFile().toAbsolutePath().normalize()) {
            runCatching {
                appendCrashReport(
                    logFile = SphinxDesktopRuntime.defaultAppDataDirectory()
                        .resolve("logs")
                        .resolve("desktop-crash.log"),
                    threadName = Thread.currentThread().name,
                    error = error,
                )
            }.onFailure { logToStderr("shutdown failure report", it) }
        }
        return path
    }

    private fun appendShutdownEvent(
        event: String,
        sessionId: UUID,
        logFile: Path,
        errorDetail: String? = null,
    ): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        val path = appendLifecycleEvent(
            logFile = logFile,
            event = event,
            threadName = Thread.currentThread().name,
            sessionId = sessionId,
            parentPid = defaultParentPid,
            buildCommit = defaultBuildCommit,
            errorDetail = errorDetail,
        )
        if (logFile.toAbsolutePath().normalize() == defaultLifecycleLogFile().toAbsolutePath().normalize()) {
            runCatching {
                if (event == "SHUTDOWN_COMPLETE") {
                    heartbeatExecutor.shutdownNow()
                    runStateStore.markCleanShutdown()
                } else {
                    runStateStore.recordEvent(event)
                }
            }.onFailure { logToStderr("shutdown run-state update", it) }
        }
        return path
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
        component: String = "SPHINX_DESKTOP",
    ): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        require(component.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle component must be a stable code" }
        val level = when {
            event.contains("FAILURE") || event.contains("ERROR") ||
                event.contains("EXCEPTION") || event.contains("CRASH") -> "ERROR"
            event.startsWith("PREVIOUS_RUN_DID_NOT") -> "WARN"
            else -> "INFO"
        }
        val record = buildString {
            appendLine("occurredAt=$occurredAt")
            appendLine("level=$level")
            appendLine("component=$component")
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
            FileChannel.open(
                logFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
            ).use { channel ->
                val bytes = ByteBuffer.wrap(redactSensitiveDiagnostics(record).toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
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
            appendLine("processId=${ProcessHandle.current().pid()}")
            appendLine("sessionId=$sessionUuid")
            appendLine("buildCommit=$defaultBuildCommit")
            appendLine("appVersion=${System.getProperty("sphinx.app.version") ?: "unknown"}")
            appendLine("level=FATAL")
            appendLine("component=SPHINX_DESKTOP")
            appendLine("javaVersion=${System.getProperty("java.version").orEmpty()}")
            appendLine("os=${System.getProperty("os.name").orEmpty()} ${System.getProperty("os.version").orEmpty()}")
            appendLine("skikoRenderApi=${System.getProperty("skiko.renderApi").orEmpty()}")
            appendLine(stackTrace.take(MAX_STACK_TRACE_CHARS))
            if (stackTrace.length > MAX_STACK_TRACE_CHARS) appendLine("[stack trace truncated]")
            appendLine()
        }
        Files.createDirectories(logFile.parent)
        FileChannel.open(
            logFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        ).use { channel ->
            val bytes = ByteBuffer.wrap(redactSensitiveDiagnostics(report).toByteArray(Charsets.UTF_8))
            while (bytes.hasRemaining()) channel.write(bytes)
            channel.force(true)
        }
        rotateIfNeeded(logFile, DEFAULT_ROTATION_SIZE_BYTES, DEFAULT_MAX_RETAINED_FILES)
        return logFile
    }

    /**
     * Best-effort redaction for credentials that may accidentally appear in a
     * lower-level exception message. Stack frames and exception types remain intact.
     */
    private fun redactSensitiveDiagnostics(value: String): String {
        var safe = value
        val credentialPattern = Regex(
            "(?i)(authorization|proxy-authorization|cookie|set-cookie|access[_-]?token|refresh[_-]?token|password|secret)(\\s*[:=]\\s*)[^\\s,;]+",
        )
        safe = credentialPattern.replace(safe) { match ->
            match.groupValues[1] + match.groupValues[2] + "[REDACTED]"
        }
        val urlUserInfo = Regex("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@")
        safe = urlUserInfo.replace(safe, "$1[REDACTED]@")
        val querySecret = Regex("(?i)([?&](?:token|access_token|refresh_token|key|secret|password)=)[^&\\s]+")
        safe = querySecret.replace(safe, "$1[REDACTED]")
        return safe
    }
}

/**
 * Shutdown hook that ensures SphinxDesktopRuntime.close() is called exactly once
 * during JVM shutdown, regardless of whether shutdown is triggered by:
 * - Compose Window.onCloseRequest (normal exit)
 * - SIGTERM / SIGINT (process termination)
 * - Uncaught exception (crash)
 *
 * Uses AtomicBoolean for idempotency and aggregates cleanup errors.
 * The close is performed synchronously in the shutdown hook thread to ensure
 * the JVM waits for completion before exiting.
 */
internal class DesktopShutdownHook private constructor(
    private val runtime: SphinxDesktopRuntime,
    private val logFile: Path = DesktopCrashDiagnostics.defaultLifecycleLogFile(),
) {
    private val closeInvoked = AtomicBoolean(false)
    private val shutdownErrors = AtomicReference<List<Throwable>>(emptyList())

    /**
     * Attempts to close the runtime. Returns true if this call performed the close,
     * false if close was already performed by another thread.
     * Performs close synchronously to ensure JVM waits for completion.
     */
    @Synchronized
    fun attemptClose(): Boolean {
        if (!closeInvoked.compareAndSet(false, true)) {
            return false // Already closed or closing
        }

        // Record shutdown start in lifecycle log
        DesktopCrashDiagnostics.recordShutdownStart(logFile = logFile)

        // Perform close synchronously in the shutdown hook thread.
        // This ensures the JVM waits for this hook to complete before exiting.
        val errors = mutableListOf<Throwable>()
        try {
            runtime.close()
            DesktopCrashDiagnostics.recordShutdownComplete(logFile = logFile)
        } catch (error: Throwable) {
            errors += error
            DesktopCrashDiagnostics.recordShutdownFailure(error = error, logFile = logFile)
        } finally {
            shutdownErrors.set(errors.toList())
        }

        return true
    }

    /**
     * Returns the list of errors that occurred during shutdown (empty if successful).
     * Used by test probe to verify shutdown outcome.
     */
    fun getShutdownErrors(): List<Throwable> = shutdownErrors.get()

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
