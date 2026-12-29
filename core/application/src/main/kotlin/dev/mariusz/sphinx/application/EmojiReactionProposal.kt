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


/**
 * Compares only stable provider identity and requested action. Display names and permalinks
 * are intentionally excluded: they are presentation metadata and are not persisted in the
 * proposal table, so they may differ after restart without changing the exact target.
 */
fun EmojiReactionCommand.hasSameReactionPayload(other: EmojiReactionCommand): Boolean {
    val leftConversation = message.conversation
    val rightConversation = other.message.conversation
    return requestId == other.requestId &&
        leftConversation.workspace.provider.id.value == rightConversation.workspace.provider.id.value &&
        leftConversation.workspace.id.value == rightConversation.workspace.id.value &&
        leftConversation.id.value == rightConversation.id.value &&
        leftConversation.kind == rightConversation.kind &&
        message.id.value == other.message.id.value &&
        threadRootMessageId == other.threadRootMessageId &&
        emoji == other.emoji &&
        action == other.action
}

data class EmojiReactionProposal(
    val requestId: String,
    val status: EmojiReactionProposalStatus,
    val message: MessageReference,
    val canonicalDestination: String,
    val emoji: String,
    val action: EmojiReactionAction,
    val threadRootMessageId: String? = null,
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
        threadRootMessageId = threadRootMessageId,
    )
}
