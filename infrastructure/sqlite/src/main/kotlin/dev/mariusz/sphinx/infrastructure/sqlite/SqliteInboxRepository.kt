package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.InboxRepository
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessagePriority
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.Types
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

class SqliteInboxRepository(databasePath: Path) : InboxRepository, AutoCloseable {
    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let { createPrivateDirectory(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        initializeSqliteConnection(connection) { database ->
            database.createStatement().use { statement ->
                statement.execute(CREATE_TABLE_SQL)
                ensureColumn(database, "conversation_is_starred", "INTEGER")
                ensureColumn(database, "conversation_section_id", "TEXT")
                statement.execute(CREATE_UNIQUE_INDEX_SQL)
                statement.execute(CREATE_STATUS_INDEX_SQL)
            }
            restrictFilePermissions(absolutePath)
        }
    }

    override suspend fun addIncomingMessage(message: IncomingMessage): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val sql = """
                INSERT OR IGNORE INTO inbox_items (
                    id, source, source_message_id,
                    conversation_id, conversation_name, conversation_kind,
                    sender_id, sender_display_name, message_text,
                    sent_at, collected_at, permalink, thread_root_message_id,
                    mentioned_current_user, status, priority, suggested_reply,
                    conversation_is_starred, conversation_section_id, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()

            connection.prepareStatement(sql).use { statement ->
                val now = message.collectedAt.toString()
                statement.setString(1, UUID.randomUUID().toString())
                statement.setString(2, message.source.name)
                statement.setString(3, message.id.value)
                statement.setString(4, message.conversation.id.value)
                statement.setString(5, message.conversation.name)
                statement.setString(6, message.conversation.kind.name)
                statement.setString(7, message.sender.id.value)
                statement.setString(8, message.sender.displayName)
                statement.setString(9, message.text)
                statement.setString(10, message.sentAt.toString())
                statement.setString(11, message.collectedAt.toString())
                statement.setString(12, message.permalink)
                statement.setString(13, message.threadRootMessageId?.value)
                statement.setInt(14, if (message.mentionedCurrentUser) 1 else 0)
                statement.setString(15, InboxStatus.NEW.name)
                statement.setString(16, MessagePriority.NORMAL.name)
                statement.setString(17, null)
                message.conversation.isStarred?.let { statement.setInt(18, if (it) 1 else 0) }
                    ?: statement.setNull(18, Types.INTEGER)
                statement.setString(19, message.conversation.sectionId)
                statement.setString(20, now)
                statement.setString(21, now)
                statement.executeUpdate() == 1
            }
        }
    }

    override suspend fun findInboxItemId(message: IncomingMessage): InboxItemId? = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                """
                SELECT id FROM inbox_items
                WHERE source = ? AND conversation_id = ? AND source_message_id = ?
                LIMIT 1
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, message.source.name)
                statement.setString(2, message.conversation.id.value)
                statement.setString(3, message.id.value)
                statement.executeQuery().use { result ->
                    if (result.next()) InboxItemId(result.getString("id")) else null
                }
            }
        }
    }

    override suspend fun getInboxItems(): List<InboxItem> = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                "SELECT * FROM inbox_items ORDER BY sent_at DESC, id DESC",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) add(result.toInboxItem())
                    }
                }
            }
        }
    }

    override suspend fun updateStatus(id: InboxItemId, status: InboxStatus) = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                "UPDATE inbox_items SET status = ?, updated_at = ? WHERE id = ?",
            ).use { statement ->
                statement.setString(1, status.name)
                statement.setString(2, Instant.now().toString())
                statement.setString(3, id.value)
                statement.executeUpdate()
            }
        }
        Unit
    }

    override suspend fun saveSuggestedReply(id: InboxItemId, reply: String?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                "UPDATE inbox_items SET suggested_reply = ?, status = ?, updated_at = ? WHERE id = ?",
            ).use { statement ->
                statement.setString(1, reply)
                statement.setString(
                    2,
                    if (reply.isNullOrBlank()) InboxStatus.NEEDS_REPLY.name else InboxStatus.DRAFTED.name,
                )
                statement.setString(3, Instant.now().toString())
                statement.setString(4, id.value)
                statement.executeUpdate()
            }
        }
        Unit
    }

    override suspend fun saveSuggestedReplyIfUnanswered(
        id: InboxItemId,
        reply: String?,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                """
                UPDATE inbox_items
                SET suggested_reply = ?, status = ?, updated_at = ?
                WHERE id = ? AND status IN (?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, reply)
                statement.setString(
                    2,
                    if (reply.isNullOrBlank()) InboxStatus.NEEDS_REPLY.name else InboxStatus.DRAFTED.name,
                )
                statement.setString(3, Instant.now().toString())
                statement.setString(4, id.value)
                statement.setString(5, InboxStatus.NEW.name)
                statement.setString(6, InboxStatus.NEEDS_REPLY.name)
                statement.executeUpdate() == 1
            }
        }
    }

    override fun close() {
        connection.close()
    }

    private fun ResultSet.toInboxItem(): InboxItem {
        val starredValue = getInt("conversation_is_starred")
        val isStarred = if (wasNull()) null else starredValue == 1
        val sectionId = getString("conversation_section_id")
        val message = IncomingMessage(
            id = MessageId(getString("source_message_id")),
            source = MessageSourceType.valueOf(getString("source")),
            conversation = ConversationReference(
                id = ConversationId(getString("conversation_id")),
                name = getString("conversation_name"),
                kind = ConversationKind.valueOf(getString("conversation_kind")),
                isStarred = isStarred,
                sectionId = sectionId,
            ),
            sender = Person(
                id = PersonId(getString("sender_id")),
                displayName = getString("sender_display_name"),
            ),
            text = getString("message_text"),
            sentAt = Instant.parse(getString("sent_at")),
            collectedAt = Instant.parse(getString("collected_at")),
            permalink = getString("permalink"),
            threadRootMessageId = getString("thread_root_message_id")?.let(::MessageId),
            mentionedCurrentUser = getInt("mentioned_current_user") == 1,
        )

        return InboxItem(
            id = InboxItemId(getString("id")),
            message = message,
            status = InboxStatus.valueOf(getString("status")),
            priority = MessagePriority.valueOf(getString("priority")),
            suggestedReply = getString("suggested_reply"),
            createdAt = Instant.parse(getString("created_at")),
            updatedAt = Instant.parse(getString("updated_at")),
        )
    }

    private companion object {
        const val CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS inbox_items (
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
                updated_at TEXT NOT NULL,
                conversation_is_starred INTEGER,
                conversation_section_id TEXT
            )
        """

        /** Add a nullable metadata column to existing inbox databases exactly once. */
        private fun ensureColumn(connection: Connection, columnName: String, sqlType: String) {
            val existingColumns = connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(inbox_items)").use { result ->
                    buildSet {
                        while (result.next()) add(result.getString("name"))
                    }
                }
            }
            if (columnName !in existingColumns) {
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE inbox_items ADD COLUMN $columnName $sqlType")
                }
            }
        }

        const val CREATE_UNIQUE_INDEX_SQL = """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_inbox_source_message
            ON inbox_items(source, conversation_id, source_message_id)
        """

        const val CREATE_STATUS_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_inbox_status_sent_at
            ON inbox_items(status, sent_at DESC)
        """

        fun createPrivateDirectory(path: Path) {
            Files.createDirectories(path)
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            } catch (_: UnsupportedOperationException) {
                // Windows filesystems use ACLs rather than POSIX permissions.
            }
        }

        fun restrictFilePermissions(path: Path) {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            } catch (_: UnsupportedOperationException) {
                // Windows filesystems use ACLs rather than POSIX permissions.
            }
        }
    }
}
