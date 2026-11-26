package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.GuardrailStore
import dev.mariusz.sphinx.domain.MessagingDestination
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant

/**
 * SQLite-backed persistent guardrail state for automation orchestrator.
 *
 * Provides durable, restart-safe storage for:
 * - Rate limit windows (per-destination and per-conversation)
 * - Idempotency hashes
 * - Loop detection keys
 *
 * All operations are atomic and use SQLite transactions to prevent TOCTOU races
 * between check (evaluate) and reserve (recordSend).
 */
class SqliteAutomationGuardrailStore(
    databasePath: java.nio.file.Path,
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
            statement.execute(CREATE_RATE_LIMIT_TABLE_SQL)
            statement.execute(CREATE_IDEMPOTENCY_TABLE_SQL)
            statement.execute(CREATE_LOOP_DETECTION_TABLE_SQL)
            statement.execute(CREATE_RATE_LIMIT_INDEX_SQL)
            statement.execute(CREATE_IDEMPOTENCY_INDEX_SQL)
            statement.execute(CREATE_LOOP_DETECTION_INDEX_SQL)
        }
        restrictFilePermissions(absolutePath)
    }

    /**
     * Atomically checks rate limit and reserves a slot if allowed.
     * Returns true if the request is allowed (slot reserved), false if rate limited.
     * This combines the evaluate check and recordSend reservation into a single atomic operation.
     */
    override suspend fun checkAndReserveRateLimit(
        destinationKey: String,
        conversationId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            val destWindowStart = now - config.rateLimitPerDestination.windowMillis
            val convWindowStart = now - config.rateLimitPerConversation.windowMillis

            connection.autoCommit = false
            try {
                // Check and reserve destination rate limit
                val destAllowed = checkAndReserveRateLimitInternal(
                    table = "destination_rate_limits",
                    key = destinationKey,
                    now = now,
                    windowStart = destWindowStart,
                    maxRequests = config.rateLimitPerDestination.maxRequests,
                )

                // Check and reserve conversation rate limit
                val convAllowed = checkAndReserveRateLimitInternal(
                    table = "conversation_rate_limits",
                    key = conversationId,
                    now = now,
                    windowStart = convWindowStart,
                    maxRequests = config.rateLimitPerConversation.maxRequests,
                )

                if (destAllowed && convAllowed) {
                    connection.commit()
                    true
                } else {
                    connection.rollback()
                    false
                }
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     * Atomically checks idempotency and reserves a slot if allowed.
     * Returns true if the request is allowed (not a duplicate), false if duplicate detected.
     */
    override suspend fun checkAndReserveIdempotency(
        idempotencyHash: String,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            val cutoff = now - config.idempotencyWindowMillis

            connection.autoCommit = false
            try {
                // Delete expired entries first
                connection.prepareStatement(
                    "DELETE FROM idempotency_hashes WHERE timestamp < ?"
                ).use { stmt ->
                    stmt.setLong(1, cutoff)
                    stmt.executeUpdate()
                }

                // Try to insert the new hash (IGNORE means duplicate returns false)
                val inserted = connection.prepareStatement(
                    "INSERT OR IGNORE INTO idempotency_hashes (hash, timestamp) VALUES (?, ?)"
                ).use { stmt ->
                    stmt.setString(1, idempotencyHash)
                    stmt.setLong(2, now)
                    stmt.executeUpdate() == 1
                }

                if (inserted) {
                    connection.commit()
                    true
                } else {
                    connection.rollback()
                    false
                }
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     * Atomically checks loop detection and reserves a slot if allowed.
     * Returns true if the request is allowed (no loop), false if loop detected.
     */
    override suspend fun checkAndReserveLoopDetection(
        loopKey: String,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            val cutoff = now - config.loopDetectionWindowMillis

            connection.autoCommit = false
            try {
                // Delete expired entries first
                connection.prepareStatement(
                    "DELETE FROM loop_detection WHERE timestamp < ?"
                ).use { stmt ->
                    stmt.setLong(1, cutoff)
                    stmt.executeUpdate()
                }

                // Check if key already exists (loop detected)
                val exists = connection.prepareStatement(
                    "SELECT 1 FROM loop_detection WHERE loop_key = ?"
                ).use { stmt ->
                    stmt.setString(1, loopKey)
                    stmt.executeQuery().use { rs -> rs.next() }
                }

                if (exists) {
                    connection.rollback()
                    return@withLock false
                }

                // Insert the new loop key
                connection.prepareStatement(
                    "INSERT INTO loop_detection (loop_key, timestamp) VALUES (?, ?)"
                ).use { stmt ->
                    stmt.setString(1, loopKey)
                    stmt.setLong(2, now)
                    stmt.executeUpdate()
                }

                connection.commit()
                true
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     * Records a successful send by updating rate limit counters.
     * This is called after the send completes successfully.
     * Note: The atomic check-and-reserve already reserved the slots, so this
     * just ensures the counters are correctly maintained for future windows.
     */
    override suspend fun recordSend(
        destinationKey: String,
        conversationId: String,
        idempotencyHash: String,
        loopKey: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()

            // The checkAndReserve functions already handle insertion/updates atomically.
            // This function is kept for API compatibility but the actual persistence
            // happens in checkAndReserve*. For idempotency and loop detection,
            // the keys are already inserted. For rate limits, the counters are incremented.
            // We just need to ensure the rate limit counters are correctly set for
            // the current window (they were already incremented in checkAndReserve).
        }
    }

    /**
     * Cleans up expired entries across all tables.
     */
    override suspend fun cleanupExpired() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = Instant.now().toEpochMilli()
            val destCutoff = now - config.rateLimitPerDestination.windowMillis
            val convCutoff = now - config.rateLimitPerConversation.windowMillis
            val idempotencyCutoff = now - config.idempotencyWindowMillis
            val loopCutoff = now - config.loopDetectionWindowMillis

            connection.prepareStatement(
                "DELETE FROM destination_rate_limits WHERE window_start < ?"
            ).use { stmt ->
                stmt.setLong(1, destCutoff)
                stmt.executeUpdate()
            }
            connection.prepareStatement(
                "DELETE FROM conversation_rate_limits WHERE window_start < ?"
            ).use { stmt ->
                stmt.setLong(1, convCutoff)
                stmt.executeUpdate()
            }
            connection.prepareStatement(
                "DELETE FROM idempotency_hashes WHERE timestamp < ?"
            ).use { stmt ->
                stmt.setLong(1, idempotencyCutoff)
                stmt.executeUpdate()
            }
            connection.prepareStatement(
                "DELETE FROM loop_detection WHERE timestamp < ?"
            ).use { stmt ->
                stmt.setLong(1, loopCutoff)
                stmt.executeUpdate()
            }
            Unit
        }
    }

    override fun close() {
        connection.close()
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private fun checkAndReserveRateLimitInternal(
        table: String,
        key: String,
        now: Long,
        windowStart: Long,
        maxRequests: Int,
    ): Boolean {
        // Get current window for this key
        val currentWindow = connection.prepareStatement(
            "SELECT window_start, count FROM $table WHERE key = ?"
        ).use { stmt ->
            stmt.setString(1, key)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    RateLimitWindow(rs.getLong("window_start"), rs.getInt("count"))
                } else null
            }
        }

        val (newWindowStart, newCount) = when {
            currentWindow == null || currentWindow.windowStart < windowStart -> {
                // New window
                now to 1
            }
            currentWindow.count >= maxRequests -> {
                // Rate limit exceeded
                return false
            }
            else -> {
                // Same window, increment count
                currentWindow.windowStart to (currentWindow.count + 1)
            }
        }

        // Upsert the new window
        connection.prepareStatement(
            """
            INSERT INTO $table (key, window_start, count) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET window_start = excluded.window_start, count = excluded.count
            """.trimIndent(),
        ).use { stmt ->
            stmt.setString(1, key)
            stmt.setLong(2, newWindowStart)
            stmt.setInt(3, newCount)
            stmt.executeUpdate()
        }

        return true
    }

    private data class RateLimitWindow(val windowStart: Long, val count: Int)

    private fun createPrivateDirectory(path: java.nio.file.Path) {
        java.nio.file.Files.createDirectories(path)
        try {
            java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs rather than POSIX permissions.
        }
    }

    private fun restrictFilePermissions(path: java.nio.file.Path) {
        try {
            java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs rather than POSIX permissions.
        }
    }

    companion object {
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
            );
        """

        const val CREATE_LOOP_DETECTION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS loop_detection (
                loop_key TEXT PRIMARY KEY,
                timestamp INTEGER NOT NULL
            );
        """

        const val CREATE_RATE_LIMIT_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_destination_rate_limits_window
            ON destination_rate_limits(window_start);
            CREATE INDEX IF NOT EXISTS idx_conversation_rate_limits_window
            ON conversation_rate_limits(window_start);
        """

        const val CREATE_IDEMPOTENCY_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_idempotency_timestamp
            ON idempotency_hashes(timestamp);
        """

        const val CREATE_LOOP_DETECTION_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_loop_detection_timestamp
            ON loop_detection(timestamp);
        """
    }
}