package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionResult
import java.time.Instant

/**
 * Proposal status for emoji reaction modifications.
 *
 * Terminal states: CONSUMED, DENIED, EXPIRED. Once terminal, a proposal can never
 * transition again and no provider invocation occurs.
 */
enum class EmojiReactionProposalStatus {
    PENDING_REVIEW,
    CONSUMED,
    DENIED,
    EXPIRED,
}

/**
 * Immutable proposal returned by [EmojiReactionProposalStore.prepare].
 *
 * The status is PENDING_REVIEW when created. Use [EmojiReactionProposalStore.confirm],
 * [EmojiReactionProposalStore.deny], or natural expiry to reach terminal states.
 */
data class EmojiReactionProposal(
    val requestId: String,
    val status: EmojiReactionProposalStatus,
    val canonicalDestination: String,
    val emoji: String,
    val action: EmojiReactionAction,
    val preparedAt: Instant,
    val expiresAt: Instant,
    val denialReason: String? = null,
    val terminalAt: Instant? = null,
    val outcome: EmojiReactionResult? = null,
) {
    val isTerminal: Boolean
        get() = status != EmojiReactionProposalStatus.PENDING_REVIEW
}

/**
 * Result of a confirmed/denied/expired proposal, returned by confirm/deny/getProposal.
 */
data class EmojiReactionProposalResult(
    val requestId: String,
    val status: EmojiReactionProposalStatus,
    val canonicalDestination: String,
    val emoji: String,
    val action: EmojiReactionAction,
    val preparedAt: Instant,
    val expiresAt: Instant,
    val denialReason: String? = null,
    val terminalAt: Instant,
    val outcome: EmojiReactionResult? = null,
)