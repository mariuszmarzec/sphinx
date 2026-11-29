package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ConnectorHealthState
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SphinxDesktopRuntimeLifecycleTest {
    @Test
    fun `desktop runtime survives restart without replaying a persisted event and close is idempotent`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-desktop-runtime-lifecycle")
        val profileDirectory = appDirectory.resolve("slack-profile")
        val fixtureFile = appDirectory.resolve("mock-workspace.html")
        val processCallsFile = appDirectory.resolve("processor-calls.txt")
        val logFile = appDirectory.resolve("logs/slack-intake.jsonl")
        Files.writeString(fixtureFile, mockWorkspaceHtml())
        writeConfig(
            appDirectory = appDirectory,
            profileDirectory = profileDirectory,
            fixtureFile = fixtureFile,
            processCallsFile = processCallsFile,
        )

        val firstRuntime = SphinxDesktopRuntime.create(appDirectory)
        try {
            firstRuntime.start()
            firstRuntime.start() // repeated start must not create a second collector

            awaitCondition {
                firstRuntime.healthTracker.snapshot().lastCursorPersistedAt != null &&
                    firstRuntime.repository.getInboxItems().isNotEmpty()
            }

            val firstInbox = firstRuntime.repository.getInboxItems()
            assertEquals(1, firstInbox.size)
            assertEquals("1794852000.000100", firstInbox.single().message.id.value)
            assertTrue(Files.exists(processCallsFile), "The simulated downstream processor must be attempted once")
            assertEquals(listOf("attempt"), Files.readAllLines(processCallsFile))
            assertTrue(
                Files.readString(logFile).contains("TODO_UNAVAILABLE_FALLBACK_LOGGED"),
                "A failed downstream call must be recorded while the durable Inbox item remains",
            )
        } finally {
            firstRuntime.close()
            firstRuntime.close()
        }

        assertEquals(ConnectorHealthState.STOPPED, firstRuntime.healthTracker.snapshot().state)
        assertFailsWith<IllegalStateException>("A closed runtime must not restart") {
            firstRuntime.start()
        }

        val reopenedRepository = SqliteInboxRepository(appDirectory.resolve("inbox.db"))
        try {
            val afterShutdown = reopenedRepository.getInboxItems()
            assertEquals(1, afterShutdown.size)
            assertEquals("1794852000.000100", afterShutdown.single().message.id.value)
        } finally {
            reopenedRepository.close()
        }

        val secondRuntime = SphinxDesktopRuntime.create(appDirectory)
        try {
            secondRuntime.start()
            awaitCondition {
                secondRuntime.healthTracker.snapshot().lastSuccessfulScanAt != null
            }
            delay(150)

            val afterRestart = secondRuntime.repository.getInboxItems()
            assertEquals(1, afterRestart.size)
            assertEquals("1794852000.000100", afterRestart.single().message.id.value)
            assertEquals(
                listOf("attempt"),
                Files.readAllLines(processCallsFile),
                "A message already persisted and cursor-committed before shutdown must not be dispatched again",
            )
        } finally {
            secondRuntime.close()
        }

        assertEquals(ConnectorHealthState.STOPPED, secondRuntime.healthTracker.snapshot().state)
    }


    @Test
    fun `desktop runtime recovers across a cold JVM restart without redispatching a persisted event`() {
        val appDirectory = Files.createTempDirectory("sphinx-desktop-cold-restart")
        val profileDirectory = appDirectory.resolve("slack-profile")
        val fixtureFile = appDirectory.resolve("mock-workspace.html")
        val processCallsFile = appDirectory.resolve("processor-calls.txt")
        val cursorFile = appDirectory.resolve("slack-message-cursor.json")
        val logFile = appDirectory.resolve("logs/slack-intake.jsonl")
        Files.writeString(fixtureFile, mockWorkspaceHtml())
        writeConfig(
            appDirectory = appDirectory,
            profileDirectory = profileDirectory,
            fixtureFile = fixtureFile,
            processCallsFile = processCallsFile,
        )

        val first = runRuntimeChildProcess(appDirectory, "FIRST")
        assertEquals("FIRST", first.phase)
        assertEquals(1, first.inboxCount)
        assertEquals("1794852000.000100", first.messageId)
        assertEquals("CONNECTED", first.healthState)
        assertEquals(1, first.dispatchAttempts)
        assertTrue(Files.isRegularFile(cursorFile), "The first JVM must persist the watcher cursor")
        assertTrue(Files.readString(logFile).contains("TODO_UNAVAILABLE_FALLBACK_LOGGED"))

        val second = runRuntimeChildProcess(appDirectory, "SECOND")
        assertEquals("SECOND", second.phase)
        assertNotEquals(first.pid, second.pid, "The restart must run in a distinct OS process")
        assertEquals(1, second.inboxCount)
        assertEquals("1794852000.000100", second.messageId)
        assertEquals("CONNECTED", second.healthState)
        assertEquals(1, second.dispatchAttempts)
        assertEquals(
            first.cursorSha256,
            second.cursorSha256,
            "The second JVM must recover the existing cursor without changing or replaying it",
        )
        assertEquals(
            listOf("attempt"),
            Files.readAllLines(processCallsFile),
            "The failed downstream dispatch must not be repeated after the cold restart",
        )

        val reopenedRepository = SqliteInboxRepository(appDirectory.resolve("inbox.db"))
        try {
            runBlocking {
                val persistedItems = reopenedRepository.getInboxItems()
                assertEquals(1, persistedItems.size)
                assertEquals("1794852000.000100", persistedItems.single().message.id.value)
            }
        } finally {
            reopenedRepository.close()
        }
    }

    private data class RuntimeChildProcessResult(
        val phase: String,
        val pid: Long,
        val inboxCount: Int,
        val messageId: String,
        val healthState: String,
        val cursorSha256: String,
        val dispatchAttempts: Int,
    )

    private fun runRuntimeChildProcess(appDirectory: Path, phase: String): RuntimeChildProcessResult {
        val classpath = System.getProperty("sphinx.test.runtimeClasspath")
        assertTrue(!classpath.isNullOrBlank(), "Gradle must provide the complete desktop test runtime classpath")
        val javaName = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "java.exe" else "java"
        val javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName)
        assertTrue(Files.isRegularFile(javaExecutable), "The current JDK java executable must exist: $javaExecutable")

        val outputFile = appDirectory.resolve("child-$phase.log")
        val process = ProcessBuilder(
            javaExecutable.toString(),
            "-cp",
            classpath,
            "dev.mariusz.sphinx.desktop.SphinxDesktopRuntimeProcessProbe",
            appDirectory.toString(),
            phase,
        ).redirectErrorStream(true).redirectOutput(outputFile.toFile()).start()

        val completed = process.waitFor(60, TimeUnit.SECONDS)
        if (!completed) {
            val descendants = process.toHandle().descendants().use { it.toList() }
            process.destroyForcibly()
            descendants.forEach { it.destroyForcibly() }

            val processStopped = process.waitFor(5, TimeUnit.SECONDS)
            val descendantsDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (descendants.any { it.isAlive } && System.nanoTime() < descendantsDeadline) {
                Thread.sleep(10)
            }
            val liveDescendantPids = descendants.filter { it.isAlive }.map { it.pid() }
            assertTrue(
                processStopped && liveDescendantPids.isEmpty(),
                "Timed-out child JVM $phase did not terminate its process tree; " +
                    "parentStopped=$processStopped, liveDescendantPids=$liveDescendantPids",
            )
        }

        val outputSize = if (Files.isRegularFile(outputFile)) Files.size(outputFile) else 0L
        assertTrue(completed, "Child JVM $phase exceeded 60 seconds (log: $outputFile).")
        assertTrue(
            outputSize <= 64 * 1_024,
            "Child JVM $phase exceeded the 64 KiB output limit (size=$outputSize, log=$outputFile).",
        )
        val output = if (Files.isRegularFile(outputFile)) Files.readString(outputFile) else "<no child output>"
        assertEquals(0, process.exitValue(), "Child JVM $phase failed. Output: ${output.take(4_000)}")

        val markers = output.lineSequence()
            .filter { it.startsWith("SPHINX_") }
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }
            .toMap()
        fun marker(name: String): String =
            markers[name] ?: throw AssertionError("Missing $name marker from child JVM $phase. Output: ${output.take(4_000)}")

        val reportedPid = marker("SPHINX_PID").toLong()
        assertEquals(process.pid(), reportedPid, "The child-reported PID must match the OS process launched by the parent")

        return RuntimeChildProcessResult(
            phase = marker("SPHINX_PHASE"),
            pid = reportedPid,
            inboxCount = marker("SPHINX_INBOX_COUNT").toInt(),
            messageId = marker("SPHINX_MESSAGE_ID"),
            healthState = marker("SPHINX_HEALTH_STATE"),
            cursorSha256 = marker("SPHINX_CURSOR_SHA256"),
            dispatchAttempts = marker("SPHINX_DISPATCH_ATTEMPTS").toInt(),
        )
    }

    private suspend fun awaitCondition(condition: suspend () -> Boolean) {
        withTimeout(15_000) {
            while (!condition()) delay(25)
        }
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
                put("shellCommand", "printf 'attempt\\n' >> '$processCallsFile'; exit 1")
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
}
