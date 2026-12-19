package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.CapabilityAwareMessagingConnector
import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.security.REDACTED_BODY_DIGEST
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteOutboundAuditStoreTest {
    @Test
    fun `audit records and denial notifications survive restart and read state is durable`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-outbound-audit-restart").resolve("inbox.db")
        val allowed = record(
            occurredAt = Instant.parse("2026-11-18T18:00:00Z"),
            outcome = OutboundOutcome.ALLOWED,
            reason = null,
        )
        val sent = allowed.copy(
            occurredAt = Instant.parse("2026-11-18T18:00:01Z"),
            outcome = OutboundOutcome.SENT,
            providerMessageId = "1712345678.000100",
            threadRootMessageId = "1794935682.674949",
        )
        val denied = record(
            occurredAt = Instant.parse("2026-11-18T18:00:02Z"),
            outcome = OutboundOutcome.DENIED,
            reason = DenialReason.NO_MATCH,
        )

        val firstRun = SqliteOutboundAuditStore(database)
        try {
            firstRun.record(allowed)
            firstRun.record(sent)
            firstRun.record(denied)
            firstRun.notify(denied)
            // Legacy/caller-supplied fingerprints must not change event identity or duplicate rows.
            firstRun.notify(denied.copy(bodyDigest = "ffffffffffffffff", bodyLength = 999))

            val records = firstRun.listAuditRecords()
            assertEquals(3, records.size)
            assertEquals(
                listOf(OutboundOutcome.DENIED, OutboundOutcome.SENT, OutboundOutcome.ALLOWED),
                records.map { it.outcome },
            )
            val notifications = firstRun.listNotifications(unreadOnly = true)
            assertEquals(1, notifications.size)
            assertEquals(DenialReason.NO_MATCH, notifications.single().record.reason)
            assertNull(notifications.single().readAt)
            assertTrue(firstRun.markNotificationRead(notifications.single().id))
            assertFalse(firstRun.markNotificationRead("missing-notification"))
        } finally {
            firstRun.close()
        }

        val restarted = SqliteOutboundAuditStore(database)
        try {
            assertEquals(3, restarted.listAuditRecords().size)
            assertEquals(
                "1794935682.674949",
                restarted.listAuditRecords().single { it.providerMessageId == "1712345678.000100" }.threadRootMessageId,
            )
            assertTrue(restarted.listNotifications(unreadOnly = true).isEmpty())
            val notification = restarted.listNotifications(unreadOnly = false).single()
            assertEquals(DenialReason.NO_MATCH, notification.record.reason)
            assertTrue(notification.readAt != null)
        } finally {
            restarted.close()
        }
    }


    @Test
    fun `reaction audit retains the exact target message identity across restart`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-reaction-audit-target").resolve("outbound-audit.db")
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T-TEST"),
        )
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C-TEST"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        val command = EmojiReactionCommand(
            message = MessageReference(conversation, MessageId("1794935736.924989")),
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "reaction-audit-target-request",
        )
        val decision = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T-TEST/channel/C-TEST")),
        ).evaluate(command)
        val allowedRecord = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = OutboundOperationType.EMOJI_REACTION_ADD,
        )
        val deniedCommand = command.copy(
            message = MessageReference(conversation, MessageId("1794935736.924990")),
            action = dev.mariusz.sphinx.domain.EmojiReactionAction.REMOVE,
            requestId = "reaction-audit-denied-target-request",
        )
        val deniedDecision = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing()).evaluate(deniedCommand)
        val deniedRecord = OutboundAuditRecord.build(
            command = deniedCommand,
            decision = deniedDecision,
            operationType = OutboundOperationType.EMOJI_REACTION_REMOVE,
            error = "OUTBOUND_DENIED",
        )

        val firstStore = SqliteOutboundAuditStore(database)
        try {
            firstStore.record(allowedRecord)
            firstStore.notify(deniedRecord)
        } finally {
            firstStore.close()
        }

        val reopened = SqliteOutboundAuditStore(database)
        try {
            val persisted = reopened.listAuditRecords(limit = 10)
            val allowed = persisted.single { it.providerMessageId == "1794935736.924989" }
            assertEquals("slack", allowed.provider)
            assertEquals("T-TEST", allowed.workspaceId)
            assertEquals("channel", allowed.destinationKind)
            assertEquals("C-TEST", allowed.destinationId)
            assertEquals(OutboundOutcome.ALLOWED, allowed.outcome)
            assertEquals("1794935736.924989", allowed.providerMessageId)
            assertEquals(OutboundOperationType.EMOJI_REACTION_ADD, allowed.operationType)
            assertEquals(REDACTED_BODY_DIGEST, allowed.bodyDigest)
            assertEquals(0, allowed.bodyLength)
            assertFalse(allowed.correlationId.contains(command.requestId))

            val denied = persisted.single { it.providerMessageId == "1794935736.924990" }
            assertEquals(OutboundOutcome.DENIED, denied.outcome)
            assertEquals(OutboundOperationType.EMOJI_REACTION_REMOVE, denied.operationType)
            assertEquals("OUTBOUND_DENIED", denied.error)
            assertEquals(REDACTED_BODY_DIGEST, denied.bodyDigest)
            assertEquals(0, denied.bodyLength)
            assertFalse(denied.correlationId.contains(deniedCommand.requestId))

            val notifications = reopened.listNotifications(unreadOnly = true)
            assertEquals(1, notifications.size)
            assertEquals("1794935736.924990", notifications.single().record.providerMessageId)
            assertEquals(OutboundOperationType.EMOJI_REACTION_REMOVE, notifications.single().record.operationType)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `migrates all automation audit metadata columns from a legacy database`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-audit-legacy-denial-column")
        val database = directory.resolve("inbox.db")
        DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE outbound_audit_records (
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
                        error_code TEXT CHECK(error_code IS NULL OR error_code IN (
                            'AUTHENTICATION_REQUIRED',
                            'PROVIDER_UNAVAILABLE',
                            'PROVIDER_FAILED',
                            'UNSUPPORTED_CAPABILITY',
                            'OUTBOUND_DENIED',
                            'PROVIDER_ERROR'
                        )),
                        error_retryable INTEGER CHECK(error_retryable IS NULL OR error_retryable IN (0, 1))
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    INSERT INTO outbound_audit_records(
                        id, occurred_at, correlation_id_hash, provider, workspace_id,
                        destination_kind, destination_id, operation_type, policy_version,
                        outcome, body_digest, body_length, error_code
                    ) VALUES (
                        'legacy-record', '2026-11-25T00:00:00Z',
                        'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
                        'slack', 'T-LEGACY', 'channel', 'C-LEGACY', 'MANUAL', 1,
                        'DENIED', '0123456789abcdef', 5, 'OUTBOUND_DENIED'
                    )
                    """.trimIndent(),
                )
            }
        }

        val store = SqliteOutboundAuditStore(database)
        try {
            val legacyAudit = record(
                occurredAt = Instant.parse("2026-11-26T12:05:00Z"),
                outcome = OutboundOutcome.DENIED,
                reason = null,
            ).copy(
                operationType = OutboundOperationType.AUTOMATIC_REPLY,
                error = "OUTBOUND_DENIED",
                triggerRuleId = "slack-trigger-DIRECT_MESSAGE",
                triggerRuleVersion = "1",
                automationDenialReason = "LOOP_DETECTED",
            )
            store.record(legacyAudit)
            val storedRecords = store.listAuditRecords()
            assertEquals(2, storedRecords.size)
            val legacyRecord = storedRecords.single { it.destinationId == "C-LEGACY" }
            assertNull(legacyRecord.threadRootMessageId)
            assertEquals(REDACTED_BODY_DIGEST, legacyRecord.bodyDigest)
            assertEquals(0, legacyRecord.bodyLength)
            assertEquals("OUTBOUND_DENIED", legacyRecord.error)
            assertNull(legacyRecord.automationDenialReason)
            val automationRecord = storedRecords.single { it.automationDenialReason == "LOOP_DETECTED" }
            assertEquals("slack-trigger-DIRECT_MESSAGE", automationRecord.triggerRuleId)
            assertEquals("1", automationRecord.triggerRuleVersion)
        } finally {
            store.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `automation denial reason and trigger metadata survive a database reopen`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-automation-denial-audit").resolve("inbox.db")
        val denial = record(
            occurredAt = Instant.parse("2026-11-26T12:00:00Z"),
            outcome = OutboundOutcome.DENIED,
            reason = null,
        ).copy(
            operationType = OutboundOperationType.AUTOMATIC_REPLY,
            error = "OUTBOUND_DENIED",
            triggerRuleId = "slack-trigger-DIRECT_MESSAGE",
            triggerRuleVersion = "1",
            automationDenialReason = "RATE_LIMIT_EXCEEDED",
        )

        val first = SqliteOutboundAuditStore(database)
        try {
            first.record(denial)
            first.notify(denial)
        } finally {
            first.close()
        }

        val reopened = SqliteOutboundAuditStore(database)
        try {
            val stored = reopened.listAuditRecords().single()
            assertEquals("OUTBOUND_DENIED", stored.error)
            assertEquals("RATE_LIMIT_EXCEEDED", stored.automationDenialReason)
            assertEquals("slack-trigger-DIRECT_MESSAGE", stored.triggerRuleId)
            assertEquals("1", stored.triggerRuleVersion)
            val notification = reopened.listNotifications(unreadOnly = true).single()
            assertEquals("RATE_LIMIT_EXCEEDED", notification.record.automationDenialReason)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `storage hashes correlation IDs and never persists message body or raw provider error`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-outbound-audit-redaction").resolve("inbox.db")
        val bodySecret = "message-body-secret-do-not-store"
        val correlationSecret = "bearer-token-in-correlation-id"
        val providerSecret = "Bearer provider-response-token"
        val record = record(
            occurredAt = Instant.parse("2026-11-18T18:10:00Z"),
            outcome = OutboundOutcome.FAILURE,
            reason = null,
        ).copy(
            correlationId = correlationSecret,
            bodyDigest = bodySecret,
            error = providerSecret,
            providerPermalink = "https://slack.com/archives/C1/p1?token=private",
        )

        val store = SqliteOutboundAuditStore(database)
        try {
            store.record(record)
            val stored = store.listAuditRecords().single()
            assertFalse(stored.correlationId.contains(correlationSecret))
            assertEquals("PROVIDER_ERROR", stored.error)
            assertEquals(REDACTED_BODY_DIGEST, stored.bodyDigest)
            assertNull(stored.providerPermalink)
            assertEquals(0, stored.bodyLength)

            val columns = DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA table_info(outbound_audit_records)").use { rows ->
                        buildList { while (rows.next()) add(rows.getString("name")) }
                    }
                }
            }
            assertFalse(columns.contains("body"), "No raw message-body column may exist")
            assertTrue(columns.contains("body_digest"))
            assertTrue(columns.contains("body_length"))
            assertTrue(columns.contains("thread_root_message_id"))
            val persistedMetadata = DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT body_digest, body_length FROM outbound_audit_records").use { rows ->
                        check(rows.next())
                        rows.getString("body_digest") to rows.getInt("body_length")
                    }
                }
            }
            assertEquals(REDACTED_BODY_DIGEST to 0, persistedMetadata)
        } finally {
            store.close()
        }
    }


    @Test
    fun `capability aware connector persists real deny allow and sent events through the shared store`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-outbound-audit-pipeline").resolve("inbox.db")
        val store = SqliteOutboundAuditStore(database)
        var providerInvocations = 0

        try {
            val deniedConnector = TestSendConnector(
                store = store,
                policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing()),
                onSend = { providerInvocations++ },
            )
            val denied = deniedConnector.sendMessage(command("U-DENIED", "request-denied"))
            assertTrue(denied is ConnectorResult.Failure)
            assertTrue(denied.error is ConnectorError.OutboundDenied)
            assertEquals(0, providerInvocations)
            assertEquals(listOf(OutboundOutcome.DENIED), store.listAuditRecords().map { it.outcome })
            assertEquals(1, store.listNotifications(unreadOnly = true).size)

            val allowedConnector = TestSendConnector(
                store = store,
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(listOf("slack://T-AUDIT/user/U-ALLOWED")),
                ),
                onSend = { providerInvocations++ },
            )
            val allowed = allowedConnector.sendMessage(command("U-ALLOWED", "request-allowed"))
            assertTrue(allowed is ConnectorResult.Success)
            assertEquals(1, providerInvocations)

            val audit = store.listAuditRecords()
            assertEquals(3, audit.size)
            assertEquals(
                setOf(OutboundOutcome.DENIED, OutboundOutcome.ALLOWED, OutboundOutcome.SENT),
                audit.map { it.outcome }.toSet(),
            )
            val failingConnector = TestSendConnector(
                store = store,
                policy = OutboundAuthorizationPolicy(
                    OutboundAllowlistConfig(listOf("slack://T-AUDIT/user/.*")),
                ),
                onSend = { providerInvocations++ },
                providerResult = ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "raw-private-provider-code",
                        detail = "provider response contains a private token",
                        retryable = true,
                    ),
                ),
            )
            val failed = failingConnector.sendMessage(command("U-FAIL", "request-failed"))
            assertTrue(failed is ConnectorResult.Failure)
            assertEquals(2, providerInvocations)

            val finalAudit = store.listAuditRecords()
            assertEquals(5, finalAudit.size)
            assertEquals(
                setOf(OutboundOutcome.DENIED, OutboundOutcome.ALLOWED, OutboundOutcome.SENT, OutboundOutcome.FAILURE),
                finalAudit.map { it.outcome }.toSet(),
            )
            val failureRecord = finalAudit.single { it.outcome == OutboundOutcome.FAILURE }
            assertEquals("PROVIDER_FAILED", failureRecord.error)
            assertEquals(true, failureRecord.errorRetryable)
            assertFalse(failureRecord.error.orEmpty().contains("raw-private-provider-code"))
            assertFalse(failureRecord.error.orEmpty().contains("private token"))
            assertEquals(1, store.listNotifications(unreadOnly = true).size)
            assertEquals("MSG-SENT", audit.single { it.outcome == OutboundOutcome.SENT }.providerMessageId)
        } finally {
            store.close()
        }
    }

    @Test
    fun `formatted and caller supplied body fingerprints are never persisted`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-outbound-audit-digest").resolve("inbox.db")
        val store = SqliteOutboundAuditStore(database)
        try {
            store.record(
                record(
                    occurredAt = Instant.parse("2026-11-18T18:20:00Z"),
                    outcome = OutboundOutcome.DENIED,
                    reason = DenialReason.NO_MATCH,
                ).copy(bodyDigest = "0123456789abcdef (42 chars)"),
            )
            assertEquals(REDACTED_BODY_DIGEST, store.listAuditRecords().single().bodyDigest)
            assertEquals(0, store.listAuditRecords().single().bodyLength)
        } finally {
            store.close()
        }
    }

    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack")),
        id = WorkspaceId("T-AUDIT"),
    )

    private fun command(destinationId: String, requestId: String) = SendMessageCommand(
        destination = MessagingDestination.User(workspace, UserId(destinationId)),
        body = "Sensitive message content must not be stored",
        requestId = requestId,
    )

    private inner class TestSendConnector(
        store: SqliteOutboundAuditStore,
        policy: OutboundAuthorizationPolicy,
        private val onSend: () -> Unit,
        providerResult: ConnectorResult<SentMessage>? = null,
    ) : CapabilityAwareMessagingConnector(
        descriptor = ConnectorDescriptor(
            provider = ProviderReference(ProviderId("slack")),
            capabilities = ConnectorCapabilities(setOf(ConnectorCapability.SEND_MESSAGES)),
        ),
        outboundPolicy = policy,
        outboundAuditRecorder = store,
        outboundDenialNotifier = store,
    ) {
        private val providerResult = providerResult ?: ConnectorResult.Success(
            SentMessage(
                NormalizedMessage(
                    reference = MessageReference(
                        conversation = ScopedConversationReference(
                            workspace = workspace,
                            id = ConversationId("C-AUDIT"),
                            kind = ConversationKind.PUBLIC_CHANNEL,
                        ),
                        id = MessageId("MSG-SENT"),
                    ),
                    author = UserReference(workspace, UserId("U-SPHINX"), "Sphinx"),
                    sentAt = Instant.parse("2026-11-18T18:20:00Z"),
                    body = "Sent",
                ),
            ),
        )

        override suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> {
            onSend()
            return providerResult
        }
    }

    private fun record(
        occurredAt: Instant,
        outcome: OutboundOutcome,
        reason: DenialReason?,
    ) = OutboundAuditRecord(
        occurredAt = occurredAt,
        correlationId = "request-id-secret",
        provider = "slack",
        workspaceId = "T-SANDBOX",
        destinationKind = "user",
        destinationId = "U-OPERATOR",
        operationType = OutboundOperationType.MANUAL,
        policyVersion = 4,
        outcome = outcome,
        reason = reason,
        matchedRuleIndex = if (outcome == OutboundOutcome.ALLOWED || outcome == OutboundOutcome.SENT) 0 else null,
        bodyDigest = "0123456789abcdef",
        bodyLength = 42,
        providerMessageId = null,
        providerPermalink = null,
        error = null,
    )
}
