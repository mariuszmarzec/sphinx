package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthState
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/**
 * Child JVM entry point for the cross-JVM cold-restart test.
 *
 * Modes:
 *   persist --app-dir <path>  : Start runtime, collect one item, persist cursor, exit cleanly.
 *   verify  --app-dir <path>  : Start fresh runtime, verify recovery, no duplicate dispatch, health becomes healthy.
 *
 * Exit codes:
 *   0  success
 *   1  argument parsing error
 *   2  runtime start/operation failure
 *   3  verification failure
 */
object SphinxDesktopRuntimeCrossJvmChildMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val parsed = parseArgs(args) ?: run {
            System.err.println("Usage: SphinxDesktopRuntimeCrossJvmChildMain <persist|verify> --app-dir <path>")
            System.exit(1)
            return
        }

        val mode = parsed.mode
        val appDir = parsed.appDir
        val exitCode = runBlocking {
            when (mode) {
                "persist" -> runPersistMode(appDir)
                "verify" -> runVerifyMode(appDir)
                else -> {
                    System.err.println("Unknown mode: $mode")
                    1
                }
            }
        }
        System.exit(exitCode)
    }

    private data class ParsedArgs(val mode: String, val appDir: Path)

    private fun parseArgs(args: Array<String>): ParsedArgs? {
        if (args.size < 3) return null
        val mode = args[0]
        if (args[1] != "--app-dir") return null
        val appDir = Path.of(args[2])
        return ParsedArgs(mode, appDir)
    }

    private suspend fun runPersistMode(appDir: Path): Int {
        val runtime = SphinxDesktopRuntime.create(appDir)
        try {
            runtime.start()
            // Wait for the cursor to be persisted and at least one inbox item to exist
            awaitCondition {
                runtime.healthTracker.snapshot().lastCursorPersistedAt != null &&
                    runtime.repository.getInboxItems().isNotEmpty()
            }
            // Verify exactly one inbox item was persisted
            val inbox = runtime.repository.getInboxItems()
            if (inbox.size != 1) {
                System.err.println("Persist mode: expected 1 inbox item, got ${inbox.size}")
                return 3
            }
            if (inbox.single().message.id.value != "1794852000.000100") {
                System.err.println("Persist mode: unexpected message id ${inbox.single().message.id.value}")
                return 3
            }
            // Verify the downstream processor was attempted once (non-zero exit recorded)
            val processCallsFile = appDir.resolve("processor-calls.txt")
            if (Files.notExists(processCallsFile)) {
                System.err.println("Persist mode: processor-calls.txt not found")
                return 3
            }
            val lines = Files.readString(processCallsFile).lines().filter { it.isNotBlank() }
            if (lines != listOf("attempt")) {
                System.err.println("Persist mode: unexpected processor calls: $lines")
                return 3
            }
            // Output structured results for parent test to parse
            println("PHASE1_INBOX_COUNT:1")
            println("PHASE1_CURSOR_COMMITTED:true")
            println("PHASE1_PROCESSOR_ATTEMPTS:1")
            println("PHASE1_PID:${ProcessHandle.current().pid()}")
            return 0
        } catch (error: Throwable) {
            System.err.println("Persist mode failed: ${error.message}")
            error.printStackTrace(System.err)
            return 2
        } finally {
            runtime.close()
        }
    }

    private suspend fun runVerifyMode(appDir: Path): Int {
        val runtime = SphinxDesktopRuntime.create(appDir)
        try {
            runtime.start()
            // Wait for a successful scan (health becomes healthy)
            awaitCondition {
                runtime.healthTracker.snapshot().lastSuccessfulScanAt != null
            }
            // Small delay to allow any potential duplicate dispatch to occur
            kotlinx.coroutines.delay(200)

            // Verify exactly one inbox item (no duplicate)
            val inbox = runtime.repository.getInboxItems()
            if (inbox.size != 1) {
                System.err.println("Verify mode: expected 1 inbox item, got ${inbox.size}")
                return 3
            }
            if (inbox.single().message.id.value != "1794852000.000100") {
                System.err.println("Verify mode: unexpected message id ${inbox.single().message.id.value}")
                return 3
            }

            // Verify the downstream processor was NOT attempted again (still only one attempt)
            val processCallsFile = appDir.resolve("processor-calls.txt")
            if (Files.notExists(processCallsFile)) {
                System.err.println("Verify mode: processor-calls.txt not found")
                return 3
            }
            val lines = Files.readString(processCallsFile).lines().filter { it.isNotBlank() }
            if (lines != listOf("attempt")) {
                System.err.println("Verify mode: unexpected processor calls (expected single 'attempt'): $lines")
                return 3
            }

            // Verify health is healthy after successful scan
            val health = runtime.healthTracker.snapshot()
            if (health.state != ConnectorHealthState.CONNECTED) {
                System.err.println("Verify mode: expected CONNECTED state, got ${health.state}")
                return 3
            }

            // Output structured results for parent test to parse
            println("PHASE2_INBOX_COUNT:1")
            println("PHASE2_CURSOR_RECOVERED:true")
            println("PHASE2_PROCESSOR_ATTEMPTS:1")
            println("PHASE2_HEALTH_HEALTHY:true")
            println("PHASE2_PID:${ProcessHandle.current().pid()}")

            return 0
        } catch (error: Throwable) {
            System.err.println("Verify mode failed: ${error.message}")
            error.printStackTrace(System.err)
            return 2
        } finally {
            runtime.close()
        }
    }

    private suspend fun awaitCondition(condition: suspend () -> Boolean) {
        kotlinx.coroutines.withTimeout(30_000) {
            while (!condition()) kotlinx.coroutines.delay(50)
        }
    }
}