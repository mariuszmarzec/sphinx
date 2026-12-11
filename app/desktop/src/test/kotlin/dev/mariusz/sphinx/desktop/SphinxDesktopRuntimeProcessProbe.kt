package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Test-only entry point launched by SphinxDesktopRuntimeLifecycleTest in a fresh JVM.
 * It deliberately uses the temporary fixture/config supplied by the parent process.
 */
object SphinxDesktopRuntimeProcessProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "Expected <app-directory> <FIRST|SECOND>" }
        val appDirectory = Path.of(args[0])
        val phase = args[1]
        require(phase == "FIRST" || phase == "SECOND") { "Unsupported process phase: $phase" }

        runBlocking {
            val runtime = SphinxDesktopRuntime.create(appDirectory)
            // Register shutdown hook so lifecycle logs are written on SIGTERM
            val logFile = appDirectory.resolve("logs/desktop-lifecycle.log")
            DesktopShutdownHook.register(runtime, logFile)
            try {
                runtime.start()
                withTimeout(20_000) {
                    while (true) {
                        val inboxItems = runtime.repository.getInboxItems()
                        val health = runtime.healthTracker.snapshot()
                        val cursorFile = appDirectory.resolve("slack-message-cursor.json")
                        val callsFile = appDirectory.resolve("processor-calls.txt")
                        val cursorReady = Files.isRegularFile(cursorFile) && Files.size(cursorFile) > 0
                        val dispatchReady = Files.isRegularFile(callsFile) &&
                            Files.readAllLines(callsFile) == listOf("attempt")
                        val runtimeReady = when (phase) {
                            "FIRST" -> health.lastCursorPersistedAt != null &&
                                health.state == ConnectorHealthState.CONNECTED
                            "SECOND" -> health.lastSuccessfulScanAt != null &&
                                health.state == ConnectorHealthState.CONNECTED
                            else -> false
                        }
                        if (runtimeReady && inboxItems.size == 1 && cursorReady && dispatchReady) break
                        delay(25)
                    }
                }

                val inboxItems = runtime.repository.getInboxItems()
                check(inboxItems.size == 1) { "Expected one durable Inbox item, got ${inboxItems.size}" }
                val messageId = inboxItems.single().message.id.value
                check(messageId == "1794852000.000100") { "Unexpected message ID after $phase: $messageId" }

                val cursorFile = appDirectory.resolve("slack-message-cursor.json")
                val cursorBytes = Files.readAllBytes(cursorFile)
                check(cursorBytes.isNotEmpty()) { "The watcher cursor is empty after $phase" }
                val cursorSha256 = MessageDigest.getInstance("SHA-256")
                    .digest(cursorBytes)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

                val dispatchAttempts = Files.readAllLines(appDirectory.resolve("processor-calls.txt"))
                check(dispatchAttempts == listOf("attempt")) {
                    "Expected one local downstream attempt across both JVMs, got ${dispatchAttempts.size}"
                }

                println("SPHINX_PHASE=$phase")
                println("SPHINX_PID=${ProcessHandle.current().pid()}")
                println("SPHINX_INBOX_COUNT=${inboxItems.size}")
                println("SPHINX_MESSAGE_ID=$messageId")
                println("SPHINX_HEALTH_STATE=${runtime.healthTracker.snapshot().state.name}")
                println("SPHINX_CURSOR_SHA256=$cursorSha256")
                println("SPHINX_DISPATCH_ATTEMPTS=${dispatchAttempts.size}")
            } finally {
                // Shutdown hook will handle close on JVM termination.
                // Here we just ensure we don't leave coroutines running if the probe exits normally.
                val hook = DesktopShutdownHook.getInstance()
                if (hook != null) {
                    hook.getShutdownErrors()
                }
            }
        }
    }
}
