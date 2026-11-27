package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.infrastructure.logging.JsonlSlackDiagnosticLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
