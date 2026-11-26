package dev.mariusz.sphinx.automation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** In-memory fake implementation of [GuardrailStore] for testing. */
class FakeGuardrailStore(
    private val config: AutomationConfig = AutomationConfig(),
) : GuardrailStore {

    private val rateLimits = ConcurrentHashMap<String, RateLimitEntry>()
    private val idempotencyHashes = ConcurrentHashMap<String, Long>()
    private val loopDetection = ConcurrentHashMap<String, Long>()
    private val mutex = Mutex()

    data class RateLimitEntry(val windowStart: Long, var count: Int)

    override suspend fun checkAndReserveRateLimit(
        destinationKey: String,
        conversationId: String,
    ): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val destWindowStart = now - config.rateLimitPerDestination.windowMillis
        val convWindowStart = now - config.rateLimitPerConversation.windowMillis

        // Check destination rate limit
        val destEntry = rateLimits[destinationKey]
        val destMaxRequests = config.rateLimitPerDestination.maxRequests
        val destAllowed = when {
            destEntry == null || destEntry.windowStart < destWindowStart -> true
            destEntry.count >= destMaxRequests -> false
            else -> true
        }

        // Check conversation rate limit
        val convEntry = rateLimits[conversationId]
        val convMaxRequests = config.rateLimitPerConversation.maxRequests
        val convAllowed = when {
            convEntry == null || convEntry.windowStart < convWindowStart -> true
            convEntry.count >= convMaxRequests -> false
            else -> true
        }

        if (destAllowed && convAllowed) {
            // Reserve destination
            rateLimits[destinationKey] = RateLimitEntry(
                windowStart = if (destEntry == null || destEntry.windowStart < destWindowStart) now else destEntry.windowStart,
                count = if (destEntry == null || destEntry.windowStart < destWindowStart) 1 else destEntry.count + 1
            )
            // Reserve conversation
            rateLimits[conversationId] = RateLimitEntry(
                windowStart = if (convEntry == null || convEntry.windowStart < convWindowStart) now else convEntry.windowStart,
                count = if (convEntry == null || convEntry.windowStart < convWindowStart) 1 else convEntry.count + 1
            )
            true
        } else {
            false
        }
    }

    override suspend fun checkAndReserveIdempotency(idempotencyHash: String): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val cutoff = now - config.idempotencyWindowMillis

        // Clean expired
        idempotencyHashes.entries.removeIf { it.value < cutoff }

        if (idempotencyHashes.containsKey(idempotencyHash)) {
            false
        } else {
            idempotencyHashes[idempotencyHash] = now
            true
        }
    }

    override suspend fun checkAndReserveLoopDetection(loopKey: String): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val cutoff = now - config.loopDetectionWindowMillis

        // Clean expired
        loopDetection.entries.removeIf { it.value < cutoff }

        if (loopDetection.containsKey(loopKey)) {
            false
        } else {
            loopDetection[loopKey] = now
            true
        }
    }

    override suspend fun recordSend(
        destinationKey: String,
        conversationId: String,
        idempotencyHash: String,
        loopKey: String,
    ) {
        // No-op for fake - already reserved in checkAndReserve*
    }

    override suspend fun cleanupExpired() = mutex.withLock {
        val now = System.currentTimeMillis()
        val destCutoff = now - config.rateLimitPerDestination.windowMillis
        val convCutoff = now - config.rateLimitPerConversation.windowMillis
        val idempotencyCutoff = now - config.idempotencyWindowMillis
        val loopCutoff = now - config.loopDetectionWindowMillis

        rateLimits.entries.removeIf { it.value.windowStart < destCutoff || it.value.windowStart < convCutoff }
        idempotencyHashes.entries.removeIf { it.value < idempotencyCutoff }
        loopDetection.entries.removeIf { it.value < loopCutoff }
        Unit
    }

    override fun close() {}
}