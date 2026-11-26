package dev.mariusz.sphinx.automation

import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.security.OutboundOperationType

/** Stable, content-free context that links an automatic send to the event/rule that caused it. */
data class AutomationTriggerContext(
    val eventId: String,
    val messageId: String,
    val authorId: String?,
    val operatorUserId: String?,
    val conversationId: String,
    val ruleId: String,
    val ruleVersion: String,
    val threadRootMessageId: String? = null,
) {
    init {
        require(eventId.isNotBlank())
        require(messageId.isNotBlank())
        require(conversationId.isNotBlank())
        require(ruleId.isNotBlank())
        require(ruleVersion.isNotBlank())
        require(threadRootMessageId == null || threadRootMessageId.isNotBlank())
    }
}

/** Decision returned by automation guardrail evaluation. */
sealed interface AutomationDecision {
    data class Allowed(
        val operationType: OutboundOperationType,
        val triggerRuleId: String,
        val triggerRuleVersion: String,
        val reservationId: String,
    ) : AutomationDecision

    data class Denied(
        val reason: DenialReason,
        val detail: String? = null,
    ) : AutomationDecision
}

/** Stable, secret-free reason codes for an automatic-send denial. */
enum class DenialReason(val code: String) {
    AUTOMATION_DISABLED("AUTOMATION_DISABLED"),
    RATE_LIMIT_EXCEEDED("RATE_LIMIT_EXCEEDED"),
    IDEMPOTENCY_VIOLATION("IDEMPOTENCY_VIOLATION"),
    LOOP_DETECTED("LOOP_DETECTED"),
    EMERGENCY_DISABLED("EMERGENCY_DISABLED"),
    ALLOWLIST_DENIED("ALLOWLIST_DENIED"),
    GUARDRAIL_STATE_CORRUPT("GUARDRAIL_STATE_CORRUPT"),
}

enum class AutomationType {
    AUTOMATIC_MESSAGE,
    AUTOMATIC_REPLY,
}

/** Port for the provider-neutral automated-send guardrail service. */
interface AutomationService {
    /**
     * Checks the feature switch and shared allowlist, then atomically reserves all durable
     * guardrails. The returned reservation must be associated with the provider message after
     * a successful send.
     */
    suspend fun evaluate(
        type: AutomationType,
        destination: MessagingDestination,
        messageBody: String,
        trigger: AutomationTriggerContext,
    ): AutomationDecision

    suspend fun recordSend(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    )

    fun isEnabled(type: AutomationType): Boolean
}
