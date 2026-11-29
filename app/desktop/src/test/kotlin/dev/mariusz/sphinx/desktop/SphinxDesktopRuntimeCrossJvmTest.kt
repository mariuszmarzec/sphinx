package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Comparator

/**
 * Deterministic two-process JVM cold-restart regression test.
 *
 * Verifies that the desktop runtime correctly persists and recovers Inbox items
 * and watcher cursors across a real JVM process boundary (not just same-JVM restart).
 *
 * Scenario:
 * 1. Parent creates temporary app directory with mock Slack fixture/config.
 * 2. Child process A (persist mode) starts runtime, collects one item, persists cursor, exits cleanly.
 * 3. Child process B (verify mode) starts fresh runtime with same app directory,
 *    verifies recovery, no duplicate dispatch, health becomes healthy after successful scan.
 * 4. Parent asserts both children exited successfully, have distinct PIDs, produce
 *    parseable bounded output, and share exactly one durable Inbox record / one downstream attempt.
 */
class SphinxDesktopRuntimeCrossJvmTest {

    @Test
    fun `desktop runtime recovers inbox and cursor across real JVM process restart`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-cross-jvm-test")
        val profileDirectory = appDirectory.resolve("slack-profile")
        val fixtureFile = appDirectory.resolve("mock-workspace.html")
        val processCallsFile = appDirectory.resolve("processor-calls.txt")
        val logFile = appDirectory.resolve("logs/slack-intake.jsonl")

