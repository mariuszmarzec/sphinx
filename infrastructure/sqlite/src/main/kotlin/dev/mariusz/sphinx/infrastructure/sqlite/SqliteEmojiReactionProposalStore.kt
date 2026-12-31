package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.EmojiReactionProposalClaim
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.hasSameReactionPayload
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
import java.sql.SQLException
import java.time.Clock
import java.time.Instant

/**
 * SQLite-backed proposal store. Rows are retained indefinitely (therefore >=90 days).
 * The CONFIRMING transition is a durable, atomic claim; a restart never replays an uncertain click.
 */
class SqliteEmojiReactionProposalStore(
    databasePath: Path,
    private val clock: Clock = Clock.systemUTC(),
) : EmojiReactionProposalStore, AutoCloseable {
    private val connection: Connection
    private val mutex = Mutex()

    init {
        val absolutePath = databasePath.toAbsolutePath()
        absolutePath.parent?.let(::createPrivateDirectory)
        connection = DriverManager.getConnection("jdbc:sqlite:$absolutePath")
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("PRAGMA busy_timeout=5000")
            statement.execute(CREATE_TABLE_SQL)
        }
        ensureThreadRootMessageColumn()
        connection.createStatement().use { statement ->
            statement.execute(CREATE_INDEX_SQL)
        }
        restrictFilePermissions(absolutePath)
    }

    override suspend fun find(workspaceId: String, requestId: String): EmojiReactionProposal? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                expireIfNeeded(workspaceId, requestId, clock.instant().toEpochMilli())
                findRow(workspaceId, requestId)
            }
        }

    override suspend fun prepare(
        command: EmojiReactionCommand,
        canonicalDestination: String,
        expiresAt: Instant,
        denialReason: String?,
    ): EmojiReactionProposal = withContext(Dispatchers.IO) {
        mutex.withLock {
            val workspace = command.message.conversation.workspace.id.value
            val existing = findRow(workspace, command.requestId)
            if (existing != null) {
                check(existing.toCommand().hasSameReactionPayload(command)) {
                    "Request ID is already bound to a different message, emoji or action"
                }
                return@withLock existing
            }

            val now = clock.instant()
            val denied = denialReason != null
            try {
                connection.prepareStatement(INSERT_SQL).use { statement ->
                    statement.setString(1, workspace)
                    statement.setString(2, command.requestId)
                    statement.setString(3, fingerprint(command))
                    statement.setString(4, command.message.conversation.workspace.provider.id.value)
                    statement.setString(5, command.message.conversation.id.value)
                    statement.setString(6, command.message.conversation.kind.name)
                    statement.setString(7, command.message.id.value)
                    statement.setString(8, command.message.threadRootMessageId?.value)
                    statement.setString(9, canonicalDestination)
                    statement.setString(10, command.emoji)
                    statement.setString(11, command.action.name)
                    statement.setString(12, if (denied) EmojiReactionProposalStatus.DENIED.name else EmojiReactionProposalStatus.PENDING_REVIEW.name)
                    statement.setString(13, denialReason)
                    statement.setLong(14, now.toEpochMilli())
                    statement.setLong(15, expiresAt.toEpochMilli())
                    statement.setLong(16, if (denied) now.toEpochMilli() else 0L)
                    statement.setLong(17, now.toEpochMilli())
                    statement.executeUpdate()
                }
            } catch (error: SQLException) {
                // A second process may have inserted the same workspace/requestId after our
                // initial read. Re-read the unique key and turn an identical payload into a
                // replay; a conflicting payload remains a hard request-ID conflict.
                val raced = findRow(workspace, command.requestId)
                if (raced != null) {
                    check(raced.toCommand().hasSameReactionPayload(command)) {
                        "Request ID is already bound to a different message, emoji or action"
                    }
                    return@withLock raced
                }
                throw error
            }
            findRow(workspace, command.requestId)
                ?: error("Proposal insert completed but the row could not be read")
        }
    }

    override suspend fun claimForConfirmation(
        workspaceId: String,
        requestId: String,
        now: Instant,
    ): EmojiReactionProposalClaim = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = findRow(workspaceId, requestId)
                ?: return@withLock EmojiReactionProposalClaim(acquired = false, proposal = null)
            if (current.status != EmojiReactionProposalStatus.PENDING_REVIEW) {
                return@withLock EmojiReactionProposalClaim(acquired = false, proposal = current)
            }
            if (!now.isBefore(current.expiresAt)) {
                expireIfNeeded(workspaceId, requestId, now.toEpochMilli())
                return@withLock EmojiReactionProposalClaim(
                    acquired = false,
                    proposal = findRow(workspaceId, requestId),
                )
            }

            // SQLite UPDATE is atomic across connections/processes; only one caller observes 1 row.
            val claimed = connection.prepareStatement(CLAIM_SQL).use { statement ->
                statement.setLong(1, now.toEpochMilli())
                statement.setString(2, workspaceId)
                statement.setString(3, requestId)
                statement.setLong(4, now.toEpochMilli())
                statement.executeUpdate() == 1
            }
            EmojiReactionProposalClaim(
                acquired = claimed,
                proposal = findRow(workspaceId, requestId),
            )
        }
    }

    override suspend fun complete(
        workspaceId: String,
        requestId: String,
        outcome: EmojiReactionResult?,
        failureCode: String?,
        now: Instant,
    ): EmojiReactionProposal = withContext(Dispatchers.IO) {
        mutex.withLock {
            val updated = connection.prepareStatement(COMPLETE_SQL).use { statement ->
                statement.setInt(1, if (outcome == null) -1 else if (outcome.changed) 1 else 0)
                statement.setString(2, outcome?.postActionState)
                statement.setString(3, failureCode?.take(128))
                statement.setLong(4, now.toEpochMilli())
                statement.setLong(5, now.toEpochMilli())
                statement.setString(6, workspaceId)
                statement.setString(7, requestId)
                statement.executeUpdate()
            }
            val row = findRow(workspaceId, requestId)
                ?: error("Unknown reaction proposal")
            check(updated == 1 || row.status == EmojiReactionProposalStatus.CONSUMED) {
                "Reaction proposal was not in CONFIRMING state"
            }
            row
        }
    }

    override suspend fun denyClaimed(
        workspaceId: String,
        requestId: String,
        denialReason: String,
        now: Instant,
    ): EmojiReactionProposal = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.prepareStatement(DENY_CLAIMED_SQL).use { statement ->
                statement.setString(1, denialReason.take(128))
                statement.setLong(2, now.toEpochMilli())
                statement.setLong(3, now.toEpochMilli())
                statement.setString(4, workspaceId)
                statement.setString(5, requestId)
                statement.executeUpdate()
            }
            findRow(workspaceId, requestId) ?: error("Unknown reaction proposal")
        }
    }

    override suspend fun cancel(
        workspaceId: String,
        requestId: String,
        now: Instant,
    ): EmojiReactionProposal? = withContext(Dispatchers.IO) {
        mutex.withLock {
            expireIfNeeded(workspaceId, requestId, now.toEpochMilli())
            connection.prepareStatement(CANCEL_SQL).use { statement ->
                statement.setLong(1, now.toEpochMilli())
                statement.setLong(2, now.toEpochMilli())
                statement.setString(3, workspaceId)
                statement.setString(4, requestId)
                statement.executeUpdate()
            }
            findRow(workspaceId, requestId)
        }
    }

    override suspend fun proposalsForOperator(now: Instant): List<EmojiReactionProposal> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                connection.prepareStatement(EXPIRE_ALL_SQL).use { statement ->
                    statement.setLong(1, now.toEpochMilli())
                    statement.setLong(2, now.toEpochMilli())
                    statement.setLong(3, now.toEpochMilli())
                    statement.executeUpdate()
                }
                connection.prepareStatement(PENDING_SQL).use { statement ->
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) add(rowToProposal(rows))
                        }
                    }
                }
            }
        }

    override fun close() {
        connection.close()
    }

    /** Existing installations predate thread-root targeting; add the nullable column in place. */
    private fun ensureThreadRootMessageColumn() {
        val columns = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(emoji_reaction_proposals)").use { rows ->
                buildSet {
                    while (rows.next()) add(rows.getString("name"))
                }
            }
        }
        if ("thread_root_message_id" !in columns) {
            connection.createStatement().use { statement ->
                statement.execute("ALTER TABLE emoji_reaction_proposals ADD COLUMN thread_root_message_id TEXT")
            }
        }
    }

    private fun expireIfNeeded(workspaceId: String, requestId: String, nowMillis: Long) {
        connection.prepareStatement(EXPIRE_ONE_SQL).use { statement ->
            statement.setLong(1, nowMillis)
            statement.setLong(2, nowMillis)
            statement.setString(3, workspaceId)
            statement.setString(4, requestId)
            statement.setLong(5, nowMillis)
            statement.executeUpdate()
        }
    }

    private fun findRow(workspaceId: String, requestId: String): EmojiReactionProposal? =
        connection.prepareStatement(SELECT_ONE_SQL).use { statement ->
            statement.setString(1, workspaceId)
            statement.setString(2, requestId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rowToProposal(rows) else null
            }
        }

    private fun rowToProposal(rows: ResultSet): EmojiReactionProposal {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId(rows.getString("provider_id"))),
            id = WorkspaceId(rows.getString("workspace_id")),
        )
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId(rows.getString("conversation_id")),
            kind = ConversationKind.valueOf(rows.getString("conversation_kind")),
        )
        val message = MessageReference(
            conversation = conversation,
            id = MessageId(rows.getString("message_id")),
            threadRootMessageId = rows.getString("thread_root_message_id")?.let(::MessageId),
        )
        val status = EmojiReactionProposalStatus.valueOf(rows.getString("status"))
        val changedValue = rows.getInt("outcome_changed").let { if (rows.wasNull() || it < 0) null else it == 1 }
        val postState = rows.getString("outcome_post_state")
        val outcome = if (changedValue != null && postState != null) {
            EmojiReactionResult(
                message = message,
                emoji = rows.getString("emoji"),
                action = EmojiReactionAction.valueOf(rows.getString("action")),
                changed = changedValue,
                postActionState = postState,
            )
        } else null

        return EmojiReactionProposal(
            requestId = rows.getString("request_id"),
            status = status,
            message = message,
            canonicalDestination = rows.getString("canonical_destination"),
            emoji = rows.getString("emoji"),
            action = EmojiReactionAction.valueOf(rows.getString("action")),
            preparedAt = Instant.ofEpochMilli(rows.getLong("prepared_at_ms")),
            expiresAt = Instant.ofEpochMilli(rows.getLong("expires_at_ms")),
            denialReason = rows.getString("denial_reason"),
            failureCode = rows.getString("failure_code"),
            terminalAt = rows.getLong("terminal_at_ms").let { if (rows.wasNull() || it == 0L) null else Instant.ofEpochMilli(it) },
            outcome = outcome,
        )
    }

    private fun fingerprint(command: EmojiReactionCommand): String {
        val values = listOf(
            command.message.conversation.workspace.provider.id.value,
            command.message.conversation.workspace.id.value,
            command.message.conversation.id.value,
            command.message.conversation.kind.name,
            command.message.id.value,
            command.message.threadRootMessageId?.value.orEmpty(),
            command.emoji,
            command.action.name,
        )
        val canonical = buildString {
            values.forEach { value -> append(value.length).append(':').append(value) }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS emoji_reaction_proposals (
                workspace_id TEXT NOT NULL,
                request_id TEXT NOT NULL,
                payload_fingerprint TEXT NOT NULL,
                provider_id TEXT NOT NULL,
                conversation_id TEXT NOT NULL,
                conversation_kind TEXT NOT NULL,
                message_id TEXT NOT NULL,
                thread_root_message_id TEXT,
                canonical_destination TEXT NOT NULL,
                emoji TEXT NOT NULL,
                action TEXT NOT NULL CHECK(action IN ('ADD', 'REMOVE')),
                status TEXT NOT NULL CHECK(status IN ('PENDING_REVIEW', 'CONFIRMING', 'CONSUMED', 'DENIED', 'EXPIRED')),
                denial_reason TEXT,
                failure_code TEXT,
                outcome_changed INTEGER,
                outcome_post_state TEXT,
                prepared_at_ms INTEGER NOT NULL,
                expires_at_ms INTEGER NOT NULL,
                terminal_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY(workspace_id, request_id)
            )
        """

        const val CREATE_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_emoji_reaction_proposals_status
            ON emoji_reaction_proposals(status, expires_at_ms)
        """

        const val INSERT_SQL = """
            INSERT INTO emoji_reaction_proposals (
                workspace_id, request_id, payload_fingerprint, provider_id, conversation_id,
                conversation_kind, message_id, thread_root_message_id, canonical_destination, emoji, action, status,
                denial_reason, prepared_at_ms, expires_at_ms, terminal_at_ms, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """

        const val SELECT_ONE_SQL = """
            SELECT * FROM emoji_reaction_proposals WHERE workspace_id = ? AND request_id = ?
        """

        const val CLAIM_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'CONFIRMING', updated_at_ms = ?
            WHERE workspace_id = ? AND request_id = ?
              AND status = 'PENDING_REVIEW' AND expires_at_ms > ?
        """

        const val COMPLETE_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'CONSUMED', outcome_changed = ?, outcome_post_state = ?,
                failure_code = ?, terminal_at_ms = ?, updated_at_ms = ?
            WHERE workspace_id = ? AND request_id = ? AND status = 'CONFIRMING'
        """

        const val DENY_CLAIMED_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'DENIED', denial_reason = ?, terminal_at_ms = ?, updated_at_ms = ?
            WHERE workspace_id = ? AND request_id = ? AND status = 'CONFIRMING'
        """

        const val CANCEL_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'DENIED', denial_reason = 'OPERATOR_CANCELLED',
                terminal_at_ms = ?, updated_at_ms = ?
            WHERE workspace_id = ? AND request_id = ? AND status = 'PENDING_REVIEW'
        """

        const val EXPIRE_ONE_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'EXPIRED', terminal_at_ms = ?, updated_at_ms = ?
            WHERE workspace_id = ? AND request_id = ?
              AND status = 'PENDING_REVIEW' AND expires_at_ms <= ?
        """

        const val EXPIRE_ALL_SQL = """
            UPDATE emoji_reaction_proposals
            SET status = 'EXPIRED', terminal_at_ms = ?, updated_at_ms = ?
            WHERE status = 'PENDING_REVIEW' AND expires_at_ms <= ?
        """

        const val PENDING_SQL = """
            SELECT * FROM emoji_reaction_proposals
            WHERE status IN ('PENDING_REVIEW', 'CONFIRMING')
            ORDER BY prepared_at_ms
        """

        fun createPrivateDirectory(path: Path) {
            Files.createDirectories(path)
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }

        fun restrictFilePermissions(path: Path) {
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            }
        }
    }
}
