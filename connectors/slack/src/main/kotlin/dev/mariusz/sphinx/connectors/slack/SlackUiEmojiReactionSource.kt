package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult

/**
 * Modifies emoji reactions only through the already-open Slack UI session.
 *
 * Implementations must not navigate to a different conversation, open the
 * message, retry after an ambiguous click outcome, or bypass the application
 * outbound policy. The connector applies the shared outbound policy and
 * durable audit immediately before this method is called, and the callback
 * re-checks the policy immediately before the only permitted provider-side
 * click.
 */
fun interface SlackUiEmojiReactionSource {
    /** True only when the complete evidence-backed reaction selectors are configured. */
    val supportsEmojiReactions: Boolean
        get() = false

    suspend fun modifyReactionFromActiveConversation(
        command: EmojiReactionCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
    ): ConnectorResult<EmojiReactionResult>
}
