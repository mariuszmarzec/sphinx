package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessagingDestination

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

    /**
     * Resolve authorization metadata from the already-open exact conversation. The default
     * is intentionally null: a provider must prove the destination identity from live UI
     * evidence before a Slack name rule can authorize a reaction.
     */
    suspend fun resolveReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? = null

    /**
     * Compatibility bridge for simple/fake sources. Browser-backed sources override this
     * overload to re-resolve metadata on the same page immediately before and after the
     * suspending authorization callback.
     */
    suspend fun modifyReactionFromActiveConversation(
        command: EmojiReactionCommand,
        expectedAuthorizationDestination: MessagingDestination?,
        authorizeImmediatelyBeforeClick: suspend (MessagingDestination?) -> ConnectorError?,
    ): ConnectorResult<EmojiReactionResult> =
        modifyReactionFromActiveConversation(command) {
            authorizeImmediatelyBeforeClick(expectedAuthorizationDestination)
        }
}
