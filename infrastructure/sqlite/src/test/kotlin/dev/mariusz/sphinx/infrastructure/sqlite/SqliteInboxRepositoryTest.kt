package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqliteInboxRepositoryTest {
    @Test
    fun `inbox message survives restart and is deduplicated`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-restart").resolve("inbox.db")

        val firstRun = SqliteInboxRepository(database)
        try {
            assertTrue(firstRun.addIncomingMessage(message()))
            assertEquals(1, firstRun.getInboxItems().size)
        } finally {
            firstRun.close()
        }

        val restarted = SqliteInboxRepository(database)
        try {
            assertFalse(restarted.addIncomingMessage(message()))
            val items = restarted.getInboxItems()
            assertEquals(1, items.size)
            assertEquals("Please review the release notes.", items.single().message.text)
        } finally {
            restarted.close()
        }
    }

    @Test
    fun `Inbox status and suggested reply survive restart`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-state-restart").resolve("inbox.db")
        val firstRun = SqliteInboxRepository(database)
        try {
            assertTrue(firstRun.addIncomingMessage(message()))
            val item = firstRun.getInboxItems().single()
            firstRun.updateStatus(item.id, InboxStatus.NEEDS_REPLY)
            firstRun.saveSuggestedReply(item.id, "I will review this today.")
        } finally {
            firstRun.close()
        }

        val restarted = SqliteInboxRepository(database)
        try {
            val item = restarted.getInboxItems().single()
            assertEquals(InboxStatus.DRAFTED, item.status)
            assertEquals("I will review this today.", item.suggestedReply)
        } finally {
            restarted.close()
        }
    }

    private fun message() = IncomingMessage(
        id = MessageId("1712345678.000100"),
        source = MessageSourceType.SLACK,
        conversation = ConversationReference(
            id = ConversationId("C-OPS-TEST"),
            name = "release",
            kind = ConversationKind.PUBLIC_CHANNEL,
        ),
        sender = Person(PersonId("U-OPS-TEST"), "Alex"),
        text = "Please review the release notes.",
        sentAt = Instant.parse("2026-11-18T16:00:00Z"),
        collectedAt = Instant.parse("2026-11-18T16:00:05Z"),
        permalink = "https://example.invalid/message/1712345678.000100",
    )
}
