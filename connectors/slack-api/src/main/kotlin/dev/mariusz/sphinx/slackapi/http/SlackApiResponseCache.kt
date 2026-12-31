package dev.mariusz.sphinx.slackapi.http

import kotlinx.serialization.json.JsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory response cache with explicit TTL and workspace isolation. Callers must decide
 * which read operations are cacheable and invalidate affected keys after mutations.
 * This cache intentionally does not serve stale values after expiry.
 */
class SlackApiResponseCache(
    private val clock: Clock = Clock.systemUTC(),
) {
    private data class CacheKey(val workspaceId: String, val key: String)
    private data class Entry(val value: JsonObject, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<CacheKey, Entry>()

    fun get(workspaceId: String, key: String): JsonObject? {
        requireIdentity(workspaceId, key)
        val cacheKey = CacheKey(workspaceId, key)
        val entry = entries[cacheKey] ?: return null
        if (!entry.expiresAt.isAfter(clock.instant())) {
            entries.remove(cacheKey, entry)
            return null
        }
        return entry.value
    }

    fun put(workspaceId: String, key: String, value: JsonObject, ttl: Duration) {
        requireIdentity(workspaceId, key)
        require(!ttl.isNegative && !ttl.isZero) { "Slack API cache TTL must be positive." }
        entries[CacheKey(workspaceId, key)] = Entry(value, clock.instant().plus(ttl))
    }

    fun invalidate(workspaceId: String, key: String) {
        requireIdentity(workspaceId, key)
        entries.remove(CacheKey(workspaceId, key))
    }

    fun invalidateWorkspace(workspaceId: String) {
        require(workspaceId.isNotBlank()) { "Slack workspace ID is required." }
        entries.keys.removeIf { it.workspaceId == workspaceId }
    }

    fun clear() {
        entries.clear()
    }

    private fun requireIdentity(workspaceId: String, key: String) {
        require(workspaceId.isNotBlank()) { "Slack workspace ID is required for cache access." }
        require(key.isNotBlank()) { "Slack API cache key cannot be blank." }
    }
}
