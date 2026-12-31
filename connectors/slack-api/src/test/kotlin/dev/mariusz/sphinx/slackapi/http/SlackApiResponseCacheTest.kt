package dev.mariusz.sphinx.slackapi.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SlackApiResponseCacheTest {
    @Test
    fun cacheIsWorkspaceScopedAndCanonicalizesObjectMemberOrder() {
        val clock = MutableClock(Instant.parse("2026-12-31T00:00:00Z"))
        val cache = SlackApiResponseCache(clock, maxEntries = 8)
        val firstParams = Json.parseToJsonElement("""{"limit":100,"types":"public_channel"}""").jsonObject
        val reorderedParams = Json.parseToJsonElement("""{"types":"public_channel","limit":100}""").jsonObject
        val body = Json.parseToJsonElement("""{"ok":true,"channels":[]}""").jsonObject

        cache.put("T123:U456", "conversations.list", firstParams, body, Duration.ofMinutes(1))

        assertEquals(body, cache.get("T123:U456", "conversations.list", reorderedParams))
        assertNull(cache.get("T999:U888", "conversations.list", firstParams))
    }

    @Test
    fun cacheExpiresAndSupportsWorkspaceAndMethodInvalidation() {
        val clock = MutableClock(Instant.parse("2026-12-31T00:00:00Z"))
        val cache = SlackApiResponseCache(clock, maxEntries = 8)
        val params = Json.parseToJsonElement("""{"limit":10}""").jsonObject
        val body = Json.parseToJsonElement("""{"ok":true}""").jsonObject

        cache.put("T123:U456", "users.list", params, body, Duration.ofSeconds(5))
        cache.put("T123:U456", "conversations.list", params, body, Duration.ofMinutes(1))
        cache.invalidateMethod("T123:U456", "users.list")
        assertNull(cache.get("T123:U456", "users.list", params))
        assertEquals(body, cache.get("T123:U456", "conversations.list", params))

        clock.advance(Duration.ofMinutes(2))
        assertNull(cache.get("T123:U456", "conversations.list", params))
        assertEquals(0, cache.size())
    }

    @Test
    fun cacheEvictsLeastRecentlyUsedEntryWhenAtCapacity() {
        val cache = SlackApiResponseCache(maxEntries = 2)
        val first = Json.parseToJsonElement("""{"id":"one"}""").jsonObject
        val second = Json.parseToJsonElement("""{"id":"two"}""").jsonObject
        val third = Json.parseToJsonElement("""{"id":"three"}""").jsonObject
        val body = Json.parseToJsonElement("""{"ok":true}""").jsonObject
        val ttl = Duration.ofMinutes(1)

        cache.put("T123:U456", "users.info", first, body, ttl)
        cache.put("T123:U456", "users.info", second, body, ttl)
        cache.get("T123:U456", "users.info", first)
        cache.put("T123:U456", "users.info", third, body, ttl)

        assertEquals(body, cache.get("T123:U456", "users.info", first))
        assertNull(cache.get("T123:U456", "users.info", second))
        assertEquals(body, cache.get("T123:U456", "users.info", third))
    }

    private class MutableClock(
        private var current: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
        fun advance(duration: Duration) { current = current.plus(duration) }
    }
}
