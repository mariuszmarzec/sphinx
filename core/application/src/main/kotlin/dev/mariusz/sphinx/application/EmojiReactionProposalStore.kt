package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.ScopedConversationReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Durable store for emoji reaction proposals with ≥90-day retention.
 *
 * Implementations must provide atomic compare-and-set semantics for status transitions
 * to ensure racing confirmations invoke the connector at most once.
 */
interface EmojiReactionProposalStore {

    /**
     * Creates or retrieves a pending proposal for the given command.
     *
     * - Returns existing proposal if requestId exists with identical payload
     * - Throws IllegalStateException if requestId exists with different payload
     * - Throws IllegalArgumentException if requestId or emoji is blank
     * - Proposal expires after 5 minutes (configurable via clock)
     */
    suspend fun prepare(command: EmojiReactionCommand): EmojiReactionProposal

    /**
     * Atomically transitions a PENDING_REVIEW proposal to CONSUMED.
     *
     * Returns the terminal proposal result. If already terminal (CONSUMED, DENIED, EXPIRED),
     * returns the stored terminal result. Never invokes the connector more than once.
     */
    suspend fun confirm(requestId: String, now: Instant): EmojiReactionProposalResult

    /**
     * Atomically transitions a PENDING_REVIEW proposal to DENIED.
     *
     * Returns the terminal proposal result. If already terminal, returns stored result.
     */
    suspend fun deny(requestId: String, denialReason: String, now: Instant): EmojiReactionProposalResult

    /**
     * Retrieves a proposal by requestId, including terminal proposals.
     * Returns null if the proposal has been purged after ≥90-day retention.
     */
    suspend fun getProposal(requestId: String): EmojiReactionProposalResult?

    /**
     * Returns all proposals for testing/debugging.
     */
    suspend fun allProposals(): List<EmojiReactionProposalResult>
}

/**
 * In-memory implementation for testing. Not for production use.
 *
 * Uses mutex for atomicity but does not persist across restarts.
 */
class InMemoryEmojiReactionProposalStore(
    private val clock: Clock,
    private val ttl: java.time.Duration = java.time.Duration.ofMinutes(5),
) : EmojiReactionProposalStore {

    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val proposals = kotlin.collections.mutableMapOf<String, StoredProposal>()

    override suspend fun prepare(command: EmojiReactionCommand): EmojiReactionProposal = mutex.withLock {
        require(command.requestId.isNotBlank()) { "Request ID must not be blank" }
        require(command.emoji.isNotBlank()) { "Emoji must not be blank" }

        val existing = proposals[command.requestId]
        if (existing != null) {
            check(existing.command == command) { "Request ID is already bound to a different emoji reaction" }
            check(!existing.terminal) { "Request ID has already reached a terminal state" }
            return@withLock existing.toProposal()
        }

        val now = clock.instant()
        val stored = StoredProposal(
            command = command,
            status = EmojiReactionProposalStatus.PENDING_REVIEW,
            preparedAt = now,
            expiresAt = now.plus(ttl),
        )
        proposals[command.requestId] = stored
        stored.toProposal()
    }

    override suspend fun confirm(requestId: String, now: Instant): EmojiReactionProposalResult = mutex.withLock {
        val stored = proposals[requestId] ?: return@withLock EmojiReactionProposalResult(
            requestId = requestId,
            status = EmojiReactionProposalStatus.EXPIRED,
            canonicalDestination = "",
            emoji = "",
            action = EmojiReactionAction.ADD,
            preparedAt = now,
            expiresAt = now,
            terminalAt = now,
        )

        // Check expiry
        if (!now.isBefore(stored.expiresAt)) {
            if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW) {
                stored.status = EmojiReactionProposalStatus.EXPIRED
                stored.terminalAt = now
            }
            return@withLock stored.toResult()
        }

        // CAS transition from PENDING_REVIEW to CONSUMED
        if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW) {
            stored.status = EmojiReactionProposalStatus.CONSUMED
            stored.terminalAt = now
            // The actual EmojiReactionResult will be set by the service after connector invocation
        }

        stored.toResult()
    }

    override suspend fun deny(requestId: String, denialReason: String, now: Instant): EmojiReactionProposalResult = mutex.withLock {
        val stored = proposals[requestId] ?: return@withLock EmojiReactionProposalResult(
            requestId = requestId,
            status = EmojiReactionProposalStatus.EXPIRED,
            canonicalDestination = "",
            emoji = "",
            action = EmojiReactionAction.ADD,
            preparedAt = now,
            expiresAt = now,
            terminalAt = now,
        )

        if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW) {
            stored.status = EmojiReactionProposalStatus.DENIED
            stored.denialReason = denialReason
            stored.terminalAt = now
        }

        stored.toResult()
    }

    override suspend fun getProposal(requestId: String): EmojiReactionProposalResult? = mutex.withLock {
        val stored = proposals[requestId] ?: return@withLock null
        // Check if expired but still in PENDING_REVIEW
        if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW && !clock.instant().isBefore(stored.expiresAt)) {
            stored.status = EmojiReactionProposalStatus.EXPIRED
            stored.terminalAt = clock.instant()
        }
        stored.toResult()
    }

    override suspend fun allProposals(): List<EmojiReactionProposalResult> = mutex.withLock {
        val now = clock.instant()
        proposals.values.map { stored ->
            val s = if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW && !now.isBefore(stored.expiresAt)) {
                stored.copy(status = EmojiReactionProposalStatus.EXPIRED, terminalAt = now)
            } else stored
            s.toResult()
        }
    }

    private data class StoredProposal(
        val command: EmojiReactionCommand,
        var status: EmojiReactionProposalStatus,
        val preparedAt: Instant,
        val expiresAt: Instant,
        var denialReason: String? = null,
        var terminalAt: Instant? = null,
        var outcome: EmojiReactionResult? = null,
    ) {
        val terminal: Boolean
            get() = status != EmojiReactionProposalStatus.PENDING_REVIEW

        fun toProposal(): EmojiReactionProposal = EmojiReactionProposal(
            requestId = command.requestId,
            status = status,
            canonicalDestination = command.message.conversation.toCanonicalAddress(),
            emoji = command.emoji,
            action = command.action,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            denialReason = denialReason,
            terminalAt = terminalAt,
            outcome = outcome,
        )

        fun toResult(): EmojiReactionProposalResult = EmojiReactionProposalResult(
            requestId = command.requestId,
            status = status,
            canonicalDestination = command.message.conversation.toCanonicalAddress(),
            emoji = command.emoji,
            action = command.action,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            denialReason = denialReason,
            terminalAt = terminalAt ?: expiresAt,
            outcome = outcome,
        )

        fun copy(
            status: EmojiReactionProposalStatus? = null,
            denialReason: String? = null,
            terminalAt: Instant? = null,
            outcome: EmojiReactionResult? = null,
        ): StoredProposal = StoredProposal(
            command = command,
            status = status ?: this.status,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            denialReason = denialReason ?: this.denialReason,
            terminalAt = terminalAt ?: this.terminalAt,
            outcome = outcome ?: this.outcome,
        )
    }
}

private fun ScopedConversationReference.toCanonicalAddress(): String {
    val provider = this.workspace.provider.id.value
    val workspaceId = this.workspace.id.value
    val kind = when (this.kind) {
        ConversationKind.DIRECT_MESSAGE,
        ConversationKind.GROUP_DIRECT_MESSAGE -> "user"
        else -> "channel"
    }
    return "$provider://$workspaceId/$kind/${this.id.value}"
}