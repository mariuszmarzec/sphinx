package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackConfig
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackDomSelectors
import dev.mariusz.sphinx.infrastructure.logging.JsonlSlackDiagnosticLogger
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
        assertEquals(
            setOf(
                "occurredAt", "traceId", "component", "operationName", "sourceTraceId", "hasHereMention",
                "expectedWorkspaceId", "actualWorkspaceId", "expectedConversationId", "actualConversationId",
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
    )
}
