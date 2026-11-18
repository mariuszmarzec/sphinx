package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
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
            assertTrue(restarted.listNotifications(unreadOnly = true).isEmpty())
            val notification = restarted.listNotifications(unreadOnly = false).single()
            assertEquals(DenialReason.NO_MATCH, notification.record.reason)
            assertTrue(notification.readAt != null)
        } finally {
            restarted.close()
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
            assertEquals(sha256Prefix(bodySecret), stored.bodyDigest)
            assertNull(stored.providerPermalink)
            assertEquals(42, stored.bodyLength)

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
        } finally {
            store.close()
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

    private fun sha256Prefix(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
}
