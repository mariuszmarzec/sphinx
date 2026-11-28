package dev.mariusz.sphinx.application

import java.time.Instant

enum class SlackIntakeOutcome {
    TASK_CREATED,
    EXISTING_TASK,
    IGNORED,
    PARTIAL,
    TODO_UNAVAILABLE,
}

data class SlackIntakeResult(
    val outcome: SlackIntakeOutcome,
    val rootTaskId: Int? = null,
    val replyTaskId: Int? = null,
    val reason: String? = null,
    val rawResponse: String? = null,
    /** Optional reply text emitted by Manul for the configured automatic-reply path. */
    val suggestedReply: String? = null,
    /** Optional proactive message emitted explicitly by Manul; never inferred from the inbound body. */
    val suggestedMessage: String? = null,
)

/** The only Manul action exposed to Sphinx: create/reuse a review task tree in Todo Local. */
fun interface SlackEventTaskProcessor {
    suspend fun process(eventJson: String): SlackIntakeResult
}

/**
 * Optional trace-aware processor contract. Existing processors remain SAM-compatible,
 * while process adapters that can emit their own diagnostics receive the intake trace ID.
 */
interface TraceAwareSlackEventTaskProcessor : SlackEventTaskProcessor {
    suspend fun process(eventJson: String, traceId: String): SlackIntakeResult

    override suspend fun process(eventJson: String): SlackIntakeResult =
        process(eventJson, "UNSCOPED")
}

data class IntakeLogRecord(
    val occurredAt: Instant,
    val eventId: String,
    val stage: String,
    /** Full JSON event payload, retained locally so an unavailable MCP never loses the message. */
    val eventJson: String,
    val resultJson: String? = null,
    val error: String? = null,
    /** Safe correlation ID; full message payload remains in eventJson. */
    val traceId: String? = null,
)

fun interface IntakeEventLogger {
    suspend fun append(record: IntakeLogRecord)
}


/**
 * Safe, structured diagnostics for tracing the Slack pipeline.
 *
 * Deliberately contains no message body, raw DOM, URL, credentials or session data.
 * Identifiers and counters are enough to correlate a scan with the resulting intake.
 */
data class SlackDiagnosticEvent(
    val occurredAt: Instant,
    val traceId: String,
    val component: String,
    val stage: String,
    val outcome: String,
    val sourceMode: String? = null,
    val workspaceId: String? = null,
    val conversationId: String? = null,
    val messageId: String? = null,
    val reasonCode: String? = null,
    val durationMillis: Long? = null,
    val conversationCount: Int? = null,
    val messageCount: Int? = null,
    val mentionCount: Int? = null,
    val threadReplyCount: Int? = null,
    val attachmentCount: Int? = null,
    val cursorPersisted: Boolean? = null,
    val operationName: String? = null,
    val sourceTraceId: String? = null,
    val hasHereMention: Boolean? = null,
    val expectedWorkspaceId: String? = null,
    val actualWorkspaceId: String? = null,
    val expectedConversationId: String? = null,
    val actualConversationId: String? = null,
    val processExitCode: Int? = null,
    val stdoutByteCount: Long? = null,
    val stderrByteCount: Long? = null,
    val stdoutLineCount: Int? = null,
    val stderrLineCount: Int? = null,
    val stdoutSha256: String? = null,
    val stderrSha256: String? = null,
    val resultMarkerFound: Boolean? = null,
    val protocolStatus: String? = null,
    val exceptionType: String? = null,
    val diagnosticSchemaVersion: Int? = null,
    val appVersion: String? = null,
    val buildCommit: String? = null,
    val runtimeOs: String? = null,
    val runtimeOsVersion: String? = null,
    val runtimeArchitecture: String? = null,
    val runtimeVersion: String? = null,
    val playwrightVersion: String? = null,
    val chromiumVersion: String? = null,
    val configFingerprint: String? = null,
)

/** Diagnostic failures must never change message delivery or cursor semantics. */
fun interface SlackDiagnosticLogger {
    fun record(event: SlackDiagnosticEvent)
}

object NoOpSlackDiagnosticLogger : SlackDiagnosticLogger {
    override fun record(event: SlackDiagnosticEvent) = Unit
}
