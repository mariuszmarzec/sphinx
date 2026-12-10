package dev.mariusz.sphinx.desktop

import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * Test-only entry point for shutdown hook regression test.
 * Starts the runtime, registers shutdown hook, and waits indefinitely
 * until the JVM receives SIGTERM/SIGINT (triggering the shutdown hook).
 */
object SphinxDesktopShutdownHookProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 1) { "Expected <app-directory>" }
        val appDirectory = Path.of(args[0])

        runBlocking {
            val runtime = SphinxDesktopRuntime.create(appDirectory)
            val logFile = appDirectory.resolve("logs/desktop-lifecycle.log")
            val hook = DesktopShutdownHook.register(runtime, logFile)

            // Signal readiness by writing RUNTIME_STARTED marker to lifecycle log
            DesktopCrashDiagnostics.appendLifecycleEvent(
                logFile = logFile,
                event = "RUNTIME_STARTED",
                threadName = Thread.currentThread().name,
            )

            runtime.start()

            // Keep the JVM alive until shutdown hook is triggered.
            // The shutdown hook runs synchronously and records SHUTDOWN_START/COMPLETE.
            // This main thread just blocks until the process is terminated.
            Thread.currentThread().join()
        }
    }
}