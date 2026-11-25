package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.application.InboxRepository
import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackIntakeServiceTest {
    @Test
    fun `persists complete event context before Manul and records task result`() = runBlocking {
        val repository = RecordingInboxRepository()
        val logger = RecordingIntakeLogger()
        var receivedPayload: String? = null
        val processor = SlackEventTaskProcessor { payload ->
            receivedPayload = payload
            SlackIntakeResult(
                outcome = SlackIntakeOutcome.TASK_CREATED,
                rootTaskId = 41,
                replyTaskId = 42,
            )
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = repository,
            taskProcessor = processor,
            eventLogger = logger,
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        val result = service.process(snapshot())

        assertEquals(SlackIntakeOutcome.TASK_CREATED, result?.outcome)
        assertEquals(41, result?.rootTaskId)
        assertEquals(42, result?.replyTaskId)
        assertEquals(1, repository.messages.size)
        assertEquals(listOf("RECEIVED", "TODO_TASKS_CREATED"), logger.records.map { it.stage })

        val payload = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
        assertEquals("USER_MENTION", payload["triggerType"]?.jsonPrimitive?.content)
        assertEquals("https://app.slack.com/client/T-TEST", payload["workspace"]?.jsonObject?.get("url")?.jsonPrimitive?.content)
        assertEquals("U-SENDER", payload["message"]?.jsonObject?.get("sender")?.jsonObject?.get("userId")?.jsonPrimitive?.content)
        assertEquals("Please review this change", payload["message"]?.jsonObject?.get("text")?.jsonPrimitive?.content)
        assertEquals("C-TEST", payload["conversation"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
        assertTrue(payload["message"]?.jsonObject?.get("threadMessages").toString().contains("Thread context"))
        assertTrue(payload["message"]?.jsonObject?.get("attachments").toString().contains("design.png"))
    }

    @Test
    fun `unavailable Todo Local is retained in Inbox and fallback log`() = runBlocking {
        val repository = RecordingInboxRepository()
        val logger = RecordingIntakeLogger()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = repository,
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TODO_UNAVAILABLE,
                    reason = "Todo Local MCP is not connected",
                )
            },
            eventLogger = logger,
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        val result = service.process(snapshot())

        assertEquals(SlackIntakeOutcome.TODO_UNAVAILABLE, result?.outcome)
        assertEquals(1, repository.messages.size)
        assertEquals("RECEIVED", logger.records.first().stage)
        assertEquals("TODO_UNAVAILABLE_FALLBACK_LOGGED", logger.records.last().stage)
        assertTrue(logger.records.first().eventJson.contains("Please review this change"))
        assertTrue(logger.records.last().error.orEmpty().contains("Todo Local MCP"))
    }

    @Test
    fun `duplicate message is not sent to Manul twice`() = runBlocking {
        val repository = RecordingInboxRepository(acceptNewMessages = false)
        val logger = RecordingIntakeLogger()
        var processorCalled = false
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = repository,
            taskProcessor = SlackEventTaskProcessor {
                processorCalled = true
                SlackIntakeResult(SlackIntakeOutcome.TODO_UNAVAILABLE)
            },
            eventLogger = logger,
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        val result = service.process(snapshot())

        assertNull(result)
        assertFalse(processorCalled)
        assertEquals(listOf("DUPLICATE_SKIPPED"), logger.records.map { it.stage })
    }

    @Test
    fun `here mention is passed to Manul instead of being auto-classified as actionable`() = runBlocking {
        val logger = RecordingIntakeLogger()
        var payload: String? = null
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                payload = it
                SlackIntakeResult(SlackIntakeOutcome.IGNORED, reason = "Broadcast only")
            },
            eventLogger = logger,
            automationService = null,
            auditRecorder = null,
            denialNotifier = null,
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        val result = service.process(snapshot(hasHereMention = true, mentionedUserIds = emptySet()))

        assertEquals(SlackIntakeOutcome.IGNORED, result?.outcome)
        assertEquals("HERE_MENTION", Json.parseToJsonElement(requireNotNull(payload)).jsonObject["triggerType"]?.jsonPrimitive?.content)
    }

    private fun snapshot(
        hasHereMention: Boolean = false,
        mentionedUserIds: Set<String> = setOf("U-CURRENT"),
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Lab",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = "C-TEST",
        conversationName = "project-x",
        conversationKind = dev.mariusz.sphinx.domain.ConversationKind.PUBLIC_CHANNEL,
        messageTs = "1712345678.000100",
        senderId = "U-SENDER",
        senderDisplayName = "Alex",
        senderUsername = "alex",
        text = "Please review this change",
        sentAt = Instant.parse("2026-04-05T12:34:38Z"),
        collectedAt = Instant.parse("2026-04-05T12:34:40Z"),
        permalink = "https://app.slack.com/client/T-TEST/C-TEST/p1712345678000100",
        threadRootTs = "1712345600.000100",
        threadContextText = "Thread context",
        threadMessages = listOf(
            SlackThreadMessageSnapshot(
                messageId = "1712345600.000100",
                senderId = "U-OTHER",
                senderName = "Sam",
                sentAt = "2026-04-05T12:33:20Z",
                text = "Thread context",
                permalink = "https://app.slack.com/client/T-TEST/C-TEST/p1712345600000100",
            ),
        ),
        mentionedUserIds = mentionedUserIds,
        hasHereMention = hasHereMention,
        attachments = listOf(SlackAttachmentSnapshot("design.png", "https://files.example/design.png")),
    )

    private class RecordingInboxRepository(
        private val acceptNewMessages: Boolean = true,
    ) : InboxRepository {
        val messages = mutableListOf<IncomingMessage>()

        override suspend fun addIncomingMessage(message: IncomingMessage): Boolean {
            if (!acceptNewMessages) return false
            messages += message
            return true
        }

        override suspend fun getInboxItems(): List<InboxItem> = emptyList()
        override suspend fun updateStatus(id: InboxItemId, status: InboxStatus) = Unit
        override suspend fun saveSuggestedReply(id: InboxItemId, reply: String?) = Unit
    }

    private class RecordingIntakeLogger : IntakeEventLogger {
        val records = mutableListOf<IntakeLogRecord>()

        override suspend fun append(record: IntakeLogRecord) {
            records += record
        }
    }

    private val workspaceRef = WorkspaceReference(
        provider = ProviderReference(id = ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )
}
