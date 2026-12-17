package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import java.time.Instant

/** A successful CAS claim is the only permission to invoke the provider for a proposal. */
data class EmojiReactionProposalClaim(
    val acquired: Boolean,
    val proposal: EmojiReactionProposal?,
)

interface EmojiReactionProposalStore {
    /** Returns null when no proposal exists. Pending expired rows are transitioned to EXPIRED. */
    suspend fun find(workspaceId: String, requestId: String): EmojiReactionProposal?

    /**
     * Inserts a proposal, or returns the prior proposal for an identical request.
     * Reusing a request ID for a different exact message/emoji/action throws IllegalStateException.
     */
    suspend fun prepare(
        command: EmojiReactionCommand,
        canonicalDestination: String,
        expiresAt: Instant,
        denialReason: String? = null,
    ): EmojiReactionProposal

    /**
     * Atomically claims one unexpired PENDING_REVIEW row by changing it to CONFIRMING.
     * Only the caller receiving acquired=true may invoke the connector.
     */
    suspend fun claimForConfirmation(
        workspaceId: String,
        requestId: String,
        now: Instant,
    ): EmojiReactionProposalClaim

    /** Completes a claimed operation. CONSUMED records both confirmed and unknown provider outcomes. */
    suspend fun complete(
        workspaceId: String,
        requestId: String,
        outcome: EmojiReactionResult?,
        failureCode: String?,
        now: Instant,
    ): EmojiReactionProposal

    /** Records a final authorization denial after the proposal has been claimed. */
    suspend fun denyClaimed(
        workspaceId: String,
        requestId: String,
        denialReason: String,
        now: Instant,
    ): EmojiReactionProposal

    /** Denies a still-pending proposal. It never changes CONFIRMING or any terminal state. */
    suspend fun cancel(
        workspaceId: String,
        requestId: String,
        now: Instant,
    ): EmojiReactionProposal?

    /** Returns only reviewable or in-flight proposals for the Desktop panel. */
    suspend fun proposalsForOperator(now: Instant): List<EmojiReactionProposal>
}
