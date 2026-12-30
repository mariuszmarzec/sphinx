package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.hasSameReactionPayload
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
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SqliteEmojiReactionProposalStoreTest {
    private val now = Instant.parse("2026-12-17T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `proposal persists exact message identity across store restart`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-store-restart")
        val database = directory.resolve("reactions.db")
        val command = command()
        val first = SqliteEmojiReactionProposalStore(database, clock)
        val inserted = first.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, inserted.status)
        first.close()

        val reopened = SqliteEmojiReactionProposalStore(database, clock)
        val read = reopened.find("T-TEST", command.requestId)
        assertNotNull(read)
        assertTrue(read.toCommand().hasSameReactionPayload(command))
        assertEquals("1794935736.924989", read.message.id.value)
        assertEquals("C-TEST", read.message.conversation.id.value)
        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, read.status)
        reopened.close()
    }

    @Test
    fun `migrates an existing proposal database before storing thread root identity`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-thread-legacy-db")
        val database = directory.resolve("reactions.db")
        java.sql.DriverManager.getConnection("jdbc:sqlite:$database").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE emoji_reaction_proposals (
                        workspace_id TEXT NOT NULL,
                        request_id TEXT NOT NULL,
                        payload_fingerprint TEXT NOT NULL,
                        provider_id TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        conversation_kind TEXT NOT NULL,
                        message_id TEXT NOT NULL,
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
                    """.trimIndent(),
                )
            }
        }

        val command = command(threadRootMessageId = "1794935682.674949")
        val store = SqliteEmojiReactionProposalStore(database, clock)
        try {
            store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
            assertEquals(
                "1794935682.674949",
                store.find("T-TEST", command.requestId)?.message?.threadRootMessageId?.value,
            )
        } finally {
            store.close()
        }
    }

    @Test
    fun `thread root identity persists across store restart and cannot replay for a different thread`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-thread-store-restart")
        val database = directory.resolve("reactions.db")
        val command = command(threadRootMessageId = "1794935682.674949")
        val first = SqliteEmojiReactionProposalStore(database, clock)
        first.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        first.close()

        val reopened = SqliteEmojiReactionProposalStore(database, clock)
        try {
            val read = reopened.find("T-TEST", command.requestId)
            assertNotNull(read)
            assertEquals("1794935682.674949", read.message.threadRootMessageId?.value)
            assertTrue(read.toCommand().hasSameReactionPayload(command))

            val differentThread = command(threadRootMessageId = "1794935682.674950")
            assertFailsWith<IllegalStateException> {
                runBlocking {
                    reopened.prepare(
                        differentThread,
                        "slack://T-TEST/channel/C-TEST",
                        now.plusSeconds(300),
                    )
                }
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `same request replays while a different exact message conflicts`() = runBlocking {
        val store = store()
        val command = command()
        val first = store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        val retry = store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        assertEquals(first, retry)

        val conflictingPayloads = listOf(
            command(messageId = "1794935736.924990"),
            command(emoji = "heart"),
            command(action = EmojiReactionAction.REMOVE),
            command(conversationId = "C-OTHER"),
        )
        conflictingPayloads.forEach { conflicting ->
            assertFailsWith<IllegalStateException> {
                runBlocking {
                    store.prepare(
                        conflicting,
                        "slack://T-TEST/channel/C-TEST",
                        now.plusSeconds(300),
                    )
                }
            }
        }
        store.close()
    }

    @Test
    fun `concurrent prepare with one request id replays the same proposal across store instances`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-store-prepare-race")
        val database = directory.resolve("reactions.db")
        val firstStore = SqliteEmojiReactionProposalStore(database, clock)
        val secondStore = SqliteEmojiReactionProposalStore(database, clock)
        val command = command()

        val results = coroutineScope {
            val first = async {
                firstStore.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
            }
            val second = async {
                secondStore.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
            }
            listOf(first.await(), second.await())
        }
        assertEquals(results[0], results[1])
        assertEquals(1, listOfNotNull(
            firstStore.find("T-TEST", command.requestId),
            secondStore.find("T-TEST", command.requestId),
        ).distinctBy { it.requestId }.size)
        firstStore.close()
        secondStore.close()
    }

    @Test
    fun `claim is single use and consumed result remains durable after ninety one days`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-claim-retention")
        val database = directory.resolve("reactions.db")
        val command = command()
        try {
            val store = SqliteEmojiReactionProposalStore(database, clock)
            try {
                store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))

                val claim = store.claimForConfirmation("T-TEST", command.requestId, now)
                assertTrue(claim.acquired)
                assertEquals(EmojiReactionProposalStatus.CONFIRMING, claim.proposal?.status)

                val duplicate = store.claimForConfirmation("T-TEST", command.requestId, now)
                assertFalse(duplicate.acquired)
                assertEquals(EmojiReactionProposalStatus.CONFIRMING, duplicate.proposal?.status)

                val outcome = EmojiReactionResult(command.message, command.emoji, command.action, true, "added")
                val completed = store.complete("T-TEST", command.requestId, outcome, null, now.plusSeconds(1))
                assertEquals(EmojiReactionProposalStatus.CONSUMED, completed.status)
                // Persistence preserves the exact provider/workspace/conversation/message IDs;
                // display names and permalinks are presentation metadata and are intentionally not stored.
                assertEquals(outcome.copy(message = completed.message), completed.outcome)

                val afterCompletion = store.claimForConfirmation("T-TEST", command.requestId, now.plusSeconds(2))
                assertFalse(afterCompletion.acquired)
                assertEquals(EmojiReactionProposalStatus.CONSUMED, afterCompletion.proposal?.status)
            } finally {
                store.close()
            }

            val afterNinetyOneDays = SqliteEmojiReactionProposalStore(
                database,
                Clock.fixed(now.plusSeconds(91L * 24 * 60 * 60), ZoneOffset.UTC),
            )
            try {
                val retained = afterNinetyOneDays.find("T-TEST", command.requestId)
                assertEquals(EmojiReactionProposalStatus.CONSUMED, retained?.status)
                assertEquals(
                    retained,
                    afterNinetyOneDays.prepare(
                        command,
                        "slack://T-TEST/channel/C-TEST",
                        now.plusSeconds(92L * 24 * 60 * 60),
                    ),
                    "A terminal requestId must continue replaying its durable result after 90 days",
                )
                assertFailsWith<IllegalStateException> {
                    runBlocking {
                        afterNinetyOneDays.prepare(
                            command(messageId = "1794935736.924990"),
                            "slack://T-TEST/channel/C-TEST",
                            now.plusSeconds(92L * 24 * 60 * 60),
                        )
                    }
                }
            } finally {
                afterNinetyOneDays.close()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `claim is atomic across independently opened store instances`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-store-cas")
        val database = directory.resolve("reactions.db")
        val firstStore = SqliteEmojiReactionProposalStore(database, clock)
        val secondStore = SqliteEmojiReactionProposalStore(database, clock)
        val command = command()
        firstStore.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))

        val results = coroutineScope {
            val first = async { firstStore.claimForConfirmation("T-TEST", command.requestId, now) }
            val second = async { secondStore.claimForConfirmation("T-TEST", command.requestId, now) }
            listOf(first.await(), second.await())
        }
        assertEquals(1, results.count { it.acquired })
        assertTrue(results.all { it.proposal?.status == EmojiReactionProposalStatus.CONFIRMING })
        firstStore.close()
        secondStore.close()
    }

    @Test
    fun `claim expires at deadline and cannot be revived`() = runBlocking {
        val store = store()
        val command = command()
        store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))

        val claim = store.claimForConfirmation("T-TEST", command.requestId, now.plusSeconds(300))
        assertFalse(claim.acquired)
        assertEquals(EmojiReactionProposalStatus.EXPIRED, claim.proposal?.status)
        assertEquals(EmojiReactionProposalStatus.EXPIRED, store.find("T-TEST", command.requestId)?.status)
        store.close()
    }

    @Test
    fun `pending cancellation is terminal and does not claim provider operation`() = runBlocking {
        val store = store()
        val command = command()
        store.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))

        val cancelled = store.cancel("T-TEST", command.requestId, now.plusSeconds(1))
        assertEquals(EmojiReactionProposalStatus.DENIED, cancelled?.status)
        assertEquals("OPERATOR_CANCELLED", cancelled?.denialReason)
        assertFalse(store.claimForConfirmation("T-TEST", command.requestId, now.plusSeconds(2)).acquired)
        store.close()
    }

    @Test
    fun `confirming claim survives restart and remains non retryable`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-reaction-store-confirming")
        val database = directory.resolve("reactions.db")
        val command = command()
        val first = SqliteEmojiReactionProposalStore(database, clock)
        first.prepare(command, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        assertTrue(first.claimForConfirmation("T-TEST", command.requestId, now).acquired)
        first.close()

        val reopened = SqliteEmojiReactionProposalStore(database, clock)
        val afterRestart = reopened.claimForConfirmation("T-TEST", command.requestId, now.plusSeconds(1))
        assertFalse(afterRestart.acquired)
        assertEquals(EmojiReactionProposalStatus.CONFIRMING, afterRestart.proposal?.status)
        reopened.close()
    }


    @Test
    fun `request ids are scoped to workspace`() = runBlocking {
        val store = store()
        val first = command(workspaceId = "T-TEST")
        val second = command(workspaceId = "T-OTHER")
        val a = store.prepare(first, "slack://T-TEST/channel/C-TEST", now.plusSeconds(300))
        val b = store.prepare(second, "slack://T-OTHER/channel/C-TEST", now.plusSeconds(300))
        assertEquals(first.requestId, a.requestId)
        assertEquals(second.requestId, b.requestId)
        assertNotNull(store.find("T-TEST", first.requestId))
        assertNotNull(store.find("T-OTHER", second.requestId))
        store.close()
    }

    private fun store(): SqliteEmojiReactionProposalStore {
        val directory = Files.createTempDirectory("sphinx-reaction-store")
        return SqliteEmojiReactionProposalStore(directory.resolve("reactions.db"), clock)
    }

    private fun command(
        workspaceId: String = "T-TEST",
        conversationId: String = "C-TEST",
        messageId: String = "1794935736.924989",
        emoji: String = "thumbsup",
        action: EmojiReactionAction = EmojiReactionAction.ADD,
        threadRootMessageId: String? = null,
    ): EmojiReactionCommand {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId(workspaceId),
        )
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId(conversationId),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        return EmojiReactionCommand(
            message = MessageReference(
                conversation = conversation,
                id = MessageId(messageId),
                threadRootMessageId = threadRootMessageId?.let(::MessageId),
            ),
            emoji = emoji,
            action = action,
            requestId = "same-request-id",
        )
    }
}
