package dev.mariusz.sphinx.application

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
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class EmojiReactionProposalStoreTest {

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

    private val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))

    private val store = InMemoryEmojiReactionProposalStore(clock)

    @Test
    fun `prepare creates pending proposal with requestId and expiresAt`() = runBlocking {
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
        assertNotNull(proposal.preparedAt)
    }

    @Test
    fun `same requestId with same payload returns existing proposal`() = runBlocking {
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
    }

    @Test
    fun `same requestId with different payload fails with REQUEST_ID_CONFLICT`() = runBlocking {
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
    }

    @Test
    fun `expired proposal becomes terminal and cannot be confirmed`() = runBlocking {
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )

        val proposal = store.prepare(command)
        clock.advance(Duration.ofMinutes(6))

        val expiredProposal = store.getProposal("req-1")
        assertNotNull(expiredProposal)
        assertEquals(EmojiReactionProposalStatus.EXPIRED, expiredProposal?.status)
    }

    @Test
    fun `confirm transitions from PENDING_REVIEW to CONSUMED atomically`() = runBlocking {
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )

        store.prepare(command)

        val result = store.confirm("req-1", clock.instant())

        assertEquals(EmojiReactionProposalStatus.CONSUMED, result.status)
        assertEquals("req-1", result.requestId)
    }

    @Test
    fun `second confirm on same requestId returns stored terminal result`() = runBlocking {
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )

        store.prepare(command)
        store.confirm("req-1", clock.instant())

        val result = store.confirm("req-1", clock.instant())

        assertEquals(EmojiReactionProposalStatus.CONSUMED, result.status)
        assertEquals("req-1", result.requestId)
    }

    @Test
    fun `confirm on expired proposal returns EXPIRED`() = runBlocking {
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
    }

    @Test
    fun `deny transitions to DENIED terminal state`() = runBlocking {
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
    }

    @Test
    fun `proposal retains requestId for 90 days after expiry`() = runBlocking {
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
    }

    @Test
    fun `missing requestId fails fast`() = runBlocking {
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "",
        )

        assertFailsWith<IllegalArgumentException> { store.prepare(command) }
    }

    @Test
    fun `missing emoji fails fast`() = runBlocking {
        val command = EmojiReactionCommand(
            message = messageRef,
            emoji = "",
            action = EmojiReactionAction.ADD,
            requestId = "req-1",
        )

        assertFailsWith<IllegalArgumentException> { store.prepare(command) }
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