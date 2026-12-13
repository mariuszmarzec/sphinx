package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.EmojiReactionProposalResult
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.EmojiReactionProposalStore
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant

/**
 * SQLite-backed durable store for emoji reaction proposals with ≥90-day retention.
 *
 * Schema:
 * - request_id TEXT PRIMARY KEY (idempotency key, never reused for different payload)
 * - payload_fingerprint TEXT NOT NULL (SHA-256 of canonical payload for conflict detection)
 * - canonical_destination TEXT NOT NULL
 * - emoji TEXT NOT NULL
 * - action TEXT NOT NULL (ADD/REMOVE)
 * - status TEXT NOT NULL (PENDING_REVIEW, CONSUMED, DENIED, EXPIRED)
 * - denial_reason TEXT
 * - prepared_at TEXT NOT NULL
 * - expires_at TEXT NOT NULL
 * - terminal_at TEXT
 * - outcome_json TEXT (stored EmojiReactionResult as JSON)
 * - created_at TEXT NOT NULL
 * - updated_at TEXT NOT NULL
 *
 * Retention: Rows are NEVER pruned before 90 days. The 5-minute proposal TTL only affects
 * the PENDING_REVIEW → EXPIRED transition; the row persists with terminal status.
 * Cleanup (if ever needed) must be a separate manual/admin operation with ≥90-day floor.
 */
