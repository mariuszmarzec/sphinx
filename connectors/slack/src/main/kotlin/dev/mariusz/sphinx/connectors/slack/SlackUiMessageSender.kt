package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage

/**
 * Sends through a verified Slack UI session.
 *
 * The generic sender contract remains conservative. Group-DM support is independent and
 * stays disabled until complete participant and composer-boundary evidence is configured.
 */
fun interface SlackUiMessageSender {
    /** True only when the complete evidence-backed channel/1:1-DM composer profile is configured. */
    val supportsManualSend: Boolean
        get() = false

    /** True only when the full group participant set and a composer bound to the exact group ID are proven. */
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
