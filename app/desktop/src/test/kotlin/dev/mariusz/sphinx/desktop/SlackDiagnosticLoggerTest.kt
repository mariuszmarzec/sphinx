package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.InboxRepository
import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackConfig
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackDomSelectors
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.connectors.slack.SlackIntakeSettings
import dev.mariusz.sphinx.connectors.slack.SlackMessageSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackThreadMessageSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackAttachmentSnapshot
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.infrastructure.logging.JsonlSlackDiagnosticLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackDiagnosticLoggerTest {
    @Test
    fun `diagnostics are append-only structured JSONL with private file permissions`() {
        val directory = Files.createTempDirectory("sphinx-slack-diagnostics")
        val logFile = directory.resolve("logs/slack-diagnostics.jsonl")
        val logger = JsonlSlackDiagnosticLogger(logFile)

        logger.record(sampleEvent(traceId = "trace-one"))
        val expectedPermissions = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
        val firstWritePermissions = runCatching { Files.getPosixFilePermissions(logFile) }.getOrNull()
        if (firstWritePermissions != null) assertEquals(expectedPermissions, firstWritePermissions)
        logger.record(sampleEvent(traceId = "trace-two"))

        val lines = Files.readAllLines(logFile)
        assertEquals(2, lines.size)
        val first = Json.parseToJsonElement(lines.first()).jsonObject
        assertEquals("trace-one", first.getValue("traceId").jsonPrimitive.content)
        assertEquals("SLACK_PLAYWRIGHT", first.getValue("component").jsonPrimitive.content)
        assertEquals("sphinx_recent_messages", first.getValue("operationName").jsonPrimitive.content)
        assertEquals("source-trace", first.getValue("sourceTraceId").jsonPrimitive.content)
        assertEquals("MOCK", first.getValue("sourceMode").jsonPrimitive.content)
        assertEquals("MESSAGE_PARSED", first.getValue("stage").jsonPrimitive.content)
        assertEquals("C-MOCK-CHANNEL", first.getValue("conversationId").jsonPrimitive.content)
        assertEquals("1794852000.000100", first.getValue("messageId").jsonPrimitive.content)
        assertEquals(true, first.getValue("hasHereMention").jsonPrimitive.content.toBoolean())
        assertEquals("TMOCK123456", first.getValue("expectedWorkspaceId").jsonPrimitive.content)
        assertEquals("TMOCK123456", first.getValue("actualWorkspaceId").jsonPrimitive.content)
        assertEquals("C-MOCK-CHANNEL", first.getValue("expectedConversationId").jsonPrimitive.content)
        assertEquals("C-MOCK-CHANNEL", first.getValue("actualConversationId").jsonPrimitive.content)
        assertEquals(0, first.getValue("processExitCode").jsonPrimitive.content.toInt())
        assertEquals(128, first.getValue("stdoutByteCount").jsonPrimitive.content.toInt())
        assertEquals(12, first.getValue("stderrByteCount").jsonPrimitive.content.toInt())
        assertEquals(2, first.getValue("stdoutLineCount").jsonPrimitive.content.toInt())
        assertEquals(1, first.getValue("stderrLineCount").jsonPrimitive.content.toInt())
        assertEquals("a".repeat(64), first.getValue("stdoutSha256").jsonPrimitive.content)
        assertEquals("b".repeat(64), first.getValue("stderrSha256").jsonPrimitive.content)
        assertEquals(true, first.getValue("resultMarkerFound").jsonPrimitive.content.toBoolean())
        assertEquals("RESULT_VALID", first.getValue("protocolStatus").jsonPrimitive.content)
        assertEquals(1, first.getValue("diagnosticSchemaVersion").jsonPrimitive.content.toInt())
        assertEquals("0.1.0-SNAPSHOT", first.getValue("appVersion").jsonPrimitive.content)
        assertEquals("c".repeat(40), first.getValue("buildCommit").jsonPrimitive.content)
        assertEquals("Linux", first.getValue("runtimeOs").jsonPrimitive.content)
        assertEquals("6.8.0", first.getValue("runtimeOsVersion").jsonPrimitive.content)
        assertEquals("x86_64", first.getValue("runtimeArchitecture").jsonPrimitive.content)
        assertEquals("21.0.13", first.getValue("runtimeVersion").jsonPrimitive.content)
        assertEquals("1.64.0", first.getValue("playwrightVersion").jsonPrimitive.content)
        assertEquals("130.0.0", first.getValue("chromiumVersion").jsonPrimitive.content)
        assertEquals("d".repeat(64), first.getValue("configFingerprint").jsonPrimitive.content)
        assertEquals(
            setOf(
                "occurredAt", "traceId", "component", "operationName", "sourceTraceId", "hasHereMention",
                "expectedWorkspaceId", "actualWorkspaceId", "expectedConversationId", "actualConversationId",
                "processExitCode", "stdoutByteCount", "stderrByteCount", "stdoutLineCount", "stderrLineCount",
                "stdoutSha256", "stderrSha256", "resultMarkerFound", "protocolStatus", "exceptionType",
                "diagnosticSchemaVersion", "appVersion", "buildCommit", "runtimeOs", "runtimeOsVersion",
                "runtimeArchitecture", "runtimeVersion", "playwrightVersion", "chromiumVersion", "configFingerprint",
                "stage", "outcome", "sourceMode", "workspaceId", "conversationId", "messageId", "reasonCode", "durationMillis",
                "conversationCount", "messageCount", "mentionCount", "threadReplyCount", "attachmentCount", "cursorPersisted",
            ),
            first.keys,
            "Diagnostic JSONL must serialize only the allowlisted schema fields",
        )
        assertFalse(first.containsKey("message"))
        assertFalse(first.containsKey("body"))
        assertFalse(first.containsKey("text"))
        assertFalse(first.containsKey("cookies"))
        assertFalse(first.containsKey("token"))

        val actualPermissions = runCatching { Files.getPosixFilePermissions(logFile) }.getOrNull()
        if (actualPermissions != null) assertEquals(expectedPermissions, actualPermissions)
    }

    @Test
    fun `diagnostic file failures are isolated from the application flow`() {
        val directory = Files.createTempDirectory("sphinx-slack-diagnostics-failure")
        val blocker = directory.resolve("not-a-directory")
        Files.writeString(blocker, "occupied")
        var failures = 0
        val logger = JsonlSlackDiagnosticLogger(
            logFile = blocker.resolve("slack-diagnostics.jsonl"),
            onWriteFailure = { failures++ },
        )

        logger.record(sampleEvent(traceId = "trace-failure"))

        assertEquals(1, failures)
    }

    @Test
    fun `invalid DOM identifiers never enter JSONL diagnostics`() = runBlocking {
        val original = requireNotNull(javaClass.getResourceAsStream("/slack/observation-workspace.html"))
            .bufferedReader()
            .use { it.readText() }

        suspend fun assertNoLeak(
            fixtureHtml: String,
            injectedValue: String,
            expectedReasonCode: String,
        ) {
            val directory = Files.createTempDirectory("sphinx-slack-jsonl-invalid-id")
            val fixture = directory.resolve("invalid-id-workspace.html")
            val diagnosticsFile = directory.resolve("logs/slack-diagnostics.jsonl")
            Files.writeString(fixture, fixtureHtml)

            val source = PlaywrightSlackMessageSource(
                config = PlaywrightSlackConfig(
                    workspaceName = "Sphinx Mock",
                    workspaceUrl = "https://mock.invalid/client/TMOCK123456",
                    currentUserId = "U-MARIUSZ",
                    profileDirectory = directory.resolve("browser-profile"),
                    cursorFile = directory.resolve("cursor.json"),
                    selectors = SlackDomSelectors(
                        conversationItems = "[data-sphinx='conversation']",
                        conversationIdAttribute = "data-channel-id",
                        conversationKindAttribute = "data-channel-kind",
                        conversationTitle = "[data-sphinx='conversation-title']",
                        messageContainers = "[data-sphinx='message']",
                        messageIdAttribute = "data-message-id",
                        messageConversationIdAttribute = "data-conversation-id",
                        messageText = "[data-sphinx='message-text']",
                        senderName = "[data-sphinx='sender-name']",
                        senderIdSelector = "[data-sphinx='sender']",
                        senderIdAttribute = "data-user-id",
                        timestampSelector = "[data-sphinx='timestamp']",
                        timestampAttribute = "datetime",
                        permalinkSelector = "[data-sphinx='permalink']",
                        threadRootAttribute = "data-thread-root",
                        threadContextSelector = "[data-sphinx='thread-context']",
                        threadMessageContainers = "[data-sphinx='thread-message']",
                        threadMessageIdAttribute = "data-thread-message-id",
                        threadMessageSenderIdSelector = "[data-sphinx='thread-sender']",
                        threadMessageSenderIdAttribute = "data-user-id",
                        threadMessageSenderNameSelector = "[data-sphinx='thread-sender-name']",
                        threadMessageTimestampSelector = "[data-sphinx='thread-timestamp']",
                        threadMessageTimestampAttribute = "datetime",
                        threadMessageTextSelector = "[data-sphinx='thread-text']",
                        threadMessagePermalinkSelector = "[data-sphinx='thread-permalink']",
                        mentionTargetSelector = "[data-sphinx='mention']",
                        mentionTargetAttribute = "data-user-id",
                        attachmentSelector = "[data-sphinx='attachment']",
                        attachmentNameSelector = "[data-sphinx='attachment-name']",
                        attachmentIdAttribute = "data-file-id",
                        conversationReadStateAttribute = "data-unread",
                        conversationReadValue = "false",
                        conversationUnreadValue = "true",
                    ),
                    leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                    mockFixturePath = fixture,
                    emitExistingMessagesOnFirstScan = true,
                    pollIntervalMillis = 60_000L,
                    headless = true,
                ),
                diagnostics = JsonlSlackDiagnosticLogger(diagnosticsFile),
            )

            try {
                source.readSnapshotsNow()
            } finally {
                source.close()
            }

            assertTrue(Files.isRegularFile(diagnosticsFile), "The source must write JSONL diagnostics")
            val jsonl = Files.readString(diagnosticsFile)
            assertTrue(jsonl.contains(expectedReasonCode), "The failure must have a constant reason code")
            assertFalse(jsonl.contains(injectedValue), "Raw DOM identifier data must never enter JSONL")
        }

        fun attribute(name: String, value: String): String {
            val quote = '"'
            return "$name=$quote$value$quote"
        }

        val textLikeConversationId = "Alice Example - confidential message body"
        assertNoLeak(
            original.replace(
                attribute("data-channel-id", "C-MOCK-CHANNEL"),
                attribute("data-channel-id", textLikeConversationId),
            ),
            textLikeConversationId,
            "INVALID_CONVERSATION_ID",
        )

        val overlongConversationId = "C" + "A".repeat(40)
        assertNoLeak(
            original.replace(
                attribute("data-channel-id", "C-MOCK-CHANNEL"),
                attribute("data-channel-id", overlongConversationId),
            ),
            overlongConversationId,
            "INVALID_CONVERSATION_ID",
        )

        val textLikeMessageId = "Alice Example: confidential message body"
        assertNoLeak(
            original.replace(
                attribute("data-message-id", "1794852000.000100"),
                attribute("data-message-id", textLikeMessageId),
            ),
            textLikeMessageId,
            "INVALID_MESSAGE_ID",
        )

        val overlongMessageId = "1794852000." + "0".repeat(100)
        assertNoLeak(
            original.replace(
                attribute("data-message-id", "1794852000.000100"),
                attribute("data-message-id", overlongMessageId),
            ),
            overlongMessageId,
            "INVALID_MESSAGE_ID",
        )
    }

    private fun sampleEvent(traceId: String) = SlackDiagnosticEvent(
        occurredAt = Instant.parse("2026-11-26T20:00:00Z"),
        traceId = traceId,
        component = "SLACK_PLAYWRIGHT",
        operationName = "sphinx_recent_messages",
        sourceTraceId = "source-trace",
        stage = "MESSAGE_PARSED",
        outcome = "SUCCEEDED",
        sourceMode = "MOCK",
        workspaceId = "TMOCK123456",
        conversationId = "C-MOCK-CHANNEL",
        messageId = "1794852000.000100",
        durationMillis = 12,
        conversationCount = 4,
        messageCount = 6,
        mentionCount = 1,
        threadReplyCount = 2,
        attachmentCount = 1,
        cursorPersisted = false,
        hasHereMention = true,
        expectedWorkspaceId = "TMOCK123456",
        actualWorkspaceId = "TMOCK123456",
        expectedConversationId = "C-MOCK-CHANNEL",
        actualConversationId = "C-MOCK-CHANNEL",
        processExitCode = 0,
        stdoutByteCount = 128,
        stderrByteCount = 12,
        stdoutLineCount = 2,
        stderrLineCount = 1,
        stdoutSha256 = "a".repeat(64),
        stderrSha256 = "b".repeat(64),
        resultMarkerFound = true,
        protocolStatus = "RESULT_VALID",
        diagnosticSchemaVersion = 1,
        appVersion = "0.1.0-SNAPSHOT",
        buildCommit = "c".repeat(40),
        runtimeOs = "Linux",
        runtimeOsVersion = "6.8.0",
        runtimeArchitecture = "x86_64",
        runtimeVersion = "21.0.13",
        playwrightVersion = "1.64.0",
        chromiumVersion = "130.0.0",
        configFingerprint = "d".repeat(64),
    )

    @Test
    fun `intake diagnostic sanitizes malformed IDs in production JSONL logger`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-slack-intake-jsonl-invalid-id")
        val diagnosticsFile = directory.resolve("logs/slack-diagnostics.jsonl")

        val logger = JsonlSlackDiagnosticLogger(diagnosticsFile)
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = logger,
        )

        // Test with text-like conversation ID (invalid format)
        val textLikeConversationId = "channel with spaces and punctuation!"
        val validMessageTs = "1712345678.000100"

        val snapshotConversationInvalid = SlackMessageSnapshot(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            conversationId = textLikeConversationId,
            conversationName = "test-channel",
            conversationKind = ConversationKind.PUBLIC_CHANNEL,
            messageTs = validMessageTs,
            senderId = "U-SENDER",
            senderDisplayName = "Test User",
            senderUsername = "testuser",
            text = "Test message",
            sentAt = Instant.parse("2026-04-05T12:34:38Z"),
            collectedAt = Instant.parse("2026-04-05T12:34:40Z"),
            permalink = "https://app.slack.com/client/T-TEST/C024BE91L/p1712345678000100",
            threadRootTs = null,
            threadContextText = null,
            threadMessages = emptyList(),
            mentionedUserIds = setOf("U-CURRENT"),
            hasHereMention = false,
            attachments = emptyList(),
        )

        service.process(snapshotConversationInvalid)

        assertTrue(Files.isRegularFile(diagnosticsFile), "Diagnostics file must be created")
        var jsonl = Files.readString(diagnosticsFile)

        // Raw injected identifiers must never appear in JSONL
        assertFalse(jsonl.contains(textLikeConversationId), "Text-like conversation ID must not appear in JSONL")

        // INVALID_CONVERSATION_ID reason code must appear
        assertTrue(jsonl.contains("INVALID_CONVERSATION_ID"), "INVALID_CONVERSATION_ID reason code must appear in JSONL")
        // messageId should be preserved when conversationId is invalid
        assertTrue(jsonl.contains(validMessageTs), "Valid messageId must appear in JSONL when only conversationId is invalid")

        // Clear the file for next test
        Files.writeString(diagnosticsFile, "")

        // Test with overlong messageTs (invalid format)
        val overlongMessageTs = "1712345678." + "0".repeat(64)

        val snapshotMessageInvalid = SlackMessageSnapshot(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            conversationId = "C024BE91L",
            conversationName = "test-channel",
            conversationKind = ConversationKind.PUBLIC_CHANNEL,
            messageTs = overlongMessageTs,
            senderId = "U-SENDER",
            senderDisplayName = "Test User",
            senderUsername = "testuser",
            text = "Test message",
            sentAt = Instant.parse("2026-04-05T12:34:38Z"),
            collectedAt = Instant.parse("2026-04-05T12:34:40Z"),
            permalink = "https://app.slack.com/client/T-TEST/C024BE91L/p1712345678000100",
            threadRootTs = null,
            threadContextText = null,
            threadMessages = emptyList(),
            mentionedUserIds = setOf("U-CURRENT"),
            hasHereMention = false,
            attachments = emptyList(),
        )

        service.process(snapshotMessageInvalid)

        jsonl = Files.readString(diagnosticsFile)

        // Raw injected identifiers must never appear in JSONL
        assertFalse(jsonl.contains(overlongMessageTs), "Overlong messageTs must not appear in JSONL")

        // INVALID_MESSAGE_ID reason code must appear
        assertTrue(jsonl.contains("INVALID_MESSAGE_ID"), "INVALID_MESSAGE_ID reason code must appear in JSONL")
        // conversationId should be preserved when messageId is invalid
        assertTrue(jsonl.contains("C024BE91L"), "Valid conversationId must appear in JSONL when only messageId is invalid")
    }

    @Test
    fun `intake diagnostic preserves valid IDs in production JSONL logger`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-slack-intake-jsonl-valid-id")
        val diagnosticsFile = directory.resolve("logs/slack-diagnostics.jsonl")

        val logger = JsonlSlackDiagnosticLogger(diagnosticsFile)
        val service = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-CURRENT"),
            inboxRepository = RecordingInboxRepository(),
            taskProcessor = SlackEventTaskProcessor { SlackIntakeResult(SlackIntakeOutcome.IGNORED) },
            eventLogger = RecordingIntakeLogger(),
            workspaceReference = workspaceRef,
            scope = CoroutineScope(Dispatchers.Default),
            diagnostics = logger,
        )

        val validConversationId = "C024BE91L"
        val validMessageTs = "1712345678.000100"

        val snapshot = SlackMessageSnapshot(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T024BE91L",
            conversationId = validConversationId,
            conversationName = "test-channel",
            conversationKind = ConversationKind.PUBLIC_CHANNEL,
            messageTs = validMessageTs,
            senderId = "U-SENDER",
            senderDisplayName = "Test User",
            senderUsername = "testuser",
            text = "Test message",
            sentAt = Instant.parse("2026-04-05T12:34:38Z"),
            collectedAt = Instant.parse("2026-04-05T12:34:40Z"),
            permalink = "https://app.slack.com/client/T024BE91L/C024BE91L/p1712345678000100",
            threadRootTs = null,
            threadContextText = null,
            threadMessages = emptyList(),
            mentionedUserIds = setOf("U-CURRENT"),
            hasHereMention = false,
            attachments = emptyList(),
        )

        service.process(snapshot)

        assertTrue(Files.isRegularFile(diagnosticsFile), "Diagnostics file must be created")
        val jsonl = Files.readString(diagnosticsFile)

        // Valid IDs must be preserved
        assertTrue(jsonl.contains(validConversationId), "Valid conversation ID must appear in JSONL")
        assertTrue(jsonl.contains(validMessageTs), "Valid messageTs must appear in JSONL")

        // No invalid reason codes for valid IDs
        assertFalse(jsonl.contains("INVALID_CONVERSATION_ID"), "INVALID_CONVERSATION_ID must not appear for valid IDs")
        assertFalse(jsonl.contains("INVALID_MESSAGE_ID"), "INVALID_MESSAGE_ID must not appear for valid IDs")
    }

    private class RecordingInboxRepository : InboxRepository {
        val messages = mutableListOf<IncomingMessage>()

        override suspend fun addIncomingMessage(message: IncomingMessage): Boolean {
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
        id = WorkspaceId("T024BE91L"),
    )
}
