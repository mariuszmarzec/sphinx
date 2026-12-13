package dev.mariusz.sphinx.infrastructure.sqlite

import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SqliteEmojiReactionProposalStoreTest {

    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )

    private val conversation = ScopedConversationReference(
        workspace = workspace,
        id = ConversationId("C-TEST"),
        kind = ConversationKind.PUBLIC_CHANNEL,
    )

    private val messageRef = MessageReference(conversation, MessageId("123.456"))

    private fun createStore(database: java.nio.file.Path, clock: Clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))) =
        SqliteEmojiReactionProposalStore(database, clock)

    @Test
    fun `prepare creates pending proposal and persists to database`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            val proposal = store.prepare(command)

            assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, proposal.status)
            assertEquals("req-1", proposal.requestId)
            assertEquals("thumbsup", proposal.emoji)
            assertEquals(EmojiReactionAction.ADD, proposal.action)
            assertEquals("slack://T-TEST/channel/C-TEST", proposal.canonicalDestination)
            assertEquals(Instant.parse("2026-11-20T12:05:00Z"), proposal.expiresAt)
        } finally {
            store.close()
        }
    }

    @Test
    fun `same requestId with same payload returns existing proposal`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            val first = store.prepare(command)
            val second = store.prepare(command)

            assertEquals(first, second)
            assertEquals(1, store.allProposals().size)
        } finally {
            store.close()
        }
    }

    @Test
    fun `same requestId with different payload fails with REQUEST_ID_CONFLICT`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command1 = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )
            val command2 = EmojiReactionCommand(
                message = messageRef,
                emoji = "heart",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command1)
            assertFailsWith<IllegalStateException> { store.prepare(command2) }
            assertEquals(1, store.allProposals().size)
        } finally {
            store.close()
        }
    }

    @Test
    fun `proposal persists across close and reopen`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))

        var store = createStore(database, clock)
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )
        store.prepare(command)
        store.close()

        // Reopen
        store = createStore(database, clock)
        try {
            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, proposal?.status)
            assertEquals("req-1", proposal?.requestId)
            assertEquals("thumbsup", proposal?.emoji)
        } finally {
            store.close()
        }
    }

    @Test
    fun `terminal state persists across close and reopen`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))

        var store = createStore(database, clock)
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )
        store.prepare(command)
        store.confirm("req-1", clock.instant())
        store.close()

        // Reopen
        store = createStore(database, clock)
        try {
            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, proposal?.status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `expired proposal becomes EXPIRED terminal and survives reopen`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))

        var store = createStore(database, clock)
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )
        store.prepare(command)
        clock.advance(Duration.ofMinutes(6))
        store.getProposal("req-1") // triggers expiry
        store.close()

        // Reopen after expiry
        store = createStore(database, clock)
        try {
            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.EXPIRED, proposal?.status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `confirm uses CAS and only one wins`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )
            store.prepare(command)

            // Two concurrent confirms - only one should succeed in transitioning
            val result1 = store.confirm("req-1", clock.instant())
            val result2 = store.confirm("req-1", clock.instant())

            // Both should return CONSUMED (the second returns stored terminal result)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, result1.status)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, result2.status)
            assertEquals(1, store.allProposals().size)
        } finally {
            store.close()
        }
    }

    @Test
    fun `deny transitions to DENIED terminal state`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command)
            store.deny("req-1", "NO_MATCH", clock.instant())

            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.DENIED, proposal?.status)
            assertEquals("NO_MATCH", proposal?.denialReason)
        } finally {
            store.close()
        }
    }

    @Test
    fun `proposal retains requestId for 90 days after expiry`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command)
            clock.advance(Duration.ofDays(90).plus(Duration.ofMinutes(6)))

            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.EXPIRED, proposal?.status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `missing requestId fails fast`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "",
            )

            assertFailsWith<IllegalArgumentException> { store.prepare(command) }
        } finally {
            store.close()
        }
    }

    @Test
    fun `missing emoji fails fast`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            assertFailsWith<IllegalArgumentException> { store.prepare(command) }
        } finally {
            store.close()
        }
    }

    @Test
    fun `deny on already terminal proposal is no-op`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command)
            store.confirm("req-1", clock.instant()) // CONSUMED
            store.deny("req-1", "NO_MATCH", clock.instant()) // should not change state

            val proposal = store.getProposal("req-1")
            assertNotNull(proposal)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, proposal?.status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `confirm on denied proposal returns DENIED`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command)
            store.deny("req-1", "NO_MATCH", clock.instant())
            val result = store.confirm("req-1", clock.instant())

            assertEquals(EmojiReactionProposalStatus.DENIED, result.status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `confirm on expired proposal returns EXPIRED`() = runBlocking {
        val database = Files.createTempDirectory("sphinx-emoji-proposal").resolve("proposals.db")
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val store = createStore(database, clock)
        try {
            val command = EmojiReactionCommand(
                message = messageRef,
                emoji = "thumbsup",
                action = EmojiReactionAction.ADD,
                requestId = "req-1",
            )

            store.prepare(command)
            clock.advance(Duration.ofMinutes(6))
            val result = store.confirm("req-1", clock.instant())

            assertEquals(EmojiReactionProposalStatus.EXPIRED, result.status)
        } finally {
            store.close()
        }
    }

    private class MutableClock(private var instant: Instant) : Clock() {
        override fun getZone(): java.time.ZoneId = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = this
        override fun instant(): Instant = instant
        fun advance(duration: Duration) {
            instant = instant.plus(duration)
        }
    }
}