package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.application.InboxRepository
import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.automation.AutomationDecision
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.AutomationTriggerContext
import dev.mariusz.sphinx.automation.AutomationType
import dev.mariusz.sphinx.automation.DenialReason
import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout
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
        assertEquals("C024BE91L", payload["conversation"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
        assertFalse(payload["automation"]?.jsonObject?.get("automaticRepliesEnabled")?.jsonPrimitive?.content?.toBoolean() ?: true)
        assertFalse(payload["automation"]?.jsonObject?.get("automaticMessagesEnabled")?.jsonPrimitive?.content?.toBoolean() ?: true)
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
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
        )

        val result = service.process(snapshot(hasHereMention = true, mentionedUserIds = emptySet()))

        assertEquals(SlackIntakeOutcome.IGNORED, result?.outcome)
        assertEquals("HERE_MENTION", Json.parseToJsonElement(requireNotNull(payload)).jsonObject["triggerType"]?.jsonPrimitive?.content)
    }

    @Test
    fun `enabled automatic reply schedules only the explicit Manul reply draft`() = runBlocking {
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    replyTaskId = 42,
                    suggestedReply = "Thanks, I will review this.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { command, type, trigger ->
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed("TEST_ONLY", "No provider call is performed by this test.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = scope,
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.DIRECT_MESSAGE,
                threadRootTs = null,
                mentionedUserIds = emptySet(),
            ),
        )

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_REPLY, type)
        assertEquals("Thanks, I will review this.", command.body)
        assertTrue(command.destination is MessagingDestination.User)
        assertNull(command.thread)
        assertTrue(trigger.eventId.endsWith(":automatic-reply"))
        assertEquals("1712345678.000100", trigger.messageId)
        assertEquals("U-CURRENT", trigger.operatorUserId)
    }

    @Test
    fun `enabled automatic reply for a top-level channel message targets that exact message as a thread root`() = runBlocking {
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        var receivedPayload: String? = null
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor { payload ->
                receivedPayload = payload
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "I will take a look.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { command, type, trigger ->
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        "THREADS_VIEW_NOT_CONFIRMED",
                        "The verified channel thread composer is not available in the active view.",
                        false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.PUBLIC_CHANNEL,
                threadRootTs = null,
            ),
        )

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_REPLY, type)
        assertTrue(command.destination is MessagingDestination.Channel)
        val thread = requireNotNull(command.thread)
        assertEquals("C024BE91L", thread.rootMessage.conversation.id.value)
        assertEquals(ConversationKind.PUBLIC_CHANNEL, thread.rootMessage.conversation.kind)
        assertEquals("1712345678.000100", thread.rootMessage.id.value)
        assertEquals("1712345678.000100", trigger.threadRootMessageId)
        val automation = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
            .getValue("automation").jsonObject
        assertTrue(automation.getValue("automaticReplyEligibleForThisEvent").jsonPrimitive.content.toBoolean())
        withTimeout(2_000) { failed.await() }
        assertEquals(
            "I will take a look.",
            inboxRepository.suggestedReplies[InboxItemId("1712345678.000100")],
            "A known pre-click Threads-view failure must keep the reply as an Inbox draft",
        )
    }

    @Test
    fun `enabled automatic reply in an existing channel thread preserves its captured root`() = runBlocking {
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "Following up in this thread.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { command, type, trigger ->
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed("TEST_ONLY", "No provider call is performed by this test.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.PRIVATE_CHANNEL,
                threadRootTs = "1712345600.000100",
            ),
        )

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_REPLY, type)
        val thread = requireNotNull(command.thread)
        assertEquals("C024BE91L", thread.rootMessage.conversation.id.value)
        assertEquals("1712345600.000100", thread.rootMessage.id.value)
        assertEquals("1712345600.000100", trigger.threadRootMessageId)
    }

    @Test
    fun `automatic reply blocked by the automation guardrail remains an Inbox draft`() = runBlocking {
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "Keep this as a draft while automation is blocked.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "AUTOMATION_DENIED",
                        detail = "RATE_LIMIT_EXCEEDED",
                        retryable = false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.PUBLIC_CHANNEL))

        val record = withTimeout(2_000) { failed.await() }
        val result = Json.parseToJsonElement(requireNotNull(record.resultJson)).jsonObject
        assertEquals("FAILED", result.getValue("outcome").jsonPrimitive.content)
        assertEquals(
            "Keep this as a draft while automation is blocked.",
            inboxRepository.suggestedReplies[InboxItemId("1712345678.000100")],
        )
    }

    @Test
    fun `automatic reply body rejected by pre-send length validation remains an Inbox draft`() = runBlocking {
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        val suggestion = "x".repeat(4_001)
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = suggestion,
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "AUTOMATION_MESSAGE_TOO_LONG",
                        detail = "Automatic message body exceeds the sender limit.",
                        retryable = false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.PUBLIC_CHANNEL))

        withTimeout(2_000) { failed.await() }
        assertEquals(
            suggestion,
            inboxRepository.suggestedReplies[InboxItemId("1712345678.000100")],
        )
    }

    @Test
    fun `automatic reply draft does not overwrite an Inbox item already marked replied`() = runBlocking {
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor {
                inboxRepository.updateStatus(
                    InboxItemId("1712345678.000100"),
                    InboxStatus.REPLIED,
                )
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "This stale suggestion must not overwrite the operator's reply.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "THREADS_VIEW_NOT_CONFIRMED",
                        detail = "Thread composer preflight failed before the provider Send click.",
                        retryable = false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.PUBLIC_CHANNEL))

        withTimeout(2_000) { failed.await() }
        assertEquals(InboxStatus.REPLIED, inboxRepository.statuses[InboxItemId("1712345678.000100")])
        assertFalse(
            InboxItemId("1712345678.000100") in inboxRepository.suggestedReplies,
            "An automatic draft must not overwrite an operator's newer reply decision",
        )
    }

    @Test
    fun `automatic reply idempotency denial does not recreate a potentially duplicate Inbox draft`() = runBlocking {
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "This may already have been sent.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "AUTOMATION_DENIED",
                        detail = "IDEMPOTENCY_VIOLATION",
                        retryable = false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.PUBLIC_CHANNEL))

        withTimeout(2_000) { failed.await() }
        assertFalse(
            InboxItemId("1712345678.000100") in inboxRepository.suggestedReplies,
            "An idempotency denial must not create a draft that could be sent twice",
        )
    }

    @Test
    fun `ambiguous thread send result does not recreate a potentially duplicate Inbox draft`() = runBlocking {
        val inboxRepository = RecordingInboxRepository()
        val failed = CompletableDeferred<IntakeLogRecord>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "Slack may already have accepted this reply.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_FAILED") failed.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "THREAD_REPLY_SEND_OUTCOME_UNKNOWN",
                        detail = "The Send click may have reached Slack.",
                        retryable = false,
                    ),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.PUBLIC_CHANNEL))

        withTimeout(2_000) { failed.await() }
        assertFalse(
            InboxItemId("1712345678.000100") in inboxRepository.suggestedReplies,
            "An ambiguous post-click result must not create a duplicate-send draft",
        )
    }

    @Test
    fun `automatic reply in a DM thread is unsupported until a verified DM thread composer exists`() = runBlocking {
        var senderCalls = 0
        val unsupported = CompletableDeferred<IntakeLogRecord>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    replyTaskId = 42,
                    suggestedReply = "A DM thread reply draft.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_UNSUPPORTED") unsupported.complete(record)
            },
            automationService = enabledAutomation(AutomationType.AUTOMATIC_REPLY),
            automaticMessageSender = { _, _, _ ->
                senderCalls++
                ConnectorResult.Failure(
                    ConnectorError.Failed("UNEXPECTED_SEND", "DM thread is not a verified thread-send context.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.DIRECT_MESSAGE,
                threadRootTs = "1712345600.000100",
                mentionedUserIds = emptySet(),
            ),
        )

        val record = withTimeout(2_000) { unsupported.await() }
        val result = Json.parseToJsonElement(requireNotNull(record.resultJson)).jsonObject
        assertEquals("UNSUPPORTED", result.getValue("outcome").jsonPrimitive.content)
        assertEquals("UnsupportedCapability", result.getValue("errorType").jsonPrimitive.content)
        assertEquals("SEND_MESSAGES", result.getValue("capability").jsonPrimitive.content)
        assertEquals("UNSUPPORTED_CAPABILITY", result.getValue("reason").jsonPrimitive.content)
        assertEquals(0, senderCalls)
    }

    @Test
    fun `group DM automatic reply is eligible but proactive messaging stays disabled`() = runBlocking {
        var receivedPayload: String? = null
        var senderCalls = 0
        val replyUnsupported = CompletableDeferred<IntakeLogRecord>()
        val inboxRepository = RecordingInboxRepository()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = inboxRepository,
            taskProcessor = SlackEventTaskProcessor { payload ->
                receivedPayload = payload
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    replyTaskId = 42,
                    suggestedReply = "A group reply draft.",
                    suggestedMessage = "A group proactive draft that must be ignored.",
                )
            },
            eventLogger = IntakeEventLogger { record ->
                if (record.stage == "AUTOMATIC_REPLY_UNSUPPORTED") replyUnsupported.complete(record)
            },
            automationService = enabledAutomation(
                AutomationType.AUTOMATIC_REPLY,
                AutomationType.AUTOMATIC_MESSAGE,
            ),
            automaticMessageSender = { _, _, _ ->
                senderCalls++
                ConnectorResult.Failure(
                    ConnectorError.Failed("UNEXPECTED_SEND", "Group DM must not be sent.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.GROUP_DIRECT_MESSAGE,
                threadRootTs = null,
            ),
        )

        val record = withTimeout(2_000) { replyUnsupported.await() }
        val result = Json.parseToJsonElement(requireNotNull(record.resultJson)).jsonObject
        assertEquals("UNSUPPORTED", result.getValue("outcome").jsonPrimitive.content)
        assertEquals("UnsupportedCapability", result.getValue("errorType").jsonPrimitive.content)
        assertEquals("SEND_MESSAGES", result.getValue("capability").jsonPrimitive.content)
        assertEquals("UNSUPPORTED_CAPABILITY", result.getValue("reason").jsonPrimitive.content)
        val automation = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
            .getValue("automation").jsonObject
        assertTrue(automation.getValue("automaticReplyEligibleForThisEvent").jsonPrimitive.content.toBoolean())
        assertFalse(automation.getValue("automaticMessageEligibleForThisEvent").jsonPrimitive.content.toBoolean())
        assertEquals(0, senderCalls)
        assertEquals(
            "A group reply draft.",
            inboxRepository.suggestedReplies[InboxItemId("1712345678.000100")],
            "Unsupported group-DM reply must remain available as an editable Inbox draft",
        )
    }
    @Test
    fun `enabled autonomous message schedules only explicit Manul message for current channel`() = runBlocking {
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    replyTaskId = 42,
                    suggestedMessage = "The review is complete.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_MESSAGE),
            automaticMessageSender = { command, type, trigger ->
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed("TEST_ONLY", "No provider call is performed by this test.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = scope,
        )

        service.process(snapshot(threadRootTs = null))

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_MESSAGE, type)
        assertEquals("The review is complete.", command.body)
        assertTrue(command.destination is MessagingDestination.Channel)
        assertNull(command.thread, "A top-level proactive message must not become a thread reply")
        assertNull(trigger.threadRootMessageId)
        assertTrue(trigger.eventId.endsWith(":automatic-message"))
    }

    @Test
    fun `enabled proactive message remains available for a top-level 1 to 1 DM`() = runBlocking {
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    suggestedMessage = "The requested direct update.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_MESSAGE),
            automaticMessageSender = { command, type, trigger ->
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed("TEST_ONLY", "No provider call is performed by this test.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(snapshot(conversationKind = ConversationKind.DIRECT_MESSAGE, threadRootTs = null))

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_MESSAGE, type)
        assertTrue(command.destination is MessagingDestination.User)
        assertNull(command.thread)
        assertTrue(trigger.eventId.endsWith(":automatic-message"))
    }

    @Test
    fun `enabled proactive message is eligible for a top-level private channel`() = runBlocking {
        var receivedPayload: String? = null
        var senderCalls = 0
        val send = CompletableDeferred<Triple<SendMessageCommand, AutomationType, AutomationTriggerContext>>()
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { payload ->
                receivedPayload = payload
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    suggestedMessage = "The requested private update.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_MESSAGE),
            automaticMessageSender = { command, type, trigger ->
                senderCalls += 1
                send.complete(Triple(command, type, trigger))
                ConnectorResult.Failure(
                    ConnectorError.Failed("TEST_ONLY", "No provider call is performed by this test.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.PRIVATE_CHANNEL,
                threadRootTs = null,
            ),
        )

        val (command, type, trigger) = withTimeout(2_000) { send.await() }
        assertEquals(AutomationType.AUTOMATIC_MESSAGE, type)
        assertEquals("The requested private update.", command.body)
        assertTrue(command.destination is MessagingDestination.Channel, "A top-level private channel proactive message must target the channel")
        assertNull(command.thread, "A top-level proactive message must not become a thread reply")
        assertNull(trigger.threadRootMessageId)
        assertTrue(trigger.eventId.endsWith(":automatic-message"))
        assertEquals(1, senderCalls, "A top-level private channel proactive message must be sent exactly once")
        val automation = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
            .getValue("automation").jsonObject
        assertTrue(automation.getValue("automaticMessageEligibleForThisEvent").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `proactive message suggestion in a channel thread stays ineligible and is not sent`() = runBlocking {
        var receivedPayload: String? = null
        var senderCalls = 0
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { payload ->
                receivedPayload = payload
                // Simulate an over-eager model returning a proactive body even though
                // the event is explicitly marked ineligible by the application.
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    suggestedMessage = "This thread proactive draft must not be sent.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_MESSAGE),
            automaticMessageSender = { _, _, _ ->
                senderCalls++
                ConnectorResult.Failure(
                    ConnectorError.Failed("UNEXPECTED_SEND", "Thread proactive message must remain ineligible.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.PRIVATE_CHANNEL,
                threadRootTs = "1712345600.000100",
            ),
        )

        val automation = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
            .getValue("automation").jsonObject
        assertFalse(automation.getValue("automaticMessageEligibleForThisEvent").jsonPrimitive.content.toBoolean())
        assertEquals(0, senderCalls, "The application must enforce the proactive scope even if the model returns a body")
    }

    @Test
    fun `proactive message in a 1 to 1 DM thread stays ineligible even when the model returns a body`() = runBlocking {
        var receivedPayload: String? = null
        var senderCalls = 0
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { payload ->
                receivedPayload = payload
                // Simulate an over-eager model returning a proactive body even though
                // the event is explicitly marked ineligible by the application.
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    suggestedMessage = "This DM thread proactive draft must not be sent.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(AutomationType.AUTOMATIC_MESSAGE),
            automaticMessageSender = { _, _, _ ->
                senderCalls += 1
                ConnectorResult.Failure(
                    ConnectorError.Failed("UNEXPECTED_SEND", "DM thread proactive message must remain ineligible.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.DIRECT_MESSAGE,
                threadRootTs = "1712345600.000200",
            ),
        )

        val automation = Json.parseToJsonElement(requireNotNull(receivedPayload)).jsonObject
            .getValue("automation").jsonObject
        assertFalse(automation.getValue("automaticMessageEligibleForThisEvent").jsonPrimitive.content.toBoolean())
        assertEquals(0, senderCalls, "The application must enforce the proactive scope even if the model returns a body")
    }
    @Test
    fun `default-off automatic reply never invokes the sender even when Manul returns a draft`() = runBlocking {
        var sendCount = 0
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(
                    outcome = SlackIntakeOutcome.TASK_CREATED,
                    rootTaskId = 41,
                    replyTaskId = 42,
                    suggestedReply = "Do not send this by default.",
                )
            },
            eventLogger = RecordingIntakeLogger(),
            automationService = enabledAutomation(),
            automaticMessageSender = { _, _, _ ->
                sendCount += 1
                ConnectorResult.Failure(
                    ConnectorError.Failed("UNEXPECTED_SEND", "Should not be invoked.", false),
                )
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

        service.process(
            snapshot(
                conversationKind = ConversationKind.DIRECT_MESSAGE,
                threadRootTs = null,
                mentionedUserIds = emptySet(),
            ),
        )
        kotlinx.coroutines.delay(50)

        assertEquals(0, sendCount)
    }

    @Test
    fun `Inbox persistence exceptions are diagnosed before being rethrown`() = runBlocking {
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        var processorCalled = false
        val repository = object : InboxRepository {
            override suspend fun addIncomingMessage(message: IncomingMessage): Boolean {
                throw IllegalStateException("database unavailable")
            }

            override suspend fun getInboxItems(): List<InboxItem> = emptyList()
            override suspend fun updateStatus(id: InboxItemId, status: InboxStatus) = Unit
            override suspend fun saveSuggestedReply(id: InboxItemId, reply: String?) = Unit
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = repository,
            taskProcessor = SlackEventTaskProcessor {
                processorCalled = true
                SlackIntakeResult(SlackIntakeOutcome.TASK_CREATED)
            },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )

        var persistenceFailed = false
        try {
            service.process(snapshot())
        } catch (_: IllegalStateException) {
            persistenceFailed = true
        }
        assertTrue(persistenceFailed)
        assertFalse(processorCalled)
        assertTrue(
            diagnosticEvents.any {
                it.stage == "INBOX_PERSISTENCE" &&
                    it.outcome == "FAILED" &&
                    it.reasonCode == "INBOX_PERSISTENCE_FAILED"
            },
        )
    }

    @Test
    fun `final intake result log failure is visible in diagnostics`() = runBlocking {
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        var appendCount = 0
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor {
                SlackIntakeResult(SlackIntakeOutcome.TASK_CREATED, rootTaskId = 7)
            },
            eventLogger = IntakeEventLogger {
                appendCount++
                if (appendCount == 2) throw IllegalStateException("result log unavailable")
            },
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )

        val result = service.process(snapshot())

        assertEquals(SlackIntakeOutcome.TASK_CREATED, result?.outcome)
        assertTrue(result?.reason.orEmpty().contains("Result log write failed"))
        assertTrue(
            diagnosticEvents.any {
                it.stage == "INTAKE_RESULT_LOG" &&
                    it.outcome == "FAILED" &&
                    it.reasonCode == "RESULT_LOG_WRITE_FAILED"
            },
        )
        assertTrue(
            diagnosticEvents.any {
                it.stage == "INTAKE_COMPLETED" &&
                    it.reasonCode == "RESULT_LOG_WRITE_FAILED"
            },
        )
    }

    private fun enabledAutomation(vararg enabled: AutomationType): AutomationService =
        object : AutomationService {
            private val enabledTypes = enabled.toSet()

            override suspend fun evaluate(
                type: AutomationType,
                destination: MessagingDestination,
                messageBody: String,
                trigger: AutomationTriggerContext,
            ): AutomationDecision = AutomationDecision.Denied(DenialReason.AUTOMATION_DISABLED)

            override suspend fun recordSend(
                reservationId: String,
                outboundMessageId: String,
                outboundAuthorId: String,
            ) = Unit

            override fun isEnabled(type: AutomationType): Boolean = type in enabledTypes
        }

    @Test
    fun `diagnostic sanitizes malformed conversation ID`() = runBlocking {
        val diagnostics = object : SlackDiagnosticLogger {
            val events = mutableListOf<SlackDiagnosticEvent>()
            override fun record(event: SlackDiagnosticEvent) {
                events += event
            }
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = diagnostics,
        )

        service.process(
            snapshot(
                conversationId = "invalid-conversation-id",
                messageTs = "1712345678.000100",
            ),
        )

        assertTrue(
            diagnostics.events.any { it.reasonCode == "INVALID_CONVERSATION_ID" && it.conversationId == null },
            "Expected INVALID_CONVERSATION_ID reason code with null conversationId",
        )
        assertTrue(
            diagnostics.events.all { it.messageId != null || it.reasonCode != "INVALID_MESSAGE_ID" },
            "Message ID should be preserved when only conversationId is invalid",
        )
    }

    @Test
    fun `diagnostic sanitizes malformed message ID`() = runBlocking {
        val diagnostics = object : SlackDiagnosticLogger {
            val events = mutableListOf<SlackDiagnosticEvent>()
            override fun record(event: SlackDiagnosticEvent) {
                events += event
            }
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = diagnostics,
        )

        service.process(
            snapshot(
                conversationId = "C024BE91L",
                messageTs = "invalid-message-id",
            ),
        )

        assertTrue(
            diagnostics.events.any { it.reasonCode == "INVALID_MESSAGE_ID" && it.messageId == null },
            "Expected INVALID_MESSAGE_ID reason code with null messageId",
        )
        assertTrue(
            diagnostics.events.all { it.conversationId != null || it.reasonCode != "INVALID_CONVERSATION_ID" },
            "Conversation ID should be preserved when only messageId is invalid",
        )
    }

    @Test
    fun `diagnostic sanitizes both malformed conversation and message IDs`() = runBlocking {
        val diagnostics = object : SlackDiagnosticLogger {
            val events = mutableListOf<SlackDiagnosticEvent>()
            override fun record(event: SlackDiagnosticEvent) {
                events += event
            }
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = diagnostics,
        )

        service.process(
            snapshot(
                conversationId = "invalid-conversation-id",
                messageTs = "invalid-message-id",
            ),
        )

        // When both are invalid, first check wins (conversationId)
        assertTrue(
            diagnostics.events.any { it.reasonCode == "INVALID_CONVERSATION_ID" && it.conversationId == null },
            "Expected INVALID_CONVERSATION_ID reason code with null conversationId",
        )
        // messageId should be null (sanitized) but reasonCode is INVALID_CONVERSATION_ID
        assertTrue(
            diagnostics.events.any { it.messageId == null && it.reasonCode == "INVALID_CONVERSATION_ID" },
            "messageId should be null when both IDs invalid",
        )
    }

    @Test
    fun `diagnostic sanitizes overlong message ID`() = runBlocking {
        val diagnostics = object : SlackDiagnosticLogger {
            val events = mutableListOf<SlackDiagnosticEvent>()
            override fun record(event: SlackDiagnosticEvent) {
                events += event
            }
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = diagnostics,
        )

        val overlongMessageTs = "1712345678." + "0".repeat(64) // exceeds 6-digit microseconds bound
        service.process(
            snapshot(
                conversationId = "C024BE91L",
                messageTs = overlongMessageTs,
            ),
        )

        assertTrue(
            diagnostics.events.any { it.reasonCode == "INVALID_MESSAGE_ID" && it.messageId == null },
            "Expected INVALID_MESSAGE_ID reason code with null messageId for overlong messageTs",
        )
        assertTrue(
            diagnostics.events.all { it.conversationId != null || it.reasonCode != "INVALID_CONVERSATION_ID" },
            "Conversation ID should be preserved when only messageId is invalid",
        )
    }

    @Test
    fun `diagnostic sanitizes overlong conversation ID`() = runBlocking {
        val diagnostics = object : SlackDiagnosticLogger {
            val events = mutableListOf<SlackDiagnosticEvent>()
            override fun record(event: SlackDiagnosticEvent) {
                events += event
            }
        }
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = diagnostics,
        )

        val overlongConversationId = "C" + "A".repeat(64) // exceeds 30-char alphanumeric bound
        service.process(
            snapshot(
                conversationId = overlongConversationId,
                messageTs = "1712345678.000100",
            ),
        )

        assertTrue(
            diagnostics.events.any { it.reasonCode == "INVALID_CONVERSATION_ID" && it.conversationId == null },
            "Expected INVALID_CONVERSATION_ID reason code with null conversationId for overlong conversationId",
        )
        assertTrue(
            diagnostics.events.all { it.messageId != null || it.reasonCode != "INVALID_MESSAGE_ID" },
            "Message ID should be preserved when only conversationId is invalid",
        )
    }

    private fun snapshot(
        hasHereMention: Boolean = false,
        mentionedUserIds: Set<String> = setOf("U-CURRENT"),
        conversationKind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        threadRootTs: String? = "1712345600.000100",
        conversationId: String = "C024BE91L",
        messageTs: String = "1712345678.000100",
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Lab",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = conversationId,
        conversationName = "project-x",
        conversationKind = conversationKind,
        messageTs = messageTs,
        senderId = "U-SENDER",
        senderDisplayName = "Alex",
        senderUsername = "alex",
        text = "Please review this change",
        sentAt = Instant.parse("2026-04-05T12:34:38Z"),
        collectedAt = Instant.parse("2026-04-05T12:34:40Z"),
        permalink = "https://app.slack.com/client/T-TEST/C024BE91L/p1712345678000100",
        threadRootTs = threadRootTs,
        threadContextText = "Thread context",
        threadMessages = listOf(
            SlackThreadMessageSnapshot(
                messageId = "1712345600.000100",
                senderId = "U-OTHER",
                senderName = "Sam",
                sentAt = "2026-04-05T12:33:20Z",
                text = "Thread context",
                permalink = "https://app.slack.com/client/T-TEST/C024BE91L/p1712345600000100",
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
        val suggestedReplies = mutableMapOf<InboxItemId, String?>()
        val statuses = mutableMapOf<InboxItemId, InboxStatus>()

        override suspend fun addIncomingMessage(message: IncomingMessage): Boolean {
            if (!acceptNewMessages) return false
            messages += message
            statuses[InboxItemId(message.id.value)] = InboxStatus.NEW
            return true
        }

        override suspend fun findInboxItemId(message: IncomingMessage): InboxItemId? =
            messages.firstOrNull {
                it.source == message.source &&
                    it.conversation.id == message.conversation.id &&
                    it.id == message.id
            }?.let { InboxItemId(it.id.value) }

        override suspend fun getInboxItems(): List<InboxItem> = emptyList()

        override suspend fun updateStatus(id: InboxItemId, status: InboxStatus) {
            statuses[id] = status
        }

        override suspend fun saveSuggestedReply(id: InboxItemId, reply: String?) {
            suggestedReplies[id] = reply
            statuses[id] = if (reply.isNullOrBlank()) InboxStatus.NEEDS_REPLY else InboxStatus.DRAFTED
        }

        override suspend fun saveSuggestedReplyIfUnanswered(id: InboxItemId, reply: String?): Boolean {
            if (statuses[id] !in setOf(InboxStatus.NEW, InboxStatus.NEEDS_REPLY)) return false
            saveSuggestedReply(id, reply)
            return true
        }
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
