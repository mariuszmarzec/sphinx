package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotification
import dev.mariusz.sphinx.security.OutboundDenialNotificationStore
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.REDACTED_BODY_DIGEST
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant

/**
 * SQLite-backed outbound audit and denial notification store.
 *
 * The table intentionally has no message-body column. Correlation IDs are
 * hashed, provider errors are allowlisted, and permalinks containing user-info,
 * query or fragment data are discarded before any value reaches SQLite.
 */
class SqliteOutboundAuditStore(databasePath: Path) :
    OutboundAuditRecorder,
    OutboundDenialNotificationStore,
    AutoCloseable {

    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let(::createPrivateDirectory)
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        initializeSqliteConnection(connection) { database ->
            database.createStatement().use { statement ->
                statement.execute(CREATE_AUDIT_TABLE_SQL)
                statement.execute(CREATE_NOTIFICATION_TABLE_SQL)
                // Migration: add trigger_rule_id and trigger_rule_version columns if they don't exist
                migrateTriggerRuleColumns(database)
                migrateAutomationDenialReasonColumn(database)
                migrateThreadRootMessageIdColumn(database)
                redactLegacyBodyMetadata(database)
                statement.execute(CREATE_AUDIT_INDEX_SQL)
                statement.execute(CREATE_NOTIFICATION_INDEX_SQL)
            }
            restrictFilePermissions(absolutePath)
        }
    }

    private fun migrateTriggerRuleColumns(connection: Connection) {
        // Check if trigger_rule_id column exists
        val columns = connection.createStatement().executeQuery("PRAGMA table_info(outbound_audit_records)")
        var hasTriggerRuleId = false
        var hasTriggerRuleVersion = false
        while (columns.next()) {
            val columnName = columns.getString("name")
            if (columnName == "trigger_rule_id") hasTriggerRuleId = true
            if (columnName == "trigger_rule_version") hasTriggerRuleVersion = true
        }
        columns.close()

        if (!hasTriggerRuleId) {
            connection.createStatement().execute("ALTER TABLE outbound_audit_records ADD COLUMN trigger_rule_id TEXT")
        }
        if (!hasTriggerRuleVersion) {
            connection.createStatement().execute("ALTER TABLE outbound_audit_records ADD COLUMN trigger_rule_version TEXT")
        }
    }

    private fun migrateThreadRootMessageIdColumn(connection: Connection) {
        val columns = connection.createStatement().executeQuery("PRAGMA table_info(outbound_audit_records)")
        var hasColumn = false
        while (columns.next()) {
            if (columns.getString("name") == "thread_root_message_id") hasColumn = true
        }
        columns.close()

        if (!hasColumn) {
            connection.createStatement().execute(
                "ALTER TABLE outbound_audit_records ADD COLUMN thread_root_message_id TEXT",
            )
        }
    }

    private fun migrateAutomationDenialReasonColumn(connection: Connection) {
        val columns = connection.createStatement().executeQuery("PRAGMA table_info(outbound_audit_records)")
        var hasColumn = false
        while (columns.next()) {
            if (columns.getString("name") == "automation_denial_reason") hasColumn = true
        }
        columns.close()

        if (!hasColumn) {
            connection.createStatement().execute(
                "ALTER TABLE outbound_audit_records ADD COLUMN automation_denial_reason TEXT",
            )
        }
    }

    /**
     * Remove historical unkeyed body fingerprints from databases created by older versions.
     * These legacy columns remain only for schema compatibility; they carry no message data.
     */
    private fun redactLegacyBodyMetadata(connection: Connection) {
        connection.prepareStatement(
            """
            UPDATE outbound_audit_records
            SET body_digest = ?, body_length = 0
            WHERE body_digest <> ? OR body_length <> 0
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, REDACTED_BODY_DIGEST)
            statement.setString(2, REDACTED_BODY_DIGEST)
            statement.executeUpdate()
        }
    }

    override suspend fun record(record: OutboundAuditRecord) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val safe = record.forStorage()
            insertAuditRecord(safe)
        }
    }

    override suspend fun notify(record: OutboundAuditRecord) = withContext(Dispatchers.IO) {
        require(record.outcome == OutboundOutcome.DENIED) {
            "Only denied outbound records can create operator notifications"
        }
        mutex.withLock {
            val safe = record.forStorage()
            transaction {
                val eventId = safe.eventId()
                insertAuditRecord(safe, eventId)
                connection.prepareStatement(
                    """
                    INSERT OR IGNORE INTO outbound_denial_notifications (
                        id, audit_record_id, created_at, read_at
                    ) VALUES (?, ?, ?, NULL)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, eventId)
                    statement.setString(2, eventId)
                    statement.setString(3, safe.occurredAt.toString())
                    statement.executeUpdate()
                }
            }
        }
    }

    suspend fun listAuditRecords(limit: Int = 100): List<OutboundAuditRecord> =
        withContext(Dispatchers.IO) {
            require(limit in 1..500) { "Audit record limit must be between 1 and 500" }
            mutex.withLock {
                connection.prepareStatement(
                    "SELECT * FROM outbound_audit_records ORDER BY occurred_at DESC, id DESC LIMIT ?",
                ).use { statement ->
                    statement.setInt(1, limit)
                    statement.executeQuery().use { rows ->
                        buildList { while (rows.next()) add(rows.toAuditRecord()) }
                    }
                }
            }
        }

    override suspend fun listNotifications(
        unreadOnly: Boolean,
        limit: Int,
    ): List<OutboundDenialNotification> = withContext(Dispatchers.IO) {
        require(limit in 1..500) { "Notification limit must be between 1 and 500" }
        mutex.withLock {
            val unreadFilter = if (unreadOnly) "WHERE n.read_at IS NULL" else ""
            connection.prepareStatement(
                """
                SELECT
                    n.id AS notification_id,
                    n.created_at AS notification_created_at,
                    n.read_at AS notification_read_at,
                    a.*
                FROM outbound_denial_notifications n
                INNER JOIN outbound_audit_records a ON a.id = n.audit_record_id
                $unreadFilter
                ORDER BY n.created_at DESC, n.id DESC
                LIMIT ?
                """.trimIndent(),
            ).use { statement ->
                statement.setInt(1, limit)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                OutboundDenialNotification(
                                    id = rows.getString("notification_id"),
                                    record = rows.toAuditRecord(),
                                    createdAt = Instant.parse(rows.getString("notification_created_at")),
                                    readAt = rows.getString("notification_read_at")?.let(Instant::parse),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    override suspend fun markNotificationRead(id: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(
                """
                UPDATE outbound_denial_notifications
                SET read_at = COALESCE(read_at, ?)
                WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, Instant.now().toString())
                statement.setString(2, id)
                statement.executeUpdate() == 1
            }
        }
    }

    override fun close() {
        connection.close()
    }

    private fun insertAuditRecord(record: OutboundAuditRecord, id: String = record.eventId()) {
        connection.prepareStatement(
            """
            INSERT OR IGNORE INTO outbound_audit_records (
                id, occurred_at, correlation_id_hash, provider, workspace_id,
                destination_kind, destination_id, operation_type, policy_version,
                outcome, reason, matched_rule_index, body_digest, body_length,
                provider_message_id, provider_permalink, thread_root_message_id, error_code, error_retryable,
                trigger_rule_id, trigger_rule_version, automation_denial_reason
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, record.occurredAt.toString())
            statement.setString(3, record.correlationId)
            statement.setString(4, record.provider)
            statement.setString(5, record.workspaceId)
            statement.setString(6, record.destinationKind)
            statement.setString(7, record.destinationId)
            statement.setString(8, record.operationType.name)
            statement.setLong(9, record.policyVersion)
            statement.setString(10, record.outcome.name)
            statement.setString(11, record.reason?.name)
            val matchedRuleIndex = record.matchedRuleIndex
            if (matchedRuleIndex == null) statement.setNull(12, java.sql.Types.INTEGER)
            else statement.setInt(12, matchedRuleIndex)
            statement.setString(13, record.bodyDigest)
            statement.setInt(14, record.bodyLength)
            statement.setString(15, record.providerMessageId)
            statement.setString(16, record.providerPermalink)
            statement.setString(17, record.threadRootMessageId)
            statement.setString(18, record.error)
            val errorRetryable = record.errorRetryable
            if (errorRetryable == null) statement.setNull(19, java.sql.Types.INTEGER)
            else statement.setInt(19, if (errorRetryable) 1 else 0)
            statement.setString(20, record.triggerRuleId)
            statement.setString(21, record.triggerRuleVersion)
            statement.setString(22, record.automationDenialReason)
            statement.executeUpdate()
        }
    }

    private fun ResultSet.toAuditRecord() = OutboundAuditRecord(
        occurredAt = Instant.parse(getString("occurred_at")),
        correlationId = getString("correlation_id_hash"),
        provider = getString("provider"),
        workspaceId = getString("workspace_id"),
        destinationKind = getString("destination_kind"),
        destinationId = getString("destination_id"),
        operationType = OutboundOperationType.valueOf(getString("operation_type")),
        policyVersion = getLong("policy_version"),
        outcome = OutboundOutcome.valueOf(getString("outcome")),
        reason = getString("reason")?.let(DenialReason::valueOf),
        matchedRuleIndex = getInt("matched_rule_index").let { if (wasNull()) null else it },
        bodyDigest = getString("body_digest"),
        bodyLength = getInt("body_length"),
        providerMessageId = getString("provider_message_id"),
        providerPermalink = getString("provider_permalink"),
        threadRootMessageId = getString("thread_root_message_id"),
        error = getString("error_code"),
        errorRetryable = getInt("error_retryable").let { if (wasNull()) null else it == 1 },
        triggerRuleId = getString("trigger_rule_id"),
        triggerRuleVersion = getString("trigger_rule_version"),
        automationDenialReason = getString("automation_denial_reason"),
    )

    private fun transaction(block: () -> Unit) {
        val originalAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            block()
            connection.commit()
        } catch (error: Throwable) {
            runCatching { connection.rollback() }
            throw error
        } finally {
            connection.autoCommit = originalAutoCommit
        }
    }

    private fun OutboundAuditRecord.forStorage(): OutboundAuditRecord {
        require(provider.isNotBlank() && provider.length <= 128) { "Invalid audit provider identity" }
        require(workspaceId.isNotBlank() && workspaceId.length <= 256) { "Invalid audit workspace identity" }
        require(destinationKind.isNotBlank() && destinationKind.length <= 64) { "Invalid audit destination kind" }
        require(destinationId.isNotBlank() && destinationId.length <= 512) { "Invalid audit destination identity" }
        return copy(
            correlationId = sha256(correlationId),
            bodyDigest = REDACTED_BODY_DIGEST,
            bodyLength = 0,
            providerMessageId = providerMessageId?.takeIf { SAFE_OPAQUE_ID.matches(it) },
            providerPermalink = providerPermalink?.let(::safePermalink),
            threadRootMessageId = threadRootMessageId?.takeIf { SAFE_OPAQUE_ID.matches(it) },
            error = error?.let { if (it in SAFE_ERROR_CODES) it else "PROVIDER_ERROR" },
            triggerRuleId = triggerRuleId?.takeIf { it.isNotBlank() && it.length <= 256 },
            triggerRuleVersion = triggerRuleVersion?.takeIf { it.isNotBlank() && it.length <= 256 },
            automationDenialReason = automationDenialReason?.takeIf { it in SAFE_AUTOMATION_DENIAL_REASONS },
        )
    }

    private fun OutboundAuditRecord.eventId(): String {
        // Preserve the pre-thread event identity for every legacy/non-thread record. Only
        // thread replies append their exact root ID to the identity material, preventing
        // distinct thread targets from colliding without changing old null-root hashes.
        val identityFields = listOf(
            correlationId,
            occurredAt,
            provider,
            workspaceId,
            destinationKind,
            destinationId,
            operationType,
            policyVersion,
            outcome,
            reason,
            matchedRuleIndex,
            providerMessageId,
            error,
            triggerRuleId,
            triggerRuleVersion,
            automationDenialReason,
        )
        val eventIdentity = if (threadRootMessageId == null) {
            identityFields
        } else {
            identityFields + threadRootMessageId
        }
        return sha256(eventIdentity.joinToString("|"))
    }

    private fun safePermalink(value: String): String? {
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            return null
        }
        return uri.toASCIIString()
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun createPrivateDirectory(path: Path) {
        Files.createDirectories(path)
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs rather than POSIX permissions.
        }
    }

    private fun restrictFilePermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        } catch (_: UnsupportedOperationException) {
            // Windows filesystems use ACLs rather than POSIX permissions.
        }
    }

    private companion object {
        val SAFE_OPAQUE_ID = Regex("[A-Za-z0-9._:-]{1,256}")
        val SAFE_AUTOMATION_DENIAL_REASONS = setOf(
            "AUTOMATION_DISABLED",
            "RATE_LIMIT_EXCEEDED",
            "IDEMPOTENCY_VIOLATION",
            "LOOP_DETECTED",
            "EMERGENCY_DISABLED",
            "ALLOWLIST_DENIED",
            "GUARDRAIL_STATE_CORRUPT",
        )
        val SAFE_ERROR_CODES = setOf(
            "AUTHENTICATION_REQUIRED",
            "PROVIDER_UNAVAILABLE",
            "PROVIDER_FAILED",
            "UNSUPPORTED_CAPABILITY",
            "OUTBOUND_DENIED",
        )

        const val CREATE_AUDIT_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS outbound_audit_records (
                id TEXT PRIMARY KEY,
                occurred_at TEXT NOT NULL,
                correlation_id_hash TEXT NOT NULL,
                provider TEXT NOT NULL,
                workspace_id TEXT NOT NULL,
                destination_kind TEXT NOT NULL,
                destination_id TEXT NOT NULL,
                operation_type TEXT NOT NULL,
                policy_version INTEGER NOT NULL,
                outcome TEXT NOT NULL,
                reason TEXT,
                matched_rule_index INTEGER,
                body_digest TEXT NOT NULL CHECK(length(body_digest) = 16),
                body_length INTEGER NOT NULL CHECK(body_length >= 0),
                provider_message_id TEXT,
                provider_permalink TEXT,
                thread_root_message_id TEXT,
                error_code TEXT CHECK(error_code IS NULL OR error_code IN (
                    'AUTHENTICATION_REQUIRED',
                    'PROVIDER_UNAVAILABLE',
                    'PROVIDER_FAILED',
                    'UNSUPPORTED_CAPABILITY',
                    'OUTBOUND_DENIED',
                    'PROVIDER_ERROR'
                )),
                error_retryable INTEGER CHECK(error_retryable IS NULL OR error_retryable IN (0, 1)),
                trigger_rule_id TEXT,
                trigger_rule_version TEXT,
                automation_denial_reason TEXT
            )
        """

        const val CREATE_NOTIFICATION_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS outbound_denial_notifications (
                id TEXT PRIMARY KEY,
                audit_record_id TEXT NOT NULL UNIQUE,
                created_at TEXT NOT NULL,
                read_at TEXT,
                FOREIGN KEY (audit_record_id) REFERENCES outbound_audit_records(id) ON DELETE CASCADE
            )
        """

        const val CREATE_AUDIT_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_outbound_audit_occurred
            ON outbound_audit_records(occurred_at DESC, outcome)
        """

        const val CREATE_NOTIFICATION_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_outbound_notification_unread
            ON outbound_denial_notifications(read_at, created_at DESC)
        """
    }
}
