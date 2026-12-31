package dev.mariusz.sphinx.slackapi.http

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Bounded TTL cache for explicitly opted-in, read-only Slack Web API calls.
 * Cache identity includes the workspace/account key and canonical request JSON.
 */
class SlackApiResponseCache(
    private val clock: Clock = Clock.systemUTC(),
    private val maxEntries: Int = 256,
) {
    private data class Entry(
        val body: JsonObject,
        val expiresAt: Instant,
    )

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    init {
        require(maxEntries > 0) { "Slack API cache capacity must be positive." }
    }

    @Synchronized
    fun get(workspaceKey: String, method: String, parameters: JsonObject): JsonObject? {
        val key = key(workspaceKey, method, parameters)
        val entry = entries[key] ?: return null
        if (!entry.expiresAt.isAfter(clock.instant())) {
            entries.remove(key)
            return null
        }
        return entry.body
    }

    @Synchronized
    fun put(
        workspaceKey: String,
        method: String,
        parameters: JsonObject,
        body: JsonObject,
        ttl: Duration,
    ) {
        require(workspaceKey.isNotBlank())
        require(method.isNotBlank())
        require(!ttl.isNegative && !ttl.isZero)
        entries[key(workspaceKey, method, parameters)] = Entry(body, clock.instant().plus(ttl))
        trimToCapacity()
    }

    @Synchronized
    fun invalidateWorkspace(workspaceKey: String) {
        val prefix = "$workspaceKey\u0000"
        entries.keys.removeIf { it.startsWith(prefix) }
    }

    @Synchronized
    fun invalidateMethod(workspaceKey: String, method: String) {
        val prefix = "$workspaceKey\u0000$method\u0000"
        entries.keys.removeIf { it.startsWith(prefix) }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int {
        purgeExpired()
        return entries.size
    }

    private fun trimToCapacity() {
        purgeExpired()
        while (entries.size > maxEntries) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun purgeExpired() {
        val now = clock.instant()
        entries.entries.removeIf { !it.value.expiresAt.isAfter(now) }
    }

    private fun key(workspaceKey: String, method: String, parameters: JsonObject): String =
        "$workspaceKey\u0000$method\u0000${canonical(parameters)}"

    private fun canonical(element: JsonElement): String = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap()).let { sorted ->
            sorted.entries.joinToString(",", "{", "}") { (key, value) ->
                "${key.toJsonString()}:${canonical(value)}"
            }
        }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
        else -> element.toString()
    }

    private fun String.toJsonString(): String =
        kotlinx.serialization.json.JsonPrimitive(this).toString()
}
