package dev.mariusz.sphinx.automation

import dev.mariusz.sphinx.domain.MessagingDestination

/**
 * Port for persistent automation guardrail state.
 *
 * Provides durable, restart-safe storage for rate limits, idempotency hashes,
 * and loop detection keys. All operations are atomic and use transactions
 * to prevent TOCTOU races between check and reserve.
 */
interface GuardrailStore : AutoCloseable {

    /**
     * Atomically checks rate limit and reserves a slot if allowed.
     * Returns true if the request is allowed (slot reserved), false if rate limited.
     */
    suspend fun checkAndReserveRateLimit(
        destinationKey: String,
        conversationId: String,
    ): Boolean

    /**
     * Atomically checks idempotency and reserves a slot if allowed.
     * Returns true if the request is allowed (not a duplicate), false if duplicate detected.
     */
    suspend fun checkAndReserveIdempotency(
        idempotencyHash: String,
    ): Boolean

    /**
     * Atomically checks loop detection and reserves a slot if allowed.
     * Returns true if the request is allowed (no loop), false if loop detected.
     */
    suspend fun checkAndReserveLoopDetection(
        loopKey: String,
    ): Boolean

    /**
     * Records a successful send to update guardrail state.
     * Called after the send completes successfully.
     */
    suspend fun recordSend(
        destinationKey: String,
        conversationId: String,
        idempotencyHash: String,
        loopKey: String,
    )

    /**
     * Cleans up expired entries across all guardrail tables.
     */
    suspend fun cleanupExpired()
}