package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage

/**
 * Sends through the already-authenticated Slack UI session.
 *
 * An implementation may switch conversations only when the requested workspace-scoped
 * destination is matched by exact provider identity from captured UI structure and the
 * navigation safety policy permits that target. It must not choose a destination by
 * display name, row position or inferred participant, retry an ambiguous click outcome,
 * or bypass the application outbound policy and durable audit gates.
 */
fun interface SlackUiMessageSender {
    /** True only when the complete evidence-backed channel/DM composer and peer selectors are configured. */
    val supportsManualSend: Boolean
        get() = false

    /** True only when the exact group route, full member set and group-bound composer are proven. */
    val supportsGroupDirectMessageSend: Boolean
        get() = false

    /**
     * Thread replies use a separately verified composer and post-send verifier. Keep this
     * independent from ordinary message sending and default it off for every adapter.
     */
    val supportsThreadSend: Boolean
        get() = false

    suspend fun sendFromActiveConversation(
        command: SendMessageCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
    ): ConnectorResult<SentMessage>

    /**
     * Invoked after a unique provider message is confirmed but before the UI sender releases
     * its browser-profile lock. Implementations should persist echo/idempotency correlation here.
     * The default supports test/fake senders; Playwright overrides it to run under the lock.
     */
    suspend fun sendFromActiveConversation(
        command: SendMessageCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        onMessageConfirmed: suspend (SentMessage) -> Unit,
    ): ConnectorResult<SentMessage> {
        val result = sendFromActiveConversation(command, authorizeImmediatelyBeforeClick)
        if (result is ConnectorResult.Success) onMessageConfirmed(result.value)
        return result
    }
}
