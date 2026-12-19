package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ManualSendConfirmationServiceTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )

    @Test
    fun `prepare exposes exact payload but never invokes provider`() = runBlocking {
        var sends = 0
        val service = service(sender = MessageSender {
            sends++
            ConnectorResult.Success(sentMessage())
        })

        val proposal = service.prepare(command())

        assertEquals("Alex", proposal.destinationLabel)
        assertEquals("slack://T-TEST/user/U-ALEX", proposal.destinationAddress)
        assertEquals("Exact message body", proposal.body)
        assertEquals("request-1", proposal.requestId)
        assertEquals(Instant.parse("2026-11-20T12:05:00Z"), proposal.expiresAt)
        assertEquals(0, sends)
        assertEquals(listOf(proposal), service.pendingProposals())
    }

    @Test
    fun `proposal channel address and fallback label use raw identifier values`() = runBlocking {
        val service = service(sender = MessageSender {
            error("Preparing a proposal must never invoke the provider")
        })

        val proposal = service.prepare(
            SendMessageCommand(
                destination = MessagingDestination.Channel(
                    workspace,
                    ConversationId("C-ROOM"),
                ),
                body = "Channel proposal",
                requestId = "request-channel-1",
            ),
        )

        assertEquals("Channel C-ROOM", proposal.destinationLabel)
        assertEquals("slack://T-TEST/channel/C-ROOM", proposal.destinationAddress)
        assertEquals(1, service.pendingProposals().size)
    }

    @Test
    fun `thread reply proposal preserves the exact root identity for Desktop review`() = runBlocking {
        val service = service(sender = MessageSender {
            error("Preparing a proposal must never invoke the provider")
        })
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C-ROOM"),
            kind = ConversationKind.PUBLIC_CHANNEL,
            displayName = "general",
        )
        val command = SendMessageCommand(
            destination = MessagingDestination.Channel(workspace, ConversationId("C-ROOM"), "general"),
            body = "Thread proposal",
            thread = ThreadReference(
                rootMessage = MessageReference(
                    conversation = conversation,
                    id = MessageId("1794935682.674949"),
                ),
            ),
            requestId = "request-thread-1",
        )

        val proposal = service.prepare(command)

        assertEquals("1794935682.674949", proposal.threadRootMessageId)
        assertEquals(proposal, service.pendingProposals().single())
    }

    @Test
    fun `confirmation is single use even after successful provider send`() = runBlocking {
        var sends = 0
        val service = service(sender = MessageSender {
            sends++
            ConnectorResult.Success(sentMessage())
        })
        val proposal = service.prepare(command())

        assertIs<ManualSendConfirmationResult.Sent>(service.confirmFromOperatorUi(proposal.confirmationId))
        assertEquals(
            ManualSendConfirmationResult.Rejected(ManualSendRejection.NOT_FOUND_OR_EXPIRED),
            service.confirmFromOperatorUi(proposal.confirmationId),
        )
        assertEquals(1, sends)
        assertTrue(service.pendingProposals().isEmpty())
        assertFailsWith<IllegalStateException> {
            service.prepare(command())
        }
        assertEquals(1, sends)
    }

    @Test
    fun `operator confirmation invokes the dedicated approved-send path exactly once`() = runBlocking {
        var regularSends = 0
        val approvedCommands = mutableListOf<SendMessageCommand>()
        val service = ManualSendConfirmationService(
            sender = MessageSender {
                regularSends++
                ConnectorResult.Success(sentMessage())
            },
            operatorApprovedSender = { approvedCommand ->
                approvedCommands += approvedCommand
                ConnectorResult.Success(sentMessage())
            },
        )
        val exactCommand = command()
        val proposal = service.prepare(exactCommand)

        assertIs<ManualSendConfirmationResult.Sent>(service.confirmFromOperatorUi(proposal.confirmationId))
        assertEquals(0, regularSends)
        assertEquals(listOf(exactCommand), approvedCommands)
        assertIs<ManualSendConfirmationResult.Rejected>(service.confirmFromOperatorUi(proposal.confirmationId))
        assertEquals(1, approvedCommands.size)
    }

    @Test
    fun `expired proposal is removed and cannot send`() = runBlocking {
        var sends = 0
        val clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z"))
        val service = service(
            sender = MessageSender {
                sends++
                ConnectorResult.Success(sentMessage())
            },
            clock = clock,
        )
        val proposal = service.prepare(command())
        clock.advance(Duration.ofMinutes(5))

        assertIs<ManualSendConfirmationResult.Rejected>(
            service.confirmFromOperatorUi(proposal.confirmationId),
        )
        assertTrue(service.pendingProposals().isEmpty())
        assertEquals(0, sends)
    }

    @Test
    fun `two concurrent UI confirmations invoke provider at most once`() = runBlocking {
        val sends = AtomicInteger()
        val service = service(sender = MessageSender {
            sends.incrementAndGet()
            ConnectorResult.Success(sentMessage())
        })
        val proposal = service.prepare(command())

        val first = async { service.confirmFromOperatorUi(proposal.confirmationId) }
        val second = async { service.confirmFromOperatorUi(proposal.confirmationId) }
        val results = listOf(first.await(), second.await())

        assertEquals(1, results.count { it is ManualSendConfirmationResult.Sent })
        assertEquals(1, results.count { it is ManualSendConfirmationResult.Rejected })
        assertEquals(1, sends.get())
    }

    @Test
    fun `request retry returns same active confirmation rather than duplicating proposal`() = runBlocking {
        val ids = AtomicInteger()
        val service = service(
            sender = MessageSender { ConnectorResult.Success(sentMessage()) },
            idGenerator = { "confirmation-${ids.incrementAndGet()}" },
        )

        val first = service.prepare(command())
        val retry = service.prepare(command())

        assertEquals(first, retry)
        assertEquals(1, ids.get())
    }

    @Test
    fun `request ID cannot be reused for a different recipient or body`() = runBlocking {
        val service = service(sender = MessageSender {
            throw AssertionError("A conflicting retry must not reach provider")
        })

        service.prepare(command())
        val conflicting = command().copy(
            destination = MessagingDestination.User(workspace, UserId("U-OTHER"), "Other"),
            body = "Different body",
        )

        assertFailsWith<IllegalStateException> { service.prepare(conflicting) }
        assertEquals(1, service.pendingProposals().size)
    }

    @Test
    fun `cancelled proposal cannot be confirmed`() = runBlocking {
        val service = service(sender = MessageSender {
            throw AssertionError("Cancelled proposal must not reach provider")
        })
        val proposal = service.prepare(command())

        assertTrue(service.cancelFromOperatorUi(proposal.confirmationId))
        assertFalse(service.cancelFromOperatorUi(proposal.confirmationId))
        assertIs<ManualSendConfirmationResult.Rejected>(
            service.confirmFromOperatorUi(proposal.confirmationId),
        )
        assertFailsWith<IllegalStateException> {
            service.prepare(command())
        }
    }

    @Test
    fun `provider denial is returned as failure and token remains consumed`() = runBlocking {
        var sends = 0
        val service = service(sender = MessageSender {
            sends++
            ConnectorResult.Failure(
                ConnectorError.OutboundDenied("slack://T-TEST/user/U-ALEX", "NO_MATCH", 4),
            )
        })
        val proposal = service.prepare(command())

        val result = service.confirmFromOperatorUi(proposal.confirmationId)

        assertIs<ManualSendConfirmationResult.Failed>(result)
        assertIs<ConnectorError.OutboundDenied>(result.error)
        assertEquals(1, sends)
        assertIs<ManualSendConfirmationResult.Rejected>(
            service.confirmFromOperatorUi(proposal.confirmationId),
        )
    }

    private fun service(
        sender: MessageSender,
        clock: Clock = MutableClock(Instant.parse("2026-11-20T12:00:00Z")),
        idGenerator: () -> String = { "confirmation-1" },
    ) = ManualSendConfirmationService(sender, clock, idGenerator)

    private fun command() = SendMessageCommand(
        destination = MessagingDestination.User(workspace, UserId("U-ALEX"), "Alex"),
        body = "Exact message body",
        requestId = "request-1",
    )

    private fun sentMessage() = SentMessage(
        NormalizedMessage(
            reference = MessageReference(
                ScopedConversationReference(
                    workspace,
                    ConversationId("D-ALEX"),
                    ConversationKind.DIRECT_MESSAGE,
                ),
                MessageId("100.1"),
            ),
            author = UserReference(workspace, UserId("U-BOT"), "Sphinx"),
            sentAt = Instant.parse("2026-11-20T12:01:00Z"),
            body = "Exact message body",
        ),
    )

    private class MutableClock(private var instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = instant
        fun advance(duration: Duration) {
            instant = instant.plus(duration)
        }
    }
}
