package dev.mariusz.sphinx.desktop

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persists uncaught desktop/runtime failures locally before delegating to the JVM handler.
 *
 * The report contains the exception stack only. It never captures Slack DOM, message
 * contents, browser storage, cookies, MCP tokens or application configuration values.
 */
internal object DesktopCrashDiagnostics {
    private const val MAX_STACK_TRACE_CHARS = 64 * 1024
    private val installed = AtomicBoolean(false)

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
            logFile = SphinxDesktopRuntime.defaultAppDataDirectory()
                .resolve("logs")
                .resolve("desktop-lifecycle.log"),
            event = event,
            threadName = Thread.currentThread().name,
        )
    }

    internal fun appendLifecycleEvent(
        logFile: Path,
        event: String,
        threadName: String,
        occurredAt: Instant = Instant.now(),
    ): Path {
        require(event.matches(Regex("^[A-Z0-9_]{1,48}$"))) { "Lifecycle event must be a stable code" }
        val record = buildString {
            appendLine("occurredAt=$occurredAt")
            appendLine("event=$event")
            appendLine("thread=$threadName")
            appendLine("processId=${ProcessHandle.current().pid()}")
            appendLine("javaVersion=${System.getProperty("java.version").orEmpty()}")
            appendLine()
        }
        Files.createDirectories(logFile.parent)
        Files.writeString(
            logFile,
            record,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        )
        return logFile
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
