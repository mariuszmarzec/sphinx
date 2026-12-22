package dev.mariusz.sphinx.automation

import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundOperationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Enforces opt-in automation with restart-safe, atomic durable guardrails. */
class AutomationOrchestrator(
    private val policy: OutboundAuthorizationPolicy,
    private val config: AutomationConfig,
    private val guardrailStore: GuardrailStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AutomationService {

    private val cleanupJob: Job = scope.launch {
        while (true) {
            try {
                delay(60_000)
                guardrailStore.cleanupExpired()
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                // Cleanup is best-effort; every reservation also expires rows transactionally.
            }
        }
    }

    override suspend fun evaluate(
        type: AutomationType,
        destination: MessagingDestination,
        messageBody: String,
        trigger: AutomationTriggerContext,
    ): AutomationDecision {
        if (config.emergencyDisable) {
            return AutomationDecision.Denied(
                DenialReason.EMERGENCY_DISABLED,
                "Global emergency disable is active",
            )
        }

        val featureEnabled = when (type) {
            AutomationType.AUTOMATIC_MESSAGE -> config.automaticMessages.enabled
            AutomationType.AUTOMATIC_REPLY -> config.automaticReplies.enabled
        }
        if (!featureEnabled) {
            return AutomationDecision.Denied(
                DenialReason.AUTOMATION_DISABLED,
                "Automation type ${type.name} is disabled",
            )
        }

        // Never answer a message authored by the configured Sphinx operator.
        if (trigger.operatorUserId != null && trigger.authorId == trigger.operatorUserId) {
            return AutomationDecision.Denied(
                DenialReason.LOOP_DETECTED,
                "The trigger message was authored by the configured operator",
            )
        }

        when (val decision = policy.evaluate(destination)) {
            is OutboundDecision.Denied -> {
                return AutomationDecision.Denied(
                    DenialReason.ALLOWLIST_DENIED,
                    decision.reason.code,
                )
            }
            is OutboundDecision.Allowed -> Unit
        }

        val destinationKey = destination.toRateLimitKey()
        val idempotencyHash = sha256(
            "$destinationKey|${trigger.eventId}|${messageBody}",
        )
        val request = GuardrailReservationRequest(
            destinationKey = destinationKey,
            conversationId = "${destination.workspace.id.value}:${trigger.conversationId}",
            idempotencyHash = idempotencyHash,
            triggerEventId = trigger.eventId,
            triggerMessageId = trigger.messageId,
            triggerAuthorId = trigger.authorId,
            threadRootMessageId = trigger.threadRootMessageId,
        )

        val reservation = try {
            guardrailStore.reserve(request)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return AutomationDecision.Denied(
                DenialReason.GUARDRAIL_STATE_CORRUPT,
                "Durable automation guardrail state is unavailable",
            )
        }

        return when (reservation) {
            is GuardrailReservationResult.Denied -> AutomationDecision.Denied(
                reason = when (reservation.reason) {
                    GuardrailDenialReason.RATE_LIMIT_EXCEEDED -> DenialReason.RATE_LIMIT_EXCEEDED
                    GuardrailDenialReason.IDEMPOTENCY_VIOLATION -> DenialReason.IDEMPOTENCY_VIOLATION
                    GuardrailDenialReason.LOOP_DETECTED -> DenialReason.LOOP_DETECTED
                },
            )
            is GuardrailReservationResult.Reserved -> AutomationDecision.Allowed(
                operationType = when (type) {
                    AutomationType.AUTOMATIC_MESSAGE -> OutboundOperationType.AUTOMATIC_MESSAGE
                    AutomationType.AUTOMATIC_REPLY -> OutboundOperationType.AUTOMATIC_REPLY
                },
                triggerRuleId = trigger.ruleId,
                triggerRuleVersion = trigger.ruleVersion,
                reservationId = reservation.reservationId,
            )
        }
    }

    override suspend fun recordSend(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    ) {
        require(reservationId.isNotBlank())
        require(outboundMessageId.isNotBlank())
        require(outboundAuthorId.isNotBlank())
        guardrailStore.recordOutbound(reservationId, outboundMessageId, outboundAuthorId)
    }

    override fun isEnabled(type: AutomationType): Boolean {
        if (config.emergencyDisable) return false
        return when (type) {
            AutomationType.AUTOMATIC_MESSAGE -> config.automaticMessages.enabled
            AutomationType.AUTOMATIC_REPLY -> config.automaticReplies.enabled
        }
    }

    /** Cancels this service's cleanup job. The runtime owns and closes the store. */
    fun shutdown() {
        cleanupJob.cancel()
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun MessagingDestination.toRateLimitKey(): String = when (this) {
        is MessagingDestination.User -> "user:${workspace.id.value}:${userId.value}"
        is MessagingDestination.Channel -> "channel:${workspace.id.value}:${conversationId.value}"
        is MessagingDestination.GroupDirectMessage -> "group-dm:${workspace.id.value}:${conversationId.value}"
    }
}
