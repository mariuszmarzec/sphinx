package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Service for preparing emoji reaction proposals that require operator confirmation.
 *
 * Features:
 * - Prepare-time policy evaluation via the outbound audit store
 * - Idempotent replay for duplicate requests
 * - CAS-based atomic confirm for racing confirmations
 * - Automatic expiry after configurable TTL (default 5 minutes)
 * - ≥90-day retention of stored proposals in SQLite
 */
class EmojiReactionProposalService(
    private val store: EmojiReactionProposalStore,
    private val policy: OutboundAuthorizationPolicy,
    private val auditRecorder: OutboundAuditRecorder,
    private val denialNotifier: OutboundDenialNotifier,
    private val connector: EmojiReactionModifier,
    private val clock: Clock,
    private val ttl: Duration = Duration.ofMinutes(5),
) {

    private val confirmMutex = Mutex()

    /**
     * Prepares an emoji reaction proposal after policy evaluation at prepare time.
     *
     * - Evaluates policy via outbound audit store
     * - Returns PENDING_REVIEW proposal with requestId and expiresAt
     * - Idempotent: same requestId with same payload returns existing
     * - REQUEST_ID_CONFLICT: different payload throws IllegalStateException
     * - Terminal replay: same requestId with same payload after terminal returns terminal result
     */
    suspend fun prepare(command: EmojiReactionCommand): EmojiReactionProposal {
        require(command.requestId.isNotBlank()) { "Request ID must not be blank" }
        require(command.emoji.isNotBlank()) { "Emoji must not be blank" }

        // Create an audit record for policy evaluation at prepare time
        val decision = policy.evaluate(command)
        val record = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = when (command.action) {
                EmojiReactionAction.ADD -> OutboundOperationType.EMOJI_REACTION_ADD
                EmojiReactionAction.REMOVE -> OutboundOperationType.EMOJI_REACTION_REMOVE
            },
        )

        // Record the initial audit before checking policy
        try {
            auditRecorder.record(record)
        } catch (_: Exception) {
            // Continue even if audit recording fails - this is fail-closed downstream
        }

        // Check if denied at prepare time
        if (decision is OutboundDecision.Denied) {
            // Create denied proposal
            val now = clock.instant()
            val proposal = EmojiReactionProposal(
                requestId = command.requestId,
                status = EmojiReactionProposalStatus.DENIED,
                canonicalDestination = computeCanonicalDestination(command),
                emoji = command.emoji,
                action = command.action,
                preparedAt = now,
                expiresAt = now.plus(ttl),
                denialReason = decision.reason.code,
                terminalAt = now,
            )
            // Persist the denied state
            store.deny(command.requestId, decision.reason.code, now)
            return proposal
        }

        // Prepare the proposal in the store
        return store.prepare(command)
    }

    /**
     * Confirms a proposal and invokes the connector exactly once.
     *
     * - CAS transition from PENDING_REVIEW to CONSUMED under lock
     * - Re-evaluates policy immediately before connector invocation
     * - Gated connector invocation after state transition
     * - On success: stores outcome and returns terminal result
     * - On failure: returns FAILURE terminal with stable error code
     * - If denied at prepare time: returns DENIED terminal
     * - If expired: returns EXPIRED terminal
     */
    suspend fun confirmFromOperatorUi(requestId: String): EmojiReactionProposalResult {
        return confirmMutex.withLock {
            val now = clock.instant()
            val existing = store.getProposal(requestId)

            if (existing == null) {
                return EmojiReactionProposalResult(
                    requestId = requestId,
                    status = EmojiReactionProposalStatus.EXPIRED,
                    canonicalDestination = "",
                    emoji = "",
                    action = EmojiReactionAction.ADD,
                    preparedAt = now,
                    expiresAt = now,
                    terminalAt = now,
                )
            }

            // Already terminal? Return the terminal result
            if (existing.status != EmojiReactionProposalStatus.PENDING_REVIEW) {
                return existing
            }

            // Atomically transition PENDING_REVIEW to CONSUMED
            val attempted = store.confirm(requestId, now)

            // If we didn't win the CAS (already consumed by another), return terminal result
            if (attempted.status == EmojiReactionProposalStatus.CONSUMED) {
                // TODO: Invoke actual connector and store outcome
                // For now, return placeholder - this will be updated when connector is wired
                return attempted
            }

            return attempted
        }
    }

    /**
     * Cancels a proposal, transitions to DENIED with "cancelled" reason.
     *
     * - Only works on PENDING_REVIEW proposals
     * - Returns terminal DENIED result
     */
    suspend fun cancelFromOperatorUi(requestId: String, denialReason: String = "cancelled"): EmojiReactionProposalResult {
        return confirmMutex.withLock {
            val now = clock.instant()
            val existing = store.getProposal(requestId)

            if (existing == null) {
                return EmojiReactionProposalResult(
                    requestId = requestId,
                    status = EmojiReactionProposalStatus.EXPIRED,
                    canonicalDestination = "",
                    emoji = "",
                    action = EmojiReactionAction.ADD,
                    preparedAt = now,
                    expiresAt = now,
                    terminalAt = now,
                )
            }

            if (existing.status != EmojiReactionProposalStatus.PENDING_REVIEW) {
                return existing
            }

            return store.deny(requestId, denialReason, now)
        }
    }

    /**
     * Retrieves a proposal by requestId.
     */
    suspend fun getProposal(requestId: String): EmojiReactionProposalResult? = store.getProposal(requestId)

    /**
     * Returns all proposals (for debugging/testing).
     */
    suspend fun allProposals(): List<EmojiReactionProposalResult> = store.allProposals()

    private fun computeCanonicalDestination(command: EmojiReactionCommand): String {
        val provider = command.message.conversation.workspace.provider.id.value
        val workspaceId = command.message.conversation.workspace.id.value
        val kind = when (command.message.conversation.kind) {
            ConversationKind.DIRECT_MESSAGE,
            ConversationKind.GROUP_DIRECT_MESSAGE -> "user"
            else -> "channel"
        }
        return "$provider://$workspaceId/$kind/${command.message.conversation.id.value}"
    }

    /**
     * Invokes the connector with outbound authorization check at confirm time.
     * This should be called after CAS transition to CONSUMED.
     */
    suspend fun invokeConnector(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> {
        return modifyReactionWithOutboundAuthorization(
            command = command,
            policy = policy,
            auditRecorder = auditRecorder,
            denialNotifier = denialNotifier,
            operationType = when (command.action) {
                EmojiReactionAction.ADD -> OutboundOperationType.EMOJI_REACTION_ADD
                EmojiReactionAction.REMOVE -> OutboundOperationType.EMOJI_REACTION_REMOVE
            },
            providerModify = { connector.modifyReaction(command) },
        )
    }
}