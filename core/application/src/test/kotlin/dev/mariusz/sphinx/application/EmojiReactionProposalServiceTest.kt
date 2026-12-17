package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorResult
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
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmojiReactionProposalServiceTest {
    private val now = Instant.parse("2026-12-17T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `operator confirmation invokes connector only once`() = kotlinx.coroutines.runBlocking {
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
    fun `concurrent operator confirmations still invoke provider once`() = kotlinx.coroutines.runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()
        service.prepare(command)

        kotlinx.coroutines.coroutineScope {
            val first = kotlinx.coroutines.async { service.confirmFromOperatorUi("T-TEST", command.requestId) }
            val second = kotlinx.coroutines.async { service.confirmFromOperatorUi("T-TEST", command.requestId) }
            assertEquals(EmojiReactionProposalStatus.CONSUMED, first.await()?.status)
            assertEquals(EmojiReactionProposalStatus.CONSUMED, second.await()?.status)
        }
        assertEquals(1, connector.calls)
        service.close()
    }

    @Test
    fun `cancelled proposal never reaches provider`() = kotlinx.coroutines.runBlocking {
        val connector = FakeReactionConnector()
        val service = service(connector)
        val command = command()
        service.prepare(command)
        val cancelled = service.cancelFromOperatorUi("T-TEST", command.requestId)
        assertEquals(EmojiReactionProposalStatus.DENIED, cancelled?.status)
        assertEquals(0, connector.calls)
        service.close()
    }

    private fun service(connector: FakeReactionConnector) = EmojiReactionProposalService(
        store = MemoryProposalStore(),
        policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T-TEST/channel/C-TEST")),
            clock,
        ),
        auditRecorder = OutboundAuditRecorder.NoOp,
        denialNotifier = OutboundDenialNotifier.NoOp,
        connector = connector,
        clock = clock,
    )

    private fun command(): EmojiReactionCommand {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T-TEST"),
        )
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

    private class FakeReactionConnector : EmojiReactionModifier {
        var calls: Int = 0
            private set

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
