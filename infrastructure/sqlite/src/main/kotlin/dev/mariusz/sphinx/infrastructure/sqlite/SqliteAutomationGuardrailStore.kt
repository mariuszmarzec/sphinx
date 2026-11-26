package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.GuardrailDenialReason
import dev.mariusz.sphinx.automation.GuardrailReservationRequest
import dev.mariusz.sphinx.automation.GuardrailReservationResult
import dev.mariusz.sphinx.automation.GuardrailStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.Instant
import java.util.UUID

/**
 * SQLite-backed durable automation state. A single IMMEDIATE-style write transaction covers
 * both rate limits, idempotency and inbound/outbound loop correlation. A process-local mutex
 * protects the JDBC connection; a lock-row write serializes independent connections/processes.
 */
class SqliteAutomationGuardrailStore(
    databasePath: Path,
    private val config: AutomationConfig,
) : GuardrailStore {

    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let(::createPrivateDirectory)
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA journal_mode = WAL")
            statement.execute("PRAGMA busy_timeout = 5000")
            executeStatements(statement, CREATE_LOCK_TABLE_SQL)
            statement.execute("INSERT OR IGNORE INTO automation_guardrail_lock(id, version) VALUES (1, 0)")
            executeStatements(statement, CREATE_RATE_LIMIT_TABLE_SQL)
            executeStatements(statement, CREATE_IDEMPOTENCY_TABLE_SQL)
            executeStatements(statement, CREATE_LOOP_DETECTION_TABLE_SQL)
            executeStatements(statement, CREATE_RATE_LIMIT_INDEX_SQL)
            executeStatements(statement, CREATE_IDEMPOTENCY_INDEX_SQL)
            executeStatements(statement, CREATE_LOOP_DETECTION_INDEX_SQL)
        }
        restrictFilePermissions(absolutePath)
    }

    override suspend fun reserve(
        request: GuardrailReservationRequest,
    ): GuardrailReservationResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            val reservationId = UUID.randomUUID().toString()
            val destinationWindowStart = now - config.rateLimitPerDestination.windowMillis
            val conversationWindowStart = now - config.rateLimitPerConversation.windowMillis

            connection.autoCommit = false
            try {
                // Acquire the SQLite writer lock before reading counters. This serializes
                // check-and-reserve even when more than one Sphinx process opens the database.
                connection.prepareStatement(
                    "UPDATE automation_guardrail_lock SET version = version + 1 WHERE id = 1",
                ).use { it.executeUpdate() }

                deleteExpired(now)

                val destinationAllowed = checkAndReserveRateLimitInternal(
                    table = "destination_rate_limits",
                    key = request.destinationKey,
                    now = now,
                    windowStart = destinationWindowStart,
                    maxRequests = config.rateLimitPerDestination.maxRequests,
                )
                val conversationAllowed = checkAndReserveRateLimitInternal(
                    table = "conversation_rate_limits",
                    key = request.conversationId,
                    now = now,
                    windowStart = conversationWindowStart,
                    maxRequests = config.rateLimitPerConversation.maxRequests,
                )
                if (!destinationAllowed || !conversationAllowed) {
                    connection.rollback()
                    return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.RATE_LIMIT_EXCEEDED)
                }

                val idempotencyInserted = connection.prepareStatement(
                    "INSERT OR IGNORE INTO idempotency_hashes(hash, timestamp) VALUES (?, ?)",
                ).use { statement ->
                    statement.setString(1, request.idempotencyHash)
                    statement.setLong(2, now)
                    statement.executeUpdate() == 1
                }
                if (!idempotencyInserted) {
                    connection.rollback()
                    return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.IDEMPOTENCY_VIOLATION)
                }

                val isEcho = connection.prepareStatement(
                    """
                    SELECT 1 FROM automation_loop_correlations
                    WHERE outbound_message_id IN (?, ?)
                      AND (outbound_author_id IS NULL OR outbound_author_id = ?)
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, request.triggerMessageId)
                    statement.setString(2, request.threadRootMessageId ?: "")
                    statement.setString(3, request.triggerAuthorId)
                    statement.executeQuery().use { it.next() }
                }
                if (isEcho) {
                    connection.rollback()
                    return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
                }

                val insertedTrigger = connection.prepareStatement(
                    """
                    INSERT OR IGNORE INTO automation_loop_correlations(
                        reservation_id, trigger_event_id, trigger_message_id,
                        trigger_thread_root_id, trigger_author_id, destination_key, timestamp
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, reservationId)
                    statement.setString(2, request.triggerEventId)
                    statement.setString(3, request.triggerMessageId)
                    statement.setString(4, request.threadRootMessageId)
                    statement.setString(5, request.triggerAuthorId)
                    statement.setString(6, request.destinationKey)
                    statement.setLong(7, now)
                    statement.executeUpdate() == 1
                }
                if (!insertedTrigger) {
                    connection.rollback()
                    return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
                }

                connection.commit()
                GuardrailReservationResult.Reserved(reservationId)
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override suspend fun recordOutbound(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.autoCommit = false
            try {
                connection.prepareStatement(
                    "UPDATE automation_guardrail_lock SET version = version + 1 WHERE id = 1",
                ).use { it.executeUpdate() }
                val updated = connection.prepareStatement(
                    """
                    UPDATE automation_loop_correlations
                    SET outbound_message_id = ?, outbound_author_id = ?
                    WHERE reservation_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, outboundMessageId)
                    statement.setString(2, outboundAuthorId)
                    statement.setString(3, reservationId)
                    statement.executeUpdate()
                }
                check(updated == 1) { "Automation reservation was not found" }
                connection.commit()
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override suspend fun cleanupExpired() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            connection.autoCommit = false
            try {
                connection.prepareStatement(
                    "UPDATE automation_guardrail_lock SET version = version + 1 WHERE id = 1",
                ).use { it.executeUpdate() }
                deleteExpired(now)
                connection.commit()
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override fun close() {
        connection.close()
    }

    private fun deleteExpired(now: Long) {
        val destinationCutoff = now - config.rateLimitPerDestination.windowMillis
        val conversationCutoff = now - config.rateLimitPerConversation.windowMillis
        val idempotencyCutoff = now - config.idempotencyWindowMillis
        val loopCutoff = now - config.loopDetectionWindowMillis

        connection.prepareStatement(
            "DELETE FROM destination_rate_limits WHERE window_start < ?",
        ).use { it.setLong(1, destinationCutoff); it.executeUpdate() }
        connection.prepareStatement(
            "DELETE FROM conversation_rate_limits WHERE window_start < ?",
        ).use { it.setLong(1, conversationCutoff); it.executeUpdate() }
        connection.prepareStatement(
            "DELETE FROM idempotency_hashes WHERE timestamp < ?",
        ).use { it.setLong(1, idempotencyCutoff); it.executeUpdate() }
        connection.prepareStatement(
            "DELETE FROM automation_loop_correlations WHERE timestamp < ?",
        ).use { it.setLong(1, loopCutoff); it.executeUpdate() }
    }

    private fun checkAndReserveRateLimitInternal(
        table: String,
        key: String,
        now: Long,
        windowStart: Long,
        maxRequests: Int,
    ): Boolean {
        val currentWindow = connection.prepareStatement(
            "SELECT window_start, count FROM $table WHERE key = ?",
        ).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { result ->
                if (result.next()) RateLimitWindow(result.getLong("window_start"), result.getInt("count")) else null
            }
        }

        val (newWindowStart, newCount) = when {
            currentWindow == null || currentWindow.windowStart < windowStart -> now to 1
            currentWindow.count >= maxRequests -> return false
            else -> currentWindow.windowStart to currentWindow.count + 1
        }

        connection.prepareStatement(
            """
            INSERT INTO $table(key, window_start, count) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                window_start = excluded.window_start,
                count = excluded.count
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, key)
            statement.setLong(2, newWindowStart)
            statement.setInt(3, newCount)
            statement.executeUpdate()
        }
        return true
    }

    private data class RateLimitWindow(val windowStart: Long, val count: Int)

    private fun executeStatements(statement: Statement, sql: String) {
        sql.split(';')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .forEach { statement.execute(it) }
    }

    private fun createPrivateDirectory(path: Path) {
        Files.createDirectories(path)
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs.
        }
    }

    private fun restrictFilePermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs.
        }
    }

    companion object {
        const val CREATE_LOCK_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS automation_guardrail_lock (
                id INTEGER PRIMARY KEY CHECK(id = 1),
                version INTEGER NOT NULL
            )
        """
        const val CREATE_RATE_LIMIT_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS destination_rate_limits (
                key TEXT PRIMARY KEY,
                window_start INTEGER NOT NULL,
                count INTEGER NOT NULL CHECK(count >= 0)
            );
            CREATE TABLE IF NOT EXISTS conversation_rate_limits (
                key TEXT PRIMARY KEY,
                window_start INTEGER NOT NULL,
                count INTEGER NOT NULL CHECK(count >= 0)
            );
        """
        const val CREATE_IDEMPOTENCY_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS idempotency_hashes (
                hash TEXT PRIMARY KEY,
                timestamp INTEGER NOT NULL
            )
        """
        const val CREATE_LOOP_DETECTION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS automation_loop_correlations (
                reservation_id TEXT PRIMARY KEY,
                trigger_event_id TEXT NOT NULL UNIQUE,
                trigger_message_id TEXT NOT NULL,
                trigger_thread_root_id TEXT,
                trigger_author_id TEXT,
                destination_key TEXT NOT NULL,
                outbound_message_id TEXT UNIQUE,
                outbound_author_id TEXT,
                timestamp INTEGER NOT NULL
            )
        """
        const val CREATE_RATE_LIMIT_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_destination_rate_limits_window
            ON destination_rate_limits(window_start);
            CREATE INDEX IF NOT EXISTS idx_conversation_rate_limits_window
            ON conversation_rate_limits(window_start)
        """
        const val CREATE_IDEMPOTENCY_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_idempotency_timestamp ON idempotency_hashes(timestamp)
        """
        const val CREATE_LOOP_DETECTION_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_automation_loop_correlations_timestamp
            ON automation_loop_correlations(timestamp);
            CREATE INDEX IF NOT EXISTS idx_automation_loop_correlations_outbound
            ON automation_loop_correlations(outbound_message_id)
        """
    }
}
