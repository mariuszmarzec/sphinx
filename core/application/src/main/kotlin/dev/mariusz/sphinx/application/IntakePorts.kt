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

data class IntakeLogRecord(
    val occurredAt: Instant,
    val eventId: String,
    val stage: String,
    /** Full JSON event payload, retained locally so an unavailable MCP never loses the message. */
    val eventJson: String,
    val resultJson: String? = null,
    val error: String? = null,
)

fun interface IntakeEventLogger {
    suspend fun append(record: IntakeLogRecord)
}