        try {
            // Set up test fixture and config (same as SphinxDesktopRuntimeLifecycleTest)
            Files.writeString(fixtureFile, mockWorkspaceHtml())
            writeConfig(
                appDirectory = appDirectory,
                profileDirectory = profileDirectory,
                fixtureFile = fixtureFile,
                processCallsFile = processCallsFile,
            )

            // Get the test classpath for launching child JVMs
            val classpath = buildTestClasspath()

            // --- Child Process A: Persist mode ---
            val childAResult = launchChildJvm(
                mode = "persist",
                appDir = appDirectory,
                classpath = classpath,
                timeout = Duration.ofSeconds(60),
            )

            assertTrue(childAResult.exitCode == 0, "Child A (persist) must exit with code 0, got ${childAResult.exitCode}. Output: ${childAResult.output}")
            assertTrue(childAResult.pid > 0, "Child A must have a valid PID")
            println("Child A (persist) PID: ${childAResult.pid}, exit code: ${childAResult.exitCode}")

            // --- Child Process B: Verify mode ---
            val childBResult = launchChildJvm(
                mode = "verify",
                appDir = appDirectory,
                classpath = classpath,
                timeout = Duration.ofSeconds(60),
            )

            assertTrue(childBResult.exitCode == 0, "Child B (verify) must exit with code 0, got ${childBResult.exitCode}. Output: ${childBResult.output}")
            assertTrue(childBResult.pid > 0, "Child B must have a valid PID")
            println("Child B (verify) PID: ${childBResult.pid}, exit code: ${childBResult.exitCode}")

            // --- Parent assertions ---
            // Distinct PIDs prove separate OS processes
            assertTrue(childAResult.pid != childBResult.pid, "Child A and Child B must have distinct PIDs (${childAResult.pid} vs ${childBResult.pid})")

            // Verify exactly one durable Inbox record exists
            val repository = SqliteInboxRepository(appDirectory.resolve("inbox.db"))
            try {
                val inboxItems = repository.getInboxItems()
                assertEquals(1, inboxItems.size, "Exactly one Inbox item must exist after both processes")
                assertEquals("1794852000.000100", inboxItems.single().message.id.value)
            } finally {
                repository.close()
            }

            // Verify exactly one downstream attempt recorded across both processes
            val processorCalls = Files.readString(processCallsFile).lines().filter { it.isNotBlank() }.toList()
            assertEquals(listOf("attempt"), processorCalls, "Exactly one downstream attempt must be recorded across both JVM processes")

        } finally {
            // Cleanup temp directory
            deleteRecursively(appDirectory)
        }
    }

    private data class ChildResult(
        val pid: Long,
        val exitCode: Int,
        val output: String,
    )

    private fun launchChildJvm(
        mode: String,
        appDir: Path,
        classpath: String,
        timeout: Duration,
    ): ChildResult {
        val javaHome = System.getProperty("java.home")
        val javaExecutable = Path.of(javaHome, "bin", "java").toString()

        val mainClass = "dev.mariusz.sphinx.desktop.SphinxDesktopRuntimeCrossJvmChildMain"

        val command = listOf(
            javaExecutable,
            "-cp", classpath,
            mainClass,
            mode,
            "--app-dir", appDir.toString(),
        )

        val processBuilder = ProcessBuilder(command)
        processBuilder.redirectErrorStream(true)
        val process = processBuilder.start()

        val pid = process.pid()
        val outputBuilder = StringBuilder()

        // Read output with timeout
        val readerThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        outputBuilder.append(line).append('\n')
                        // Bound output to prevent memory issues
                        if (outputBuilder.length > 100_000) {
                            outputBuilder.append("... [OUTPUT TRUNCATED]")
                            break
                        }
                    }
                }
            } catch (_: Exception) {
                // Ignore read errors; process exit code will capture failure
            }
        }
        readerThread.start()

        val completed = process.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!completed) {
            // Timeout: destroy the process and its descendants
            destroyProcessTree(process)
            readerThread.join(5000)
            return ChildResult(
                pid = pid,
                exitCode = -1,
                output = outputBuilder.toString() + "\n[TIMEOUT: process destroyed after ${timeout.toSeconds()}s]",
            )
        }

        readerThread.join(5000)
        return ChildResult(
            pid = pid,
            exitCode = process.exitValue(),
            output = outputBuilder.toString(),
        )
    }

    private fun destroyProcessTree(process: Process) {
        try {
            // Try to destroy the process and its children
            process.destroyForcibly()
            // On Linux, we can also try to kill the process group
            // but destroyForcibly() should handle descendants in modern JDKs
        } catch (_: Exception) {
            // Best effort
        }
    }

    private fun buildTestClasspath(): String {
        // The test classpath is available via the java.class.path system property
        // when running under Gradle. This includes all test dependencies and classes.
        val classpath = System.getProperty("java.class.path")
        if (classpath.isNullOrBlank()) {
            fail("java.class.path is empty; cannot launch child JVM")
        }
        return classpath
    }

    private fun writeConfig(
        appDirectory: Path,
        profileDirectory: Path,
        fixtureFile: Path,
        processCallsFile: Path,
    ) {
        val root = buildJsonObject {
            put("slack", buildJsonObject {
                put("workspaceName", "Sphinx Runtime Fixture")
                put("workspaceUrl", "https://runtime.mock/client/T-RUNTIME")
                put("currentUserId", "U-MARIUSZ")
                put("profileDirectory", profileDirectory.toString())
                put("mockFixturePath", fixtureFile.toString())
                put("emitExistingMessagesOnFirstScan", true)
                put("pollIntervalMillis", 5_000)
                put("maxConversationsPerCycle", 5)
                put("maxMessagesPerConversation", 20)
                put("headless", true)
                put("selectors", buildJsonObject {
                    put("conversationItems", "[data-sphinx='conversation']")
                    put("conversationIdAttribute", "data-channel-id")
                    put("conversationKindAttribute", "data-channel-kind")
                    put("conversationTitle", "[data-sphinx='conversation-title']")
                    put("messageContainers", "[data-sphinx='message']")
                    put("messageIdAttribute", "data-message-id")
                    put("messageConversationIdAttribute", "data-conversation-id")
                    put("messageText", "[data-sphinx='message-text']")
                    put("senderName", "[data-sphinx='sender-name']")
                    put("senderIdSelector", "[data-sphinx='sender']")
                    put("senderIdAttribute", "data-user-id")
                    put("timestampSelector", "[data-sphinx='timestamp']")
                    put("timestampAttribute", "datetime")
                    put("mentionTargetSelector", "[data-sphinx='mention']")
                    put("mentionTargetAttribute", "data-user-id")
                })
            })
            put("manul", buildJsonObject {
                // A local shell command records attempted dispatch and exits non-zero.
                // It deliberately does not invoke Manul, Todo MCP or any external service.
                put("shellExecutable", "/bin/bash")
                put("shellCommand", "printf 'attempt\\n' >> '${processCallsFile.toString()}'; exit 1")
            })
            put("mcp", buildJsonObject {
                put("enabled", false)
            })
        }
        Files.writeString(appDirectory.resolve("sphinx.json"), root.toString())
    }

    private fun mockWorkspaceHtml(): String = """
        <!doctype html>
        <html lang="en">
        <head><meta charset="utf-8"><title>Runtime fixture</title></head>
        <body>
          <nav>
            <a data-sphinx="conversation" data-channel-id="C-RUNTIME"
               data-channel-kind="channel" href="/client/T-RUNTIME/C-RUNTIME">#runtime</a>
          </nav>
          <h2 data-sphinx="conversation-title">#runtime</h2>
          <section>
            <article data-sphinx="message" data-conversation-id="C-RUNTIME"
                     data-message-id="1794852000.000100">
              <div data-sphinx="sender" data-user-id="U-TESTER">
                <span data-sphinx="sender-name">Sphinx Tester</span>
              </div>
              <time data-sphinx="timestamp" datetime="2026-11-20T12:00:00Z"></time>
              <div data-sphinx="message-text">Could you review the runtime recovery test?</div>
              <span data-sphinx="mention" data-user-id="U-MARIUSZ">@Mariusz</span>
            </article>
          </section>
        </body>
        </html>
    """.trimIndent()

    private fun deleteRecursively(path: Path) {
        if (Files.exists(path)) {
            Files.walk(path)
                .sorted(Comparator.reverseOrder())
                .forEach { p -> try { Files.delete(p) } catch (_: Exception) {} }
        }
    }
}