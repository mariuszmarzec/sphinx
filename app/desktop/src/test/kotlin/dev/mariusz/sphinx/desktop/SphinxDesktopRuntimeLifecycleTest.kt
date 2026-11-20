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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
