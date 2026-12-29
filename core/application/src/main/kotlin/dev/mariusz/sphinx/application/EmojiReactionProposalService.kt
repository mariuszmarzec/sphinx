package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.toOutboundAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration

/**
 * Durable execution lifecycle for Slack reactions. The MCP path executes exact allowlisted
 * requests directly; Desktop confirmation is not an additional authorization gate. The connector
 * remains the enforcement boundary and rechecks policy, READ state and exact message identity
 * immediately before the single UI action. This service owns durable request identity and the
 * cross-instance single-use claim.
 */
class EmojiReactionProposalService(
    private val store: EmojiReactionProposalStore,
    private val policy: OutboundAuthorizationPolicy,
    private val auditRecorder: OutboundAuditRecorder,
    private val denialNotifier: OutboundDenialNotifier,
    private val connector: EmojiReactionModifier,
    private val clock: Clock,
    private val ttl: Duration = Duration.ofMinutes(5),
) : AutoCloseable {
    private val localConfirmMutex = Mutex()

    init {
        require(!ttl.isNegative && !ttl.isZero && ttl <= Duration.ofMinutes(5)) {
            "Reaction proposal TTL must be between 1ns and 5 minutes"
        }
    }

    /**
     * Evaluates preflight policy and persists the request payload/decision before execution.
     * Allowed MCP requests immediately claim this row through [executeIfAllowlisted]; a
     * PENDING_REVIEW row is retained only for compatibility with older persisted records.
     * Identical request IDs replay their stored state; conflicting payloads are rejected.
     */
    suspend fun prepare(command: EmojiReactionCommand): EmojiReactionProposal {
        require(command.requestId.isNotBlank() && command.requestId.length <= 128) {
            "Request ID must contain 1..128 characters"
        }
        require(command.emoji.isNotBlank() && command.emoji.length <= 128) {
            "Emoji must contain 1..128 characters"
        }
        require(command.threadRootMessageId == null || command.threadRootMessageId.matches(Regex("^\\d{10}\\.\\d{6}$"))) {
            "Thread root message ID must be an exact Slack timestamp"
        }
        require(command.message.conversation.workspace.provider.id.value == "slack") {
            "Emoji reactions are supported only for the Slack provider"
        }

        val workspaceId = command.message.conversation.workspace.id.value
        store.find(workspaceId, command.requestId)?.let { existing ->
            check(existing.toCommand().hasSameReactionPayload(command)) {
                "Request ID is already bound to a different message, emoji or action"
            }
            return existing
        }

        val operationType = command.action.toOperationType()
        // A 1:1 Slack DM is authorized against its exact peer USER ID, not the D… route ID.
        // Resolve that read-only active-page identity before exposing a proposal so prepare
        // and confirm evaluate the same canonical destination. No UI mutation occurs here.
        val authorizationDestination =
            if (policy.requiresReactionAuthorizationDestinationResolution(command)) {
                connector.resolveReactionAuthorizationDestination(command)
            } else {
                null
            }
        val decision = policy.evaluate(command, authorizationDestination)
        val audit = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = operationType,
        )

        // No proposal becomes visible until its policy decision is durably audited.
        try {
            auditRecorder.record(audit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IllegalStateException("OUTBOUND_AUDIT_UNAVAILABLE; reaction proposal was not created", error)
        }

        val denialReason = (decision as? OutboundDecision.Denied)?.reason?.code
        if (decision is OutboundDecision.Denied) {
            try {
                denialNotifier.notify(audit)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // A notification failure cannot change the deny decision.
            }
        }

        return store.prepare(
            command = command,
            canonicalDestination = command.message.conversation.toOutboundAddress().value,
            expiresAt = clock.instant().plus(ttl),
            denialReason = denialReason,
        )
    }

    /**
     * Executes an explicit MCP reaction request immediately when its exact destination is
     * covered by the outbound allowlist. The allowlist is the authorization; Desktop Confirm
     * is not an additional gate. The connector re-evaluates policy and exact target/read-state
     * evidence at the provider boundary. The durable CAS still guarantees at most one click.
     *
     * Non-allowlisted requests are persisted as DENIED by [prepare] and never reach the provider.
     * A pending row from an older app version is executed only after this fresh explicit MCP call,
     * and only if the connector's final authorization still allows it.
     */
    suspend fun executeIfAllowlisted(command: EmojiReactionCommand): EmojiReactionProposal {
        val proposal = prepare(command)
        if (proposal.status != EmojiReactionProposalStatus.PENDING_REVIEW) return proposal
        return executePending(
            workspaceId = command.message.conversation.workspace.id.value,
            requestId = command.requestId,
        ) ?: proposal
    }

    /**
     * Backward-compatible entry point for legacy pending rows. New allowlisted MCP operations
     * use [executeIfAllowlisted] and do not require a separate Desktop confirmation.
     */
    suspend fun confirmFromOperatorUi(workspaceId: String, requestId: String): EmojiReactionProposal? =
        executePending(workspaceId, requestId)

    /**
     * The successful store CAS is the sole authority to call the connector. Concurrent MCP
     * requests, legacy Desktop clicks or duplicate delivery cannot invoke the provider twice.
     */
    private suspend fun executePending(workspaceId: String, requestId: String): EmojiReactionProposal? =
        localConfirmMutex.withLock {
            val claim = store.claimForConfirmation(workspaceId, requestId, clock.instant())
            val proposal = claim.proposal ?: return@withLock null
            if (!claim.acquired) return@withLock proposal

            try {
                when (val result = connector.modifyReaction(proposal.toCommand())) {
                    is ConnectorResult.Success -> store.complete(
                        workspaceId = workspaceId,
                        requestId = requestId,
                        outcome = result.value,
                        failureCode = null,
                        now = clock.instant(),
                    )
                    is ConnectorResult.Failure -> {
                        val denial = result.error as? ConnectorError.OutboundDenied
                        if (denial != null) {
                            store.denyClaimed(workspaceId, requestId, denial.reason, clock.instant())
                        } else {
                            store.complete(
                                workspaceId = workspaceId,
                                requestId = requestId,
                                outcome = null,
                                failureCode = result.error.safeReactionFailureCode(),
                                now = clock.instant(),
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                // Leave CONFIRMING durable. It is intentionally not retryable because the UI click
                // may already have reached Slack before cancellation was observed.
                throw error
            } catch (error: Exception) {
                store.complete(
                    workspaceId = workspaceId,
                    requestId = requestId,
                    outcome = null,
                    failureCode = error::class.simpleName?.take(64) ?: "PROVIDER_EXCEPTION",
                    now = clock.instant(),
                )
            }
        }

    suspend fun cancelFromOperatorUi(workspaceId: String, requestId: String): EmojiReactionProposal? =
        store.cancel(workspaceId, requestId, clock.instant())

    suspend fun getProposal(workspaceId: String, requestId: String): EmojiReactionProposal? =
        store.find(workspaceId, requestId)

    /**
     * Desktop no longer reviews allowlisted reactions. Do not surface legacy PENDING_REVIEW
     * rows created by older versions: they can be executed only by a fresh exact MCP request,
     * which rechecks the current allowlist and provider target before any click. Keep
     * CONFIRMING rows visible as non-retryable in-flight/unknown outcomes.
     */
    suspend fun proposalsForOperator(): List<EmojiReactionProposal> =
        store.proposalsForOperator(clock.instant())
            .filter { it.status == EmojiReactionProposalStatus.CONFIRMING }

    override fun close() {
        (store as? AutoCloseable)?.close()
    }

    private fun EmojiReactionAction.toOperationType(): OutboundOperationType = when (this) {
        EmojiReactionAction.ADD -> OutboundOperationType.EMOJI_REACTION_ADD
        EmojiReactionAction.REMOVE -> OutboundOperationType.EMOJI_REACTION_REMOVE
    }

    private fun ConnectorError.safeReactionFailureCode(): String = when (this) {
        is ConnectorError.OutboundDenied -> "OUTBOUND_DENIED"
        is ConnectorError.UnsupportedCapability -> "UNSUPPORTED_CAPABILITY"
        is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
        is ConnectorError.ProviderUnavailable -> "PROVIDER_UNAVAILABLE"
        is ConnectorError.Failed -> code.take(128)
        is ConnectorError.SlackReactionTargetNotConfirmed -> reason.take(128)
        is ConnectorError.SlackReactionOutcomeUnknown -> reason.take(128)
    }
}
