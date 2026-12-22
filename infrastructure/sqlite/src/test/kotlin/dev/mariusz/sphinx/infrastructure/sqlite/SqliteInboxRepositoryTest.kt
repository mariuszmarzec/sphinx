package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
            val itemId = requireNotNull(firstRun.findInboxItemId(message()))
            val item = firstRun.getInboxItems().single()
            assertEquals(item.id, itemId)
            firstRun.updateStatus(itemId, InboxStatus.NEEDS_REPLY)
            assertTrue(firstRun.saveSuggestedReplyIfUnanswered(itemId, "I will review this today."))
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

    @Test
    fun `automatic reply draft cannot overwrite an Inbox item already marked replied`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-no-clobber").resolve("inbox.db")
        val repository = SqliteInboxRepository(database)
        try {
            assertTrue(repository.addIncomingMessage(message()))
            val itemId = requireNotNull(repository.findInboxItemId(message()))
            repository.updateStatus(itemId, InboxStatus.REPLIED)

            assertFalse(repository.saveSuggestedReplyIfUnanswered(itemId, "Stale automatic suggestion."))

            val item = repository.getInboxItems().single()
            assertEquals(InboxStatus.REPLIED, item.status)
            assertNull(item.suggestedReply)
        } finally {
            repository.close()
        }
    }

    @Test
    fun `automatic reply draft does not overwrite an existing operator draft`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-existing-draft").resolve("inbox.db")
        val repository = SqliteInboxRepository(database)
        try {
            assertTrue(repository.addIncomingMessage(message()))
            val itemId = requireNotNull(repository.findInboxItemId(message()))
            repository.saveSuggestedReply(itemId, "Operator-authored draft.")

            assertFalse(repository.saveSuggestedReplyIfUnanswered(itemId, "Stale automatic suggestion."))

            val item = repository.getInboxItems().single()
            assertEquals(InboxStatus.DRAFTED, item.status)
            assertEquals("Operator-authored draft.", item.suggestedReply)
        } finally {
            repository.close()
        }
    }

    @Test
    fun `sidebar metadata migrates and survives inbox restart`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-sidebar-migration").resolve("inbox.db")
        DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE inbox_items (
                        id TEXT PRIMARY KEY,
                        source TEXT NOT NULL,
                        source_message_id TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        conversation_name TEXT,
                        conversation_kind TEXT NOT NULL,
                        sender_id TEXT NOT NULL,
                        sender_display_name TEXT NOT NULL,
                        message_text TEXT NOT NULL,
                        sent_at TEXT NOT NULL,
                        collected_at TEXT NOT NULL,
                        permalink TEXT,
                        thread_root_message_id TEXT,
                        mentioned_current_user INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL,
                        priority TEXT NOT NULL,
                        suggested_reply TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    INSERT INTO inbox_items (
                        id, source, source_message_id, conversation_id, conversation_name,
                        conversation_kind, sender_id, sender_display_name, message_text,
                        sent_at, collected_at, permalink, thread_root_message_id,
                        mentioned_current_user, status, priority, suggested_reply, created_at, updated_at
                    ) VALUES (
                        'legacy-item', 'SLACK', '1712345678.000099', 'C-OPS-TEST', 'release',
                        'PUBLIC_CHANNEL', 'U-OPS-TEST', 'Alex', 'Legacy inbox message',
                        '2026-11-18T16:00:00Z', '2026-11-18T16:00:05Z',
                        'https://example.invalid/message/1712345678.000099', NULL,
                        0, 'NEW', 'NORMAL', NULL,
                        '2026-11-18T16:00:05Z', '2026-11-18T16:00:05Z'
                    )
                    """.trimIndent(),
                )
            }
        }

        val migrated = SqliteInboxRepository(database)
        try {
            val legacy = migrated.getInboxItems().single()
            assertEquals("Legacy inbox message", legacy.message.text)
            assertNull(legacy.message.conversation.isStarred)
            assertNull(legacy.message.conversation.sectionId)

            val template = message()
            val taggedMessage = template.copy(
                id = MessageId("1712345678.000101"),
                conversation = template.conversation.copy(
                    isStarred = true,
                    sectionId = "SECTION-STARRED",
                ),
            )
            assertTrue(migrated.addIncomingMessage(taggedMessage))
            val unstarredMessage = template.copy(
                id = MessageId("1712345678.000102"),
                conversation = template.conversation.copy(
                    isStarred = false,
                    sectionId = "SECTION-CHANNELS",
                ),
            )
            assertTrue(migrated.addIncomingMessage(unstarredMessage))
        } finally {
            migrated.close()
        }

        val restarted = SqliteInboxRepository(database)
        try {
            val messagesById = restarted.getInboxItems().associateBy { it.message.id.value }
            val legacy = messagesById.getValue("1712345678.000099")
            assertEquals("Legacy inbox message", legacy.message.text)
            assertNull(legacy.message.conversation.isStarred)
            assertNull(legacy.message.conversation.sectionId)

            val tagged = messagesById.getValue("1712345678.000101")
            assertEquals(true, tagged.message.conversation.isStarred)
            assertEquals("SECTION-STARRED", tagged.message.conversation.sectionId)

            val unstarred = messagesById.getValue("1712345678.000102")
            assertEquals(false, unstarred.message.conversation.isStarred)
            assertEquals("SECTION-CHANNELS", unstarred.message.conversation.sectionId)
        } finally {
            restarted.close()
        }
    }

    @Test
    fun `conditional automatic draft transition works on a legacy schema database`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-inbox-legacy-draft").resolve("inbox.db")
        DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE inbox_items (
                        id TEXT PRIMARY KEY,
                        source TEXT NOT NULL,
                        source_message_id TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        conversation_name TEXT,
                        conversation_kind TEXT NOT NULL,
                        sender_id TEXT NOT NULL,
                        sender_display_name TEXT NOT NULL,
                        message_text TEXT NOT NULL,
                        sent_at TEXT NOT NULL,
                        collected_at TEXT NOT NULL,
                        permalink TEXT,
                        thread_root_message_id TEXT,
                        mentioned_current_user INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL,
                        priority TEXT NOT NULL,
                        suggested_reply TEXT,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    INSERT INTO inbox_items (
                        id, source, source_message_id, conversation_id, conversation_name,
                        conversation_kind, sender_id, sender_display_name, message_text,
                        sent_at, collected_at, permalink, thread_root_message_id,
                        mentioned_current_user, status, priority, suggested_reply, created_at, updated_at
                    ) VALUES (
                        'legacy-new-item', 'SLACK', '1712345678.000201', 'C-OPS-TEST', 'release',
                        'PUBLIC_CHANNEL', 'U-OPS-TEST', 'Alex', 'Legacy new item',
                        '2026-11-18T16:00:00Z', '2026-11-18T16:00:05Z',
                        'https://example.invalid/message/1712345678000201', NULL,
                        0, 'NEW', 'NORMAL', NULL,
                        '2026-11-18T16:00:05Z', '2026-11-18T16:00:05Z'
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    INSERT INTO inbox_items (
                        id, source, source_message_id, conversation_id, conversation_name,
                        conversation_kind, sender_id, sender_display_name, message_text,
                        sent_at, collected_at, permalink, thread_root_message_id,
                        mentioned_current_user, status, priority, suggested_reply, created_at, updated_at
                    ) VALUES (
                        'legacy-replied-item', 'SLACK', '1712345678.000202', 'C-OPS-TEST', 'release',
                        'PUBLIC_CHANNEL', 'U-OPS-TEST', 'Alex', 'Legacy replied item',
                        '2026-11-18T16:00:00Z', '2026-11-18T16:00:05Z',
                        'https://example.invalid/message/1712345678000202', NULL,
                        0, 'REPLIED', 'NORMAL', 'Already sent manually.',
                        '2026-11-18T16:00:05Z', '2026-11-18T16:00:05Z'
                    )
                    """.trimIndent(),
                )
            }
        }

        val migrated = SqliteInboxRepository(database)
        try {
            assertTrue(
                migrated.saveSuggestedReplyIfUnanswered(InboxItemId("legacy-new-item"), "I will review this today."),
                "A NEW legacy-schema item must accept the conditional draft transition",
            )
            val drafted = migrated.getInboxItems().first { it.id.value == "legacy-new-item" }
            assertEquals(InboxStatus.DRAFTED, drafted.status)
            assertEquals("I will review this today.", drafted.suggestedReply)

            assertFalse(
                migrated.saveSuggestedReplyIfUnanswered(InboxItemId("legacy-replied-item"), "Stale automatic suggestion."),
                "A REPLIED legacy-schema item must reject the conditional draft transition",
            )
            val replied = migrated.getInboxItems().first { it.id.value == "legacy-replied-item" }
            assertEquals(InboxStatus.REPLIED, replied.status)
            assertEquals("Already sent manually.", replied.suggestedReply)
        } finally {
            migrated.close()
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
