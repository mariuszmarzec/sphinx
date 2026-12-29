package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry
import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryStore
import dev.mariusz.sphinx.connectors.slack.SlackUserMatchField
import dev.mariusz.sphinx.connectors.slack.SlackUserSearchMatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types
import java.time.Instant

class SqliteSlackUserDirectoryStore(databasePath: Path) : SlackUserDirectoryStore, AutoCloseable {
    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        initializeSqliteConnection(connection) { database ->
            database.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS slack_user_directory (
                        workspace_id TEXT NOT NULL,
                        user_id TEXT NOT NULL,
                        display_name TEXT,
                        real_name TEXT,
                        username TEXT,
                        is_bot INTEGER,
                        is_deleted INTEGER,
                        is_restricted INTEGER,
                        first_seen_at TEXT NOT NULL,
                        last_seen_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL,
                        PRIMARY KEY (workspace_id, user_id)
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "CREATE INDEX IF NOT EXISTS idx_slack_user_directory_names " +
                        "ON slack_user_directory(workspace_id, display_name, real_name, username)",
                )
            }
        }
    }

    override suspend fun upsert(entries: List<SlackUserDirectoryEntry>) = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext
        mutex.withLock {
            connection.prepareStatement(
                """
                INSERT INTO slack_user_directory (
                    workspace_id, user_id, display_name, real_name, username,
                    is_bot, is_deleted, is_restricted, first_seen_at, last_seen_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(workspace_id, user_id) DO UPDATE SET
                    display_name = COALESCE(excluded.display_name, slack_user_directory.display_name),
                    real_name = COALESCE(excluded.real_name, slack_user_directory.real_name),
                    username = COALESCE(excluded.username, slack_user_directory.username),
                    is_bot = COALESCE(excluded.is_bot, slack_user_directory.is_bot),
                    is_deleted = COALESCE(excluded.is_deleted, slack_user_directory.is_deleted),
                    is_restricted = COALESCE(excluded.is_restricted, slack_user_directory.is_restricted),
                    last_seen_at = MAX(slack_user_directory.last_seen_at, excluded.last_seen_at),
                    updated_at = excluded.updated_at
                """.trimIndent(),
            ).use { statement ->
                connection.autoCommit = false
                try {
                    entries.forEach { entry ->
                        statement.setString(1, entry.workspaceId)
                        statement.setString(2, entry.userId)
                        statement.setString(3, entry.displayName)
                        statement.setString(4, entry.realName)
                        statement.setString(5, entry.username)
                        statement.setNullableBoolean(6, entry.isBot)
                        statement.setNullableBoolean(7, entry.isDeleted)
                        statement.setNullableBoolean(8, entry.isRestricted)
                        statement.setString(9, entry.firstSeenAt.toString())
                        statement.setString(10, entry.lastSeenAt.toString())
                        statement.setString(11, entry.updatedAt.toString())
                        statement.addBatch()
                    }
                    statement.executeBatch()
                    connection.commit()
                } catch (error: Throwable) {
                    connection.rollback()
                    throw error
                } finally {
                    connection.autoCommit = true
                }
            }
        }
    }

    override suspend fun search(
        workspaceId: String,
        query: String,
        limit: Int,
    ): List<SlackUserSearchMatch> = withContext(Dispatchers.IO) {
        require(workspaceId.isNotBlank())
        require(query.isNotBlank())
        require(limit in 1..100)
        mutex.withLock {
            val rows = connection.prepareStatement(
                """
                SELECT * FROM slack_user_directory
                WHERE workspace_id = ?
                  AND (user_id = ? OR lower(display_name) = lower(?) OR lower(real_name) = lower(?)
                       OR lower(username) = lower(?) OR lower(display_name) LIKE lower(?)
                       OR lower(real_name) LIKE lower(?) OR lower(username) LIKE lower(?))
                """.trimIndent(),
            ).use { statement ->
                val pattern = "%$query%"
                statement.setString(1, workspaceId)
                statement.setString(2, query)
                statement.setString(3, query)
                statement.setString(4, query)
                statement.setString(5, query)
                statement.setString(6, pattern)
                statement.setString(7, pattern)
                statement.setString(8, pattern)
                statement.executeQuery().use { result ->
                    buildList {
                        while (result.next()) {
                            val entry = result.toEntry()
                            val fields = buildSet {
                                if (entry.userId.equals(query, true)) add(SlackUserMatchField.USER_ID)
                                if (entry.displayName?.equals(query, true) == true) add(SlackUserMatchField.DISPLAY_NAME)
                                if (entry.realName?.equals(query, true) == true) add(SlackUserMatchField.REAL_NAME)
                                if (entry.username?.equals(query, true) == true) add(SlackUserMatchField.USERNAME)
                                if (entry.displayName?.contains(query, true) == true) add(SlackUserMatchField.DISPLAY_NAME)
                                if (entry.realName?.contains(query, true) == true) add(SlackUserMatchField.REAL_NAME)
                                if (entry.username?.contains(query, true) == true) add(SlackUserMatchField.USERNAME)
                            }
                            val exactId = SlackUserMatchField.USER_ID in fields
                            val exactName = fields.any { it != SlackUserMatchField.USER_ID } &&
                                listOf(entry.displayName, entry.realName, entry.username).any { it?.equals(query, true) == true }
                            val prefix = listOf(entry.displayName, entry.realName, entry.username)
                                .any { it?.startsWith(query, true) == true }
                            val matchType = when {
                                exactId -> "EXACT_ID"
                                exactName -> "EXACT_NAME"
                                prefix -> "PREFIX"
                                else -> "SUBSTRING"
                            }
                            add(SlackUserSearchMatch(entry, fields, matchType))
                        }
                    }
                }
            }
            rows.sortedWith(
                compareBy<SlackUserSearchMatch> {
                    when (it.matchType) { "EXACT_ID" -> 0; "EXACT_NAME" -> 1; "PREFIX" -> 2; else -> 3 }
                }.thenBy { it.user.displayName.orEmpty().lowercase() }.thenBy { it.user.userId },
            ).take(limit)
        }
    }

    override fun close() { connection.close() }

    private fun java.sql.PreparedStatement.setNullableBoolean(index: Int, value: Boolean?) {
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, if (value) 1 else 0)
    }

    private fun java.sql.ResultSet.toEntry() = SlackUserDirectoryEntry(
        workspaceId = getString("workspace_id"),
        userId = getString("user_id"),
        displayName = getString("display_name"),
        realName = getString("real_name"),
        username = getString("username"),
        isBot = getNullableBoolean("is_bot"),
        isDeleted = getNullableBoolean("is_deleted"),
        isRestricted = getNullableBoolean("is_restricted"),
        firstSeenAt = Instant.parse(getString("first_seen_at")),
        lastSeenAt = Instant.parse(getString("last_seen_at")),
        updatedAt = Instant.parse(getString("updated_at")),
    )

    private fun java.sql.ResultSet.getNullableBoolean(column: String): Boolean? {
        val value = getInt(column)
        return if (wasNull()) null else value != 0
    }
}
