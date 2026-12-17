package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageReference
import java.time.Instant

/**
 * Durable, operator-reviewable reaction proposal.
 *
 * CONFIRMING is deliberately non-retryable: a process can crash after a browser click but before
 * persisting the result. In that case the UI reports an unknown outcome and never offers Confirm
 * again. CONSUMED, DENIED and EXPIRED are terminal states.
 */
enum class EmojiReactionProposalStatus {
    PENDING_REVIEW,
    CONFIRMING,
    CONSUMED,
    DENIED,
    EXPIRED,
}

data class EmojiReactionProposal(
    val requestId: String,
    val status: EmojiReactionProposalStatus,
    val message: MessageReference,
    val canonicalDestination: String,
    val emoji: String,
    val action: EmojiReactionAction,
    val preparedAt: Instant,
    val expiresAt: Instant,
    val denialReason: String? = null,
    val failureCode: String? = null,
    val terminalAt: Instant? = null,
    val outcome: EmojiReactionResult? = null,
) {
    val isTerminal: Boolean
        get() = status == EmojiReactionProposalStatus.CONSUMED ||
            status == EmojiReactionProposalStatus.DENIED ||
            status == EmojiReactionProposalStatus.EXPIRED

    fun toCommand(): EmojiReactionCommand = EmojiReactionCommand(
        message = message,
        emoji = emoji,
        action = action,
        requestId = requestId,
    )
}
