package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage

/**
 * Sends only through the already-open Slack UI session.
 *
 * Implementations must not navigate to a different conversation, retry after
 * an ambiguous click outcome, or bypass the application outbound policy.
 */
fun interface SlackUiMessageSender {
    suspend fun sendFromActiveConversation(command: SendMessageCommand): ConnectorResult<SentMessage>
}
