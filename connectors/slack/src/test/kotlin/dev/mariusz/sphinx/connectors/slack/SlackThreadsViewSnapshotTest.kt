package dev.mariusz.sphinx.connectors.slack

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SlackThreadsViewSnapshotTest {
    @Test
    fun `global navigation and per-thread unread states remain independent`() {
        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.parse("2026-11-21T12:00:00Z"),
            navigationUnreadState = SlackUnreadState.UNREAD,
            entries = listOf(
                SlackThreadListEntrySnapshot(
                    conversationId = "C1234567",
                    conversationName = "engineering",
                    rootMessageTs = "1795260000.000100",
                    unreadState = SlackUnreadState.READ,
                ),
            ),
        )

        assertEquals(SlackUnreadState.UNREAD, snapshot.navigationUnreadState)
        assertEquals(SlackUnreadState.READ, snapshot.entries.single().unreadState)
    }

    @Test
    fun `unobserved unread state defaults to unknown rather than read`() {
        val entry = SlackThreadListEntrySnapshot(
            conversationId = "C1234567",
            conversationName = null,
            rootMessageTs = "1795260000.000100",
        )
        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.parse("2026-11-21T12:00:00Z"),
            entries = listOf(entry),
        )

        assertEquals(SlackUnreadState.UNKNOWN, snapshot.navigationUnreadState)
        assertEquals(SlackUnreadState.UNKNOWN, entry.unreadState)
        assertEquals(null, snapshot.hasMore)
    }

    @Test
    fun `duplicate observations of a root thread are removed without changing order`() {
        val first = entry("C1234567", "1795260000.000100", "first")
        val duplicate = entry("C1234567", "1795260000.000100", "duplicate")
        val second = entry("D1234567", "1795260001.000100", "second")
        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.parse("2026-11-21T12:00:00Z"),
            entries = listOf(first, duplicate, second),
        )

        assertEquals(listOf(first, second), snapshot.distinctEntries())
    }

    @Test
    fun `duplicate root observations with conflicting unread states collapse to unknown`() {
        val readThenUnread = entry("C1234567", "1795260000.000100", "read").copy(
            unreadState = SlackUnreadState.READ,
        )
        val unreadThenRead = entry("C1234567", "1795260000.000100", "unread").copy(
            unreadState = SlackUnreadState.UNREAD,
        )
        val readThenUnknown = entry("D1234567", "1795260001.000100", "read").copy(
            unreadState = SlackUnreadState.READ,
        )
        val unknownThenRead = entry("D1234567", "1795260001.000100", "unknown").copy(
            unreadState = SlackUnreadState.UNKNOWN,
        )
        val consistentlyRead = entry("E1234567", "1795260002.000100", "read").copy(
            unreadState = SlackUnreadState.READ,
        )
        val duplicateRead = entry("E1234567", "1795260002.000100", "duplicate").copy(
            unreadState = SlackUnreadState.READ,
        )

        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.parse("2026-11-21T12:00:00Z"),
            entries = listOf(
                readThenUnread,
                unreadThenRead,
                readThenUnknown,
                unknownThenRead,
                consistentlyRead,
                duplicateRead,
            ),
        )

        val distinct = snapshot.distinctEntries()
        assertEquals(listOf("C1234567", "D1234567", "E1234567"), distinct.map { it.conversationId })
        assertEquals(SlackUnreadState.UNKNOWN, distinct[0].unreadState)
        assertEquals(SlackUnreadState.UNKNOWN, distinct[1].unreadState)
        assertEquals(SlackUnreadState.READ, distinct[2].unreadState)
        // Keep first-seen metadata/order while forcing ambiguous state to UNKNOWN.
        assertEquals("read", distinct[0].conversationName)
        assertEquals("read", distinct[1].conversationName)
    }

    @Test
    fun `same root timestamp in another conversation is a different thread`() {
        val first = entry("C1234567", "1795260000.000100", "channel")
        val second = entry("D1234567", "1795260000.000100", "dm")
        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.parse("2026-11-21T12:00:00Z"),
            entries = listOf(first, second),
        )

        assertEquals(listOf(first, second), snapshot.distinctEntries())
    }

    @Test
    fun `invalid thread identity and negative reply count are rejected`() {
        assertFailsWith<IllegalArgumentException> {
            entry("", "1795260000.000100", "invalid")
        }
        assertFailsWith<IllegalArgumentException> {
            SlackThreadListEntrySnapshot(
                conversationId = "C1234567",
                conversationName = null,
                rootMessageTs = "1795260000.000100",
                replyCount = -1,
            )
        }
    }

    private fun entry(conversationId: String, rootTs: String, name: String) =
        SlackThreadListEntrySnapshot(
            conversationId = conversationId,
            conversationName = name,
            rootMessageTs = rootTs,
        )
}
