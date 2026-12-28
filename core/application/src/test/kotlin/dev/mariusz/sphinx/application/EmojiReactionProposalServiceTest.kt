package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.SlackNameAllowlistRule
import dev.mariusz.sphinx.security.SlackNameDestinationKind
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

class EmojiReactionProposalServiceTest {
    private val now = Instant.parse("2026-12-17T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `operator confirmation invokes connector only once`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()
        val prepared = service.prepare(command)
        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, prepared.status)

        val confirmed = service.confirmFromOperatorUi("T-TEST", command.requestId)
        assertEquals(EmojiReactionProposalStatus.CONSUMED, confirmed?.status)
        assertEquals(true, confirmed?.outcome?.changed)

        val retry = service.confirmFromOperatorUi("T-TEST", command.requestId)
        assertEquals(EmojiReactionProposalStatus.CONSUMED, retry?.status)
        assertEquals(1, connector.calls)
        service.close()
    }

    @Test
    fun `concurrent operator confirmations still invoke provider once`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()
        service.prepare(command)

        coroutineScope {
            val first = async { service.confirmFromOperatorUi("T-TEST", command.requestId) }
            val second = async { service.confirmFromOperatorUi("T-TEST", command.requestId) }
            assertEquals(EmojiReactionProposalStatus.CONSUMED, first.await()?.status)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, second.await()?.status)
        }
        assertEquals(1, connector.calls)
        service.close()
    }

    @Test
    fun `allowlisted MCP reaction executes immediately without Desktop confirmation and replays once`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()

        val executed = service.executeIfAllowlisted(command)

        assertEquals(EmojiReactionProposalStatus.CONSUMED, executed.status)
        assertEquals(true, executed.outcome?.changed)
        assertEquals(1, connector.calls)
        assertTrue(service.proposalsForOperator().isEmpty(), "Allowlisted MCP requests must not remain in the Desktop review queue")

        val replay = service.executeIfAllowlisted(command)
        assertEquals(EmojiReactionProposalStatus.CONSUMED, replay.status)
        assertEquals(true, replay.outcome?.changed)
        assertEquals(1, connector.calls, "An identical requestId must never invoke the provider twice")
        service.close()
    }

    @Test
    fun `same emoji can be added to different messages on one allowlisted destination`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val firstCommand = command()
        val secondCommand = firstCommand.copy(
            message = MessageReference(
                conversation = firstCommand.message.conversation,
                id = MessageId("1794935736.924990"),
            ),
            requestId = "service-second-message-request-id",
        )

        val first = service.executeIfAllowlisted(firstCommand)
        val second = service.executeIfAllowlisted(secondCommand)

        assertEquals(EmojiReactionProposalStatus.CONSUMED, first.status)
        assertEquals(EmojiReactionProposalStatus.CONSUMED, second.status)
        assertEquals(first.emoji, second.emoji)
        assertEquals(first.message.id.value, "1794935736.924989")
        assertEquals(second.message.id.value, "1794935736.924990")
        assertEquals(2, connector.calls, "A different exact message/requestId is a distinct allowed operation")
        service.close()
    }

    @Test
    fun `legacy pending reaction is hidden from Desktop and a fresh MCP request executes it`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()

        val legacyPending = service.prepare(command)
        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, legacyPending.status)
        assertTrue(service.proposalsForOperator().isEmpty(), "Legacy pending rows are no longer Desktop confirmation tasks")

        val executed = service.executeIfAllowlisted(command)
        assertEquals(EmojiReactionProposalStatus.CONSUMED, executed.status)
        assertEquals(true, executed.outcome?.changed)
        assertEquals(1, connector.calls)
        service.close()
    }

    @Test
    fun `non allowlisted MCP reaction is denied without Desktop review or provider invocation`() = runBlocking {
        val connector = FakeReactionConnector()
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing(), clock)
        val service = service(connector, policy)

        val denied = service.executeIfAllowlisted(command())

        assertEquals(EmojiReactionProposalStatus.DENIED, denied.status)
        assertEquals("NO_RULES_CONFIGURED", denied.denialReason)
        assertEquals(0, connector.calls)
        assertTrue(service.proposalsForOperator().isEmpty())
        service.close()
    }

    @Test
    fun `channel reaction proposal resolves channel name before applying typed name allowlist`() = runBlocking {
        val destination = MessagingDestination.Channel(
            workspace = dmWorkspace(),
            conversationId = ConversationId("C123456"),
            channelName = "ventures-engineer-android",
        )
        val connector = FakeReactionConnector(resolvedDestination = destination)
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule(
                        workspaceId = "T123456",
                        destinationKind = SlackNameDestinationKind.CHANNEL,
                        regex = "^ventures-engineer-.*$",
                    ),
                ),
            ),
            clock,
        )
        val service = service(connector, policy)

        val prepared = service.prepare(channelCommand())

        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, prepared.status)
        assertEquals(1, connector.resolutionCalls)
        assertEquals(0, connector.calls, "Preparation resolves identity but never mutates the provider")
        service.close()
    }

    @Test
    fun `DM reaction proposal resolves the exact peer and applies the same user allowlist as message send`() = runBlocking {
        val peer = MessagingDestination.User(
            workspace = dmWorkspace(),
            userId = UserId("U123456"),
            username = "buildbot-release",
        )
        val connector = FakeReactionConnector(resolvedDestination = peer)
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/U123456")),
            clock,
        )
        val service = service(connector, policy)
        val command = directMessageCommand()

        val prepared = service.prepare(command)

        assertEquals(EmojiReactionProposalStatus.PENDING_REVIEW, prepared.status)
        assertEquals("slack://T123456/user/D123456", prepared.canonicalDestination)
        assertEquals(1, connector.resolutionCalls)
        assertEquals(0, connector.calls, "Preparation resolves identity but never mutates the provider")
        service.close()
    }

    @Test
    fun `DM reaction proposal denies without verified peer even when conversation id is allowlisted`() = runBlocking {
        val connector = FakeReactionConnector()
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T123456/user/D123456")),
            clock,
        )
        val service = service(connector, policy)

        val prepared = service.prepare(directMessageCommand())

        assertEquals(EmojiReactionProposalStatus.DENIED, prepared.status)
        assertEquals("NO_MATCH", prepared.denialReason)
        assertEquals(1, connector.resolutionCalls)
        assertEquals(0, connector.calls)
        service.close()
    }

    @Test
    fun `cancelled proposal never reaches provider`() = runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()
        service.prepare(command)
        val cancelled = service.cancelFromOperatorUi("T-TEST", command.requestId)
        assertEquals(EmojiReactionProposalStatus.DENIED, cancelled?.status)
        assertEquals(0, connector.calls)
        service.close()
    }

    private fun service(
        connector: FakeReactionConnector,
        policy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T-TEST/channel/C-TEST")),
            clock,
        ),
    ) = EmojiReactionProposalService(
        store = MemoryProposalStore(),
        policy = policy,
        auditRecorder = OutboundAuditRecorder.NoOp,
        denialNotifier = OutboundDenialNotifier.NoOp,
        connector = connector,
        clock = clock,
    )

    private fun workspace() = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T-TEST"),
    )

    private fun dmWorkspace() = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T123456"),
    )

    private fun command(): EmojiReactionCommand {
        val workspace = workspace()
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C-TEST"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        return EmojiReactionCommand(
            message = MessageReference(conversation, MessageId("1794935736.924989")),
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "service-request-id",
        )
    }

    private fun channelCommand(): EmojiReactionCommand {
        val conversation = ScopedConversationReference(
            workspace = dmWorkspace(),
            id = ConversationId("C123456"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        return EmojiReactionCommand(
            message = MessageReference(conversation, MessageId("1794935736.924989")),
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "service-channel-name-request-id",
        )
    }

    private fun directMessageCommand(): EmojiReactionCommand {
        val conversation = ScopedConversationReference(
            workspace = dmWorkspace(),
            id = ConversationId("D123456"),
            kind = ConversationKind.DIRECT_MESSAGE,
        )
        return EmojiReactionCommand(
            message = MessageReference(conversation, MessageId("1794935736.924989")),
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            requestId = "service-dm-request-id",
        )
    }

    private class FakeReactionConnector(
        private val resolvedDestination: MessagingDestination? = null,
    ) : EmojiReactionModifier {
        var calls: Int = 0
            private set
        var resolutionCalls: Int = 0
            private set

        override suspend fun resolveReactionAuthorizationDestination(
            command: EmojiReactionCommand,
        ): MessagingDestination? {
            resolutionCalls++
            return resolvedDestination
        }

        override suspend fun modifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> {
            calls++
            return ConnectorResult.Success(
                EmojiReactionResult(
                    message = command.message,
                    emoji = command.emoji,
                    action = command.action,
                    changed = true,
                    postActionState = "added",
                ),
            )
        }
    }

    private class MemoryProposalStore : EmojiReactionProposalStore {
        private val rows = linkedMapOf<Pair<String, String>, EmojiReactionProposal>()

        override suspend fun find(workspaceId: String, requestId: String): EmojiReactionProposal? =
            rows[workspaceId to requestId]

        override suspend fun prepare(
            command: EmojiReactionCommand,
            canonicalDestination: String,
            expiresAt: Instant,
            denialReason: String?,
        ): EmojiReactionProposal {
            val key = command.message.conversation.workspace.id.value to command.requestId
            val existing = rows[key]
            if (existing != null) {
                check(existing.toCommand() == command) { "Request ID conflict" }
                return existing
            }
            return EmojiReactionProposal(
                requestId = command.requestId,
                status = if (denialReason == null) EmojiReactionProposalStatus.PENDING_REVIEW else EmojiReactionProposalStatus.DENIED,
                message = command.message,
                canonicalDestination = canonicalDestination,
                emoji = command.emoji,
                action = command.action,
                preparedAt = Instant.parse("2026-12-17T10:00:00Z"),
                expiresAt = expiresAt,
                denialReason = denialReason,
                terminalAt = if (denialReason == null) null else Instant.parse("2026-12-17T10:00:00Z"),
            ).also { rows[key] = it }
        }

        override suspend fun claimForConfirmation(
            workspaceId: String,
            requestId: String,
            now: Instant,
        ): EmojiReactionProposalClaim {
            val key = workspaceId to requestId
            val current = rows[key] ?: return EmojiReactionProposalClaim(false, null)
            if (current.status != EmojiReactionProposalStatus.PENDING_REVIEW) {
                return EmojiReactionProposalClaim(false, current)
            }
            if (!now.isBefore(current.expiresAt)) {
                val expired = current.copy(status = EmojiReactionProposalStatus.EXPIRED, terminalAt = now)
                rows[key] = expired
                return EmojiReactionProposalClaim(false, expired)
            }
            val claimed = current.copy(status = EmojiReactionProposalStatus.CONFIRMING)
            rows[key] = claimed
            return EmojiReactionProposalClaim(true, claimed)
        }

        override suspend fun complete(
            workspaceId: String,
            requestId: String,
            outcome: EmojiReactionResult?,
            failureCode: String?,
            now: Instant,
        ): EmojiReactionProposal {
            val key = workspaceId to requestId
            val current = checkNotNull(rows[key])
            check(current.status == EmojiReactionProposalStatus.CONFIRMING)
            return current.copy(
                status = EmojiReactionProposalStatus.CONSUMED,
                outcome = outcome,
                failureCode = failureCode,
                terminalAt = now,
            ).also { rows[key] = it }
        }

        override suspend fun denyClaimed(
            workspaceId: String,
            requestId: String,
            denialReason: String,
            now: Instant,
        ): EmojiReactionProposal {
            val key = workspaceId to requestId
            val current = checkNotNull(rows[key])
            check(current.status == EmojiReactionProposalStatus.CONFIRMING)
            return current.copy(
                status = EmojiReactionProposalStatus.DENIED,
                denialReason = denialReason,
                terminalAt = now,
            ).also { rows[key] = it }
        }

        override suspend fun cancel(
            workspaceId: String,
            requestId: String,
            now: Instant,
        ): EmojiReactionProposal? {
            val key = workspaceId to requestId
            val current = rows[key] ?: return null
            if (current.status != EmojiReactionProposalStatus.PENDING_REVIEW) return current
            return current.copy(
                status = if (!now.isBefore(current.expiresAt)) EmojiReactionProposalStatus.EXPIRED else EmojiReactionProposalStatus.DENIED,
                denialReason = if (!now.isBefore(current.expiresAt)) null else "OPERATOR_CANCELLED",
                terminalAt = now,
            ).also { rows[key] = it }
        }

        override suspend fun proposalsForOperator(now: Instant): List<EmojiReactionProposal> =
            rows.values.filter {
                it.status == EmojiReactionProposalStatus.PENDING_REVIEW ||
                    it.status == EmojiReactionProposalStatus.CONFIRMING
            }
    }
}
