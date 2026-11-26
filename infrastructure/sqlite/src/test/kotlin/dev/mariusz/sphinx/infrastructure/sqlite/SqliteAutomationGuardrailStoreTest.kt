package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.automation.AutomationConfig
import dev.mariusz.sphinx.automation.GuardrailDenialReason
import dev.mariusz.sphinx.automation.GuardrailReservationRequest
import dev.mariusz.sphinx.automation.GuardrailReservationResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SqliteAutomationGuardrailStoreTest {
    private fun request(
        eventId: String,
        messageId: String = "in-$eventId",
        authorId: String? = "U-SENDER",
        hash: String = "hash-$eventId",
        threadRootMessageId: String? = null,
    ) = GuardrailReservationRequest(
        destinationKey = "user:T-TEST:U-SENDER",
        conversationId = "C-TEST",
        idempotencyHash = hash,
        triggerEventId = eventId,
        triggerMessageId = messageId,
        triggerAuthorId = authorId,
        threadRootMessageId = threadRootMessageId,
    )

    @Test
    fun `reservations and outbound correlations survive close and reopen`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-guardrail-restart")
        val database = directory.resolve("guardrails.db")
        val first = SqliteAutomationGuardrailStore(database, AutomationConfig())
        val allowed = assertIs<GuardrailReservationResult.Reserved>(first.reserve(request("event-1")))
        first.recordOutbound(allowed.reservationId, "outbound-1", "U-BOT")
        first.close()

        val reopened = SqliteAutomationGuardrailStore(database, AutomationConfig())
        try {
            assertEquals(
                GuardrailDenialReason.IDEMPOTENCY_VIOLATION,
                (reopened.reserve(request("event-1")) as GuardrailReservationResult.Denied).reason,
            )
            assertEquals(
                GuardrailDenialReason.LOOP_DETECTED,
                (reopened.reserve(request("event-echo", messageId = "reply-2", authorId = "U-BOT", threadRootMessageId = "outbound-1")) as GuardrailReservationResult.Denied).reason,
            )
        } finally {
            reopened.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `initializes beside the legacy loop detection table without altering its data`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-guardrail-legacy")
        val database = directory.resolve("guardrails.db")
        DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "CREATE TABLE loop_detection (loop_key TEXT PRIMARY KEY, timestamp INTEGER NOT NULL)",
                )
            }
            connection.prepareStatement(
                "INSERT INTO loop_detection(loop_key, timestamp) VALUES (?, ?)",
            ).use { statement ->
                statement.setString(1, "legacy-loop-key")
                statement.setLong(2, 123L)
                statement.executeUpdate()
            }
        }

        val store = SqliteAutomationGuardrailStore(database, AutomationConfig())
        try {
            assertIs<GuardrailReservationResult.Reserved>(store.reserve(request("fresh-event")))
            DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(
                        "SELECT timestamp FROM loop_detection WHERE loop_key = 'legacy-loop-key'",
                    ).use { result ->
                        assertTrue(result.next())
                        assertEquals(123L, result.getLong("timestamp"))
                    }
                    statement.executeQuery(
                        "SELECT COUNT(*) FROM automation_loop_correlations",
                    ).use { result ->
                        assertTrue(result.next())
                        assertEquals(1, result.getInt(1))
                    }
                }
            }
        } finally {
            store.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `failed later guardrail rolls back earlier rate reservations`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-guardrail-rollback")
        val database = directory.resolve("guardrails.db")
        val config = AutomationConfig(
            rateLimitPerDestination = AutomationConfig.RateLimitConfig(2, 60_000),
            rateLimitPerConversation = AutomationConfig.RateLimitConfig(20, 60_000),
        )
        val store = SqliteAutomationGuardrailStore(database, config)
        try {
            assertIs<GuardrailReservationResult.Reserved>(store.reserve(request("event-1", hash = "same-hash")))
            assertEquals(
                GuardrailDenialReason.IDEMPOTENCY_VIOLATION,
                (store.reserve(request("event-2", hash = "same-hash")) as GuardrailReservationResult.Denied).reason,
            )
            assertIs<GuardrailReservationResult.Reserved>(store.reserve(request("event-3", hash = "different-hash")))
        } finally {
            store.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `independent sqlite connections serialize duplicate reservations`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-guardrail-concurrency")
        val database = directory.resolve("guardrails.db")
        val config = AutomationConfig(
            rateLimitPerDestination = AutomationConfig.RateLimitConfig(100, 60_000),
            rateLimitPerConversation = AutomationConfig.RateLimitConfig(100, 60_000),
        )
        val stores = listOf(
            SqliteAutomationGuardrailStore(database, config),
            SqliteAutomationGuardrailStore(database, config),
        )
        try {
            val results = (0 until 20).map { index ->
                async {
                    stores[index % stores.size].reserve(
                        request("event-$index", messageId = "message-$index", hash = "shared-idempotency-hash"),
                    )
                }
            }.awaitAll()
            assertEquals(1, results.count { it is GuardrailReservationResult.Reserved })
            assertEquals(19, results.count { it is GuardrailReservationResult.Denied && it.reason == GuardrailDenialReason.IDEMPOTENCY_VIOLATION })
        } finally {
            stores.forEach { it.close() }
            directory.toFile().deleteRecursively()
        }
    }
}
