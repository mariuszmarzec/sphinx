package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.GuardrailReservationRequest
import dev.mariusz.sphinx.automation.GuardrailReservationResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.security.REDACTED_BODY_DIGEST
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SqliteSharedDatabaseConcurrencyTest {
    @Test
    fun `failed schema initialization closes its jdbc connection`() {
        val database = Files.createTempDirectory("sphinx-sqlite-init-failure").resolve("inbox.db")
        val connection = DriverManager.getConnection("jdbc:sqlite:$database")
        val initializationFailure = IllegalStateException("simulated schema migration failure")

        val thrown = assertFailsWith<IllegalStateException> {
            initializeSqliteConnection(connection) {
                throw initializationFailure
            }
        }

        assertSame(initializationFailure, thrown)
        assertTrue(connection.isClosed, "A failed SQLite initializer must not leak its JDBC handle")
    }

    @Test
    fun `inbox audit and guardrail stores initialize and write concurrently to one database`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-shared-sqlite-startup").resolve("inbox.db")

        // Desktop opens three independent JDBC connections against this same file.
        // Starting them concurrently exercises the WAL lock before any application work.
        val inboxResultTask = async(Dispatchers.IO) {
            runCatching { SqliteInboxRepository(database) }
        }
        val auditResultTask = async(Dispatchers.IO) {
            runCatching { SqliteOutboundAuditStore(database) }
        }
        val guardrailResultTask = async(Dispatchers.IO) {
            runCatching { SqliteAutomationGuardrailStore(database, AutomationConfig()) }
        }

        val inboxResult = inboxResultTask.await()
        val auditResult = auditResultTask.await()
        val guardrailResult = guardrailResultTask.await()
        val initializationFailure = listOfNotNull(
            inboxResult.exceptionOrNull(),
            auditResult.exceptionOrNull(),
            guardrailResult.exceptionOrNull(),
        ).firstOrNull()
        if (initializationFailure != null) {
            inboxResult.getOrNull()?.close()
            auditResult.getOrNull()?.close()
            guardrailResult.getOrNull()?.close()
            throw initializationFailure
        }

        val inbox = inboxResult.getOrThrow()
        val audit = auditResult.getOrThrow()
        val guardrails = guardrailResult.getOrThrow()
        try {
            val inboxWrite = async {
                inbox.addIncomingMessage(
                    IncomingMessage(
                        id = MessageId("1712345678.000100"),
                        source = MessageSourceType.SLACK,
                        conversation = ConversationReference(
                            id = ConversationId("C-SQLITE-TEST"),
                            name = "sqlite-test",
                            kind = ConversationKind.PUBLIC_CHANNEL,
                        ),
                        sender = Person(PersonId("U-SQLITE-TEST"), "SQLite test"),
                        text = "Concurrent shared database initialization",
                        sentAt = Instant.parse("2026-12-12T10:00:00Z"),
                        collectedAt = Instant.parse("2026-12-12T10:00:01Z"),
                    ),
                )
            }
            val auditWrite = async {
                audit.record(
                    OutboundAuditRecord(
                        occurredAt = Instant.parse("2026-12-12T10:00:02Z"),
                        correlationId = "sqlite-concurrent-startup",
                        provider = "slack",
                        workspaceId = "T-SQLITE-TEST",
                        destinationKind = "user",
                        destinationId = "U-SQLITE-TEST",
                        operationType = OutboundOperationType.MANUAL,
                        policyVersion = 1,
                        outcome = OutboundOutcome.DENIED,
                        reason = null,
                        matchedRuleIndex = null,
                        bodyDigest = REDACTED_BODY_DIGEST,
                        bodyLength = 0,
                        providerMessageId = null,
                        providerPermalink = null,
                        error = null,
                    ),
                )
            }
            val guardrailWrite = async {
                guardrails.reserve(
                    GuardrailReservationRequest(
                        destinationKey = "user:T-SQLITE-TEST:U-SQLITE-TEST",
                        conversationId = "C-SQLITE-TEST",
                        idempotencyHash = "sqlite-concurrent-startup-hash",
                        triggerEventId = "sqlite-concurrent-startup-event",
                        triggerMessageId = "sqlite-concurrent-startup-message",
                        triggerAuthorId = "U-SQLITE-TEST",
                    ),
                )
            }

            assertTrue(inboxWrite.await())
            auditWrite.await()
            assertIs<GuardrailReservationResult.Reserved>(guardrailWrite.await())
            assertEquals(1, inbox.getInboxItems().size)
            assertEquals(1, audit.listAuditRecords().size)
        } finally {
            inbox.close()
            audit.close()
            guardrails.close()
        }
    }
}