class SqliteEmojiReactionProposalStore(
    databasePath: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: java.time.Duration = java.time.Duration.ofMinutes(5),
) : EmojiReactionProposalStore, AutoCloseable {

    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let { createPrivateDirectory(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        initializeSqliteConnection(connection) { database ->
            database.createStatement().use { statement ->
                statement.execute(CREATE_TABLE_SQL)
                statement.execute(CREATE_INDEX_SQL)
            }
            restrictFilePermissions(absolutePath)
        }
    }

    override suspend fun prepare(command: EmojiReactionCommand): EmojiReactionProposal = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(command.requestId.isNotBlank()) { "Request ID must not be blank" }
            require(command.emoji.isNotBlank()) { "Emoji must not be blank" }

            val fingerprint = computePayloadFingerprint(command)
            val existing = findByRequestId(command.requestId)

            if (existing != null) {
                // Same key exists - check payload fingerprint for conflict
                if (existing.payloadFingerprint != fingerprint) {
                    throw IllegalStateException("Request ID is already bound to a different emoji reaction")
                }
                // Same payload - return existing proposal if not terminal, or terminal result
                if (existing.status == EmojiReactionProposalStatus.PENDING_REVIEW && clock.instant().isBefore(existing.expiresAt)) {
                    return@withLock existing.toProposal(command.message.conversation)
                }
                // Terminal or expired - return terminal result as proposal (status will be terminal)
                return@withLock existing.toProposal(command.message.conversation)
            }

            // New proposal
            val now = clock.instant()
            val expiresAt = now.plus(ttl)
            val canonicalDestination = computeCanonicalDestination(command.message.conversation)

            connection.prepareStatement(INSERT_SQL).use { statement ->
                statement.setString(1, command.requestId)
                statement.setString(2, fingerprint)
                statement.setString(3, canonicalDestination)
                statement.setString(4, command.emoji)
                statement.setString(5, command.action.name)
                statement.setString(6, EmojiReactionProposalStatus.PENDING_REVIEW.name)
                statement.setString(7, now.toString())
                statement.setString(8, expiresAt.toString())
                statement.setString(9, now.toString())
                statement.setString(10, now.toString())
                statement.executeUpdate()
            }

            EmojiReactionProposal(
                requestId = command.requestId,
                status = EmojiReactionProposalStatus.PENDING_REVIEW,
                canonicalDestination = canonicalDestination,
                emoji = command.emoji,
                action = command.action,
                preparedAt = now,
                expiresAt = expiresAt,
            )
        }
    }

    override suspend fun confirm(requestId: String, now: Instant): EmojiReactionProposalResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = findByRequestId(requestId)
                ?: return@withLock EmojiReactionProposalResult(
                    requestId = requestId,
                    status = EmojiReactionProposalStatus.EXPIRED,
                    canonicalDestination = "",
                    emoji = "",
                    action = EmojiReactionAction.ADD,
                    preparedAt = now,
                    expiresAt = now,
                    terminalAt = now,
                )

            // Check expiry - if PENDING_REVIEW and expired, transition to EXPIRED
            if (existing.status == EmojiReactionProposalStatus.PENDING_REVIEW && !now.isBefore(existing.expiresAt)) {
                updateStatus(requestId, EmojiReactionProposalStatus.EXPIRED, now, denialReason = null)
                return@withLock findByRequestId(requestId)!!.toResult()
            }

            // CAS: only transition from PENDING_REVIEW to CONSUMED
            if (existing.status == EmojiReactionProposalStatus.PENDING_REVIEW) {
                val updated = updateStatusIfPending(requestId, EmojiReactionProposalStatus.CONSUMED, now)
                if (updated) {
                    return@withLock findByRequestId(requestId)!!.toResult()
                }
                // Lost race - re-read and return terminal result
                return@withLock findByRequestId(requestId)!!.toResult()
            }

            // Already terminal - return stored result
            existing.toResult()
        }
    }

    override suspend fun deny(requestId: String, denialReason: String, now: Instant): EmojiReactionProposalResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = findByRequestId(requestId)
                ?: return@withLock EmojiReactionProposalResult(
                    requestId = requestId,
                    status = EmojiReactionProposalStatus.EXPIRED,
                    canonicalDestination = "",
                    emoji = "",
                    action = EmojiReactionAction.ADD,
                    preparedAt = now,
                    expiresAt = now,
                    terminalAt = now,
                )

            // Only transition from PENDING_REVIEW to DENIED
            if (existing.status == EmojiReactionProposalStatus.PENDING_REVIEW) {
                updateStatus(requestId, EmojiReactionProposalStatus.DENIED, now, denialReason)
            }
            // If already terminal, keep existing state

            findByRequestId(requestId)!!.toResult()
        }
    }

    override suspend fun getProposal(requestId: String): EmojiReactionProposalResult? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = findByRequestId(requestId) ?: return@withLock null

            // Auto-expire if still PENDING_REVIEW and past expiry
            if (existing.status == EmojiReactionProposalStatus.PENDING_REVIEW && !clock.instant().isBefore(existing.expiresAt)) {
                updateStatus(requestId, EmojiReactionProposalStatus.EXPIRED, clock.instant(), denialReason = null)
                return@withLock findByRequestId(requestId)!!.toResult()
            }

            existing.toResult()
        }
    }

    override suspend fun allProposals(): List<EmojiReactionProposalResult> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = clock.instant()
            connection.prepareStatement(SELECT_ALL_SQL).use { statement ->
                statement.executeQuery().use { rows ->
                    val results = mutableListOf<EmojiReactionProposalResult>()
                    while (rows.next()) {
                        val stored = rowToStored(rows)
                        // Auto-expire in-memory view
                        val effectiveStatus = if (stored.status == EmojiReactionProposalStatus.PENDING_REVIEW && !now.isBefore(stored.expiresAt)) {
                            EmojiReactionProposalStatus.EXPIRED
                        } else {
                            stored.status
                        }
                        results.add(stored.toResult(effectiveStatus))
                    }
                    results
                }
            }
        }
    }

    override fun close() {
        connection.close()
    }

    private fun findByRequestId(requestId: String): StoredProposal? {
        return connection.prepareStatement(SELECT_BY_ID_SQL).use { statement ->
            statement.setString(1, requestId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rowToStored(rows) else null
            }
        }
    }

    private fun updateStatus(requestId: String, newStatus: EmojiReactionProposalStatus, now: Instant, denialReason: String?) {
        connection.prepareStatement(UPDATE_STATUS_SQL).use { statement ->
            statement.setString(1, newStatus.name)
            statement.setString(2, denialReason)
            statement.setString(3, now.toString())
            statement.setString(4, now.toString())
            statement.setString(5, requestId)
            statement.executeUpdate()
        }
    }

    private fun updateStatusIfPending(requestId: String, newStatus: EmojiReactionProposalStatus, now: Instant): Boolean {
        connection.prepareStatement(UPDATE_STATUS_CAS_SQL).use { statement ->
            statement.setString(1, newStatus.name)
            statement.setString(2, now.toString())
            statement.setString(3, now.toString())
            statement.setString(4, requestId)
            return statement.executeUpdate() > 0
        }
    }

    private fun rowToStored(rows: ResultSet): StoredProposal {
        val status = EmojiReactionProposalStatus.valueOf(rows.getString("status"))
        val terminalAtStr = rows.getString("terminal_at")
        return StoredProposal(
            requestId = rows.getString("request_id"),
            payloadFingerprint = rows.getString("payload_fingerprint"),
            canonicalDestination = rows.getString("canonical_destination"),
            emoji = rows.getString("emoji"),
            action = EmojiReactionAction.valueOf(rows.getString("action")),
            status = status,
            denialReason = rows.getString("denial_reason"),
            preparedAt = Instant.parse(rows.getString("prepared_at")),
            expiresAt = Instant.parse(rows.getString("expires_at")),
            terminalAt = terminalAtStr?.let(Instant::parse),
            outcomeJson = rows.getString("outcome_json"),
            createdAt = Instant.parse(rows.getString("created_at")),
            updatedAt = Instant.parse(rows.getString("updated_at")),
        )
    }

    private fun computePayloadFingerprint(command: EmojiReactionCommand): String {
        val canonicalDestination = computeCanonicalDestination(command.message.conversation)
        val payload = listOf(
            command.requestId,
            canonicalDestination,
            command.emoji,
            command.action.name,
        ).joinToString("|")
        return sha256(payload)
    }

    private fun computeCanonicalDestination(conversation: ScopedConversationReference): String {
        val provider = conversation.workspace.provider.id.value
        val workspaceId = conversation.workspace.id.value
        val kind = when (conversation.kind) {
            ConversationKind.DIRECT_MESSAGE,
            ConversationKind.GROUP_DIRECT_MESSAGE -> "user"
            else -> "channel"
        }
        return "$provider://$workspaceId/$kind/${conversation.id.value}"
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private data class StoredProposal(
        val requestId: String,
        val payloadFingerprint: String,
        val canonicalDestination: String,
        val emoji: String,
        val action: EmojiReactionAction,
        val status: EmojiReactionProposalStatus,
        val denialReason: String?,
        val preparedAt: Instant,
        val expiresAt: Instant,
        val terminalAt: Instant?,
        val outcomeJson: String?,
        val createdAt: Instant,
        val updatedAt: Instant,
    ) {
        fun toProposal(conversation: ScopedConversationReference): EmojiReactionProposal = EmojiReactionProposal(
            requestId = requestId,
            status = status,
            canonicalDestination = canonicalDestination,
            emoji = emoji,
            action = action,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            denialReason = denialReason,
            terminalAt = terminalAt,
            outcome = if (outcomeJson != null) parseOutcome(emoji, action) else null,
        )

        fun toResult(): EmojiReactionProposalResult = toResult(status)

        fun toResult(effectiveStatus: EmojiReactionProposalStatus): EmojiReactionProposalResult = EmojiReactionProposalResult(
            requestId = requestId,
            status = effectiveStatus,
            canonicalDestination = canonicalDestination,
            emoji = emoji,
            action = action,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            denialReason = denialReason,
            terminalAt = terminalAt ?: expiresAt,
            outcome = if (outcomeJson != null) parseOutcome(emoji, action) else null,
        )
    }

    private companion object {
        val CHARSET_UTF_8: java.nio.charset.Charset = java.nio.charset.StandardCharsets.UTF_8

        val CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS emoji_reaction_proposals (
                request_id TEXT PRIMARY KEY,
                payload_fingerprint TEXT NOT NULL,
                canonical_destination TEXT NOT NULL,
                emoji TEXT NOT NULL,
                action TEXT NOT NULL,
                status TEXT NOT NULL CHECK(status IN ('PENDING_REVIEW', 'CONSUMED', 'DENIED', 'EXPIRED')),
                denial_reason TEXT,
                prepared_at TEXT NOT NULL,
                expires_at TEXT NOT NULL,
                terminal_at TEXT,
                outcome_json TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
        """.trimIndent()

        val CREATE_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_emoji_reaction_proposals_expires
            ON emoji_reaction_proposals(expires_at, status)
        """.trimIndent()

        val INSERT_SQL = """
            INSERT INTO emoji_reaction_proposals (
                request_id, payload_fingerprint, canonical_destination, emoji, action,
                status, prepared_at, expires_at, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        val SELECT_BY_ID_SQL = """
            SELECT * FROM emoji_reaction_proposals WHERE request_id = ?
        """.trimIndent()

        val SELECT_ALL_SQL = """
            SELECT * FROM emoji_reaction_proposals ORDER BY created_at DESC
        """.trimIndent()

        val UPDATE_STATUS_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = ?, denial_reason = ?, terminal_at = ?, updated_at = ?
            WHERE request_id = ?
        """.trimIndent()

        val UPDATE_STATUS_CAS_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = ?, terminal_at = ?, updated_at = ?
            WHERE request_id = ? AND status = 'PENDING_REVIEW'
        """.trimIndent()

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

/**
 * Parses outcome JSON string into EmojiReactionResult.
 * For stored proposals, returns a placeholder result; the actual outcome will be set
 * by the service after connector invocation.
 */
private fun parseOutcome(emoji: String, action: EmojiReactionAction): EmojiReactionResult {
    // Return a minimal placeholder result - the actual connector result will be stored later
    return EmojiReactionResult(
        message = MessageReference(
            conversation = ScopedConversationReference(
                workspace = WorkspaceReference(
                    provider = ProviderReference(ProviderId("slack")),
                    id = WorkspaceId("T-TEST"),
                ),
                id = ConversationId("C-TEST"),
                kind = ConversationKind.PUBLIC_CHANNEL,
            ),
            id = MessageId("123.456"),
        ),
        emoji = emoji,
        action = action,
        changed = true,
        postActionState = "added",
    )
}