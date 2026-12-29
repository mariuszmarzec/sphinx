package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry
import dev.mariusz.sphinx.connectors.slack.SlackUserMatchField
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SqliteSlackUserDirectoryStoreTest {
    @Test
    fun `user directory survives restart and searches id display name and username`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-user-directory").resolve("inbox.db")
        val now = Instant.parse("2026-12-29T10:00:00Z")
        val first = SqliteSlackUserDirectoryStore(database)
        try {
            first.upsert(
                listOf(
                    SlackUserDirectoryEntry(
                        workspaceId = "T012345",
                        userId = "U012345",
                        displayName = "MarcuTester",
                        realName = "Marcus Tester",
                        username = "marcus.tester",
                        isBot = false,
                        firstSeenAt = now,
                        lastSeenAt = now,
                        updatedAt = now,
                    ),
                ),
            )
        } finally {
            first.close()
        }

        val restarted = SqliteSlackUserDirectoryStore(database)
        try {
            assertEquals("U012345", restarted.search("T012345", "U012345").single().user.userId)
            val byDisplayName = restarted.search("T012345", "marcutester").single()
            assertEquals("U012345", byDisplayName.user.userId)
            assertTrue(SlackUserMatchField.DISPLAY_NAME in byDisplayName.matchedFields)
            assertEquals("U012345", restarted.search("T012345", "marcus.tester").single().user.userId)
            assertTrue(restarted.search("T999999", "MarcuTester").isEmpty())
        } finally {
            restarted.close()
        }
    }

    @Test
    fun `partial observations do not erase previously indexed identity fields`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-user-directory-merge").resolve("inbox.db")
        val store = SqliteSlackUserDirectoryStore(database)
        val firstSeen = Instant.parse("2026-12-29T09:00:00Z")
        val later = Instant.parse("2026-12-29T10:00:00Z")
        try {
            store.upsert(
                listOf(
                    SlackUserDirectoryEntry(
                        workspaceId = "T012345",
                        userId = "U012345",
                        displayName = "MarcuTester",
                        username = "marcus",
                        firstSeenAt = firstSeen,
                        lastSeenAt = firstSeen,
                        updatedAt = firstSeen,
                    ),
                ),
            )
            store.upsert(
                listOf(
                    SlackUserDirectoryEntry(
                        workspaceId = "T012345",
                        userId = "U012345",
                        firstSeenAt = later,
                        lastSeenAt = later,
                        updatedAt = later,
                    ),
                ),
            )

            val user = store.search("T012345", "U012345").single().user
            assertEquals("MarcuTester", user.displayName)
            assertEquals("marcus", user.username)
            assertEquals(firstSeen, user.firstSeenAt)
            assertEquals(later, user.lastSeenAt)
        } finally {
            store.close()
        }
    }

    @Test
    fun `ambiguous display names return every matching user`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-user-directory-ambiguous").resolve("inbox.db")
        val store = SqliteSlackUserDirectoryStore(database)
        val now = Instant.parse("2026-12-29T10:00:00Z")
        try {
            store.upsert(
                listOf("U000001", "U000002").map { id ->
                    SlackUserDirectoryEntry(
                        workspaceId = "T012345",
                        userId = id,
                        displayName = "Alex",
                        firstSeenAt = now,
                        lastSeenAt = now,
                        updatedAt = now,
                    )
                },
            )
            assertEquals(setOf("U000001", "U000002"), store.search("T012345", "Alex").map { it.user.userId }.toSet())
        } finally {
            store.close()
        }
    }
}
