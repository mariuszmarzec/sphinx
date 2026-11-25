package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.InboxRepository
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
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackIntakeDurabilityTest {
    private val workspaceRef = WorkspaceReference(
        provider = ProviderReference(id = ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )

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
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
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
                automationService = null,
                auditRecorder = null,
                denialNotifier = null,
                workspaceReference = workspaceRef,
                scope = CoroutineScope(Dispatchers.Default),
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


    @Test
    fun `Inbox write failure does not dispatch to Todo and the same source event can be retried`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-write-retry").resolve("inbox.db")
        val sqliteRepository = SqliteInboxRepository(database)
        val repository = FailOnceInboxRepository(sqliteRepository)
        val intakeLog = RecordingIntakeLogger()
        var processorCalls = 0
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = repository,
            taskProcessor = SlackEventTaskProcessor {
                processorCalls++
                SlackIntakeResult(SlackIntakeOutcome.TASK_CREATED, rootTaskId = 42)
            },
            eventLogger = intakeLog,
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        try {
            assertFailsWith<IllegalStateException> {
                service.process(message())
            }
            assertTrue(sqliteRepository.getInboxItems().isEmpty(), "A failed durable insert must not leave a phantom Inbox row")
            assertEquals(0, processorCalls, "Manul must not run before the Inbox insert succeeds")
            assertTrue(intakeLog.records.isEmpty(), "No RECEIVED event is recorded before durable Inbox persistence")

            val retried = service.process(message())

            assertEquals(SlackIntakeOutcome.TASK_CREATED, retried?.outcome)
            assertEquals(1, processorCalls)
            assertEquals(1, sqliteRepository.getInboxItems().size)
            assertEquals(
                listOf("RECEIVED", "TODO_TASKS_CREATED"),
                intakeLog.records.map { it.stage },
            )

            val duplicate = service.process(message())

            assertNull(duplicate, "The same source event must be idempotent after a successful retry")
            assertEquals(1, processorCalls, "A duplicate event must not create a second Todo task")
            assertEquals(1, sqliteRepository.getInboxItems().size)
            assertEquals(
                listOf("RECEIVED", "TODO_TASKS_CREATED", "DUPLICATE_SKIPPED"),
                intakeLog.records.map { it.stage },
            )
        } finally {
            sqliteRepository.close()
        }
    }

    private class FailOnceInboxRepository(
        private val delegate: InboxRepository,
    ) : InboxRepository by delegate {
        private var failNextWrite = true

        override suspend fun addIncomingMessage(message: IncomingMessage): Boolean {
            if (failNextWrite) {
                failNextWrite = false
                throw IllegalStateException("simulated SQLite write failure")
            }
            return delegate.addIncomingMessage(message)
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