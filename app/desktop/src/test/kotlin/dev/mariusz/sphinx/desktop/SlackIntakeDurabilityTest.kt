package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.connectors.slack.SlackIntakeSettings
import dev.mariusz.sphinx.connectors.slack.SlackMessageSnapshot
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import dev.mariusz.sphinx.domain.ConversationKind
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackIntakeDurabilityTest {
    @Test
    fun `Todo outage keeps the real Inbox row and restart does not dispatch the same message twice`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-intake-recovery").resolve("inbox.db")
        val firstLog = RecordingIntakeLogger()
        var firstProcessorCalls = 0

        val firstRepository = SqliteInboxRepository(database)
        val firstService = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = firstRepository,
            taskProcessor = SlackEventTaskProcessor {
                firstProcessorCalls++
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TODO_UNAVAILABLE,
                    reason = "Todo Local MCP is unavailable",
                )
            },
            eventLogger = firstLog,
        )

        try {
            val result = firstService.process(message())

            assertEquals(SlackIntakeOutcome.TODO_UNAVAILABLE, result?.outcome)
            assertEquals(1, firstProcessorCalls)
            assertEquals(
                listOf("RECEIVED", "TODO_UNAVAILABLE_FALLBACK_LOGGED"),
                firstLog.records.map { it.stage },
            )
            val persisted = firstRepository.getInboxItems()
            assertEquals(1, persisted.size)
            assertEquals("Please review the release notes.", persisted.single().message.text)
        } finally {
            firstRepository.close()
        }

        val restartLog = RecordingIntakeLogger()
        var restartedProcessorCalls = 0
        val restartedRepository = SqliteInboxRepository(database)
        try {
            val restartedService = SlackIntakeService(
                settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
                inboxRepository = restartedRepository,
                taskProcessor = SlackEventTaskProcessor {
                    restartedProcessorCalls++
                    SlackIntakeResult(SlackIntakeOutcome.TASK_CREATED)
                },
                eventLogger = restartLog,
            )

            val duplicateResult = restartedService.process(message())

            assertNull(duplicateResult, "A source message already persisted before the outage must be skipped")
            assertEquals(0, restartedProcessorCalls, "Manul must not receive the same source event again")
            assertEquals(listOf("DUPLICATE_SKIPPED"), restartLog.records.map { it.stage })

            val afterRestart = restartedRepository.getInboxItems()
            assertEquals(1, afterRestart.size)
            assertEquals("Please review the release notes.", afterRestart.single().message.text)
            assertTrue(afterRestart.single().createdAt <= afterRestart.single().updatedAt)
        } finally {
            restartedRepository.close()
        }
    }

    private fun message() = SlackMessageSnapshot(
        workspaceName = "Sphinx Lab",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = "C-RECOVERY",
        conversationName = "release",
        conversationKind = ConversationKind.PUBLIC_CHANNEL,
        messageTs = "1795000000.000100",
        senderId = "U-SENDER",
        senderDisplayName = "Alex",
        senderUsername = "alex",
        text = "Please review the release notes.",
        sentAt = Instant.parse("2026-11-18T16:00:00Z"),
        collectedAt = Instant.parse("2026-11-18T16:00:05Z"),
        permalink = "https://app.slack.com/client/T-TEST/C-RECOVERY/p1795000000000100",
        threadRootTs = null,
        threadContextText = null,
        threadMessages = emptyList(),
        mentionedUserIds = setOf("U-CURRENT"),
        hasHereMention = false,
        attachments = emptyList(),
    )

    private class RecordingIntakeLogger : IntakeEventLogger {
        val records = mutableListOf<IntakeLogRecord>()

        override suspend fun append(record: IntakeLogRecord) {
            records += record
        }
    }
}
