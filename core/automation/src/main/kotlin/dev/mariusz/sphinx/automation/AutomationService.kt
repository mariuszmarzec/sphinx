package dev.mariusz.sphinx.automation

import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.security.OutboundOperationType

/**
 * Decision returned by the automation service evaluation.
 */
sealed interface AutomationDecision {
    /**
     * The automated send is allowed to proceed.
     */
    data class Allowed(
        val operationType: OutboundOperationType,
        val triggerRuleId: String,
        val triggerRuleVersion: String,
    ) : AutomationDecision

    /**
     * The automated send is denied.
     */
    data class Denied(
        val reason: DenialReason,
        val detail: String? = null,
    ) : AutomationDecision
}

/**
 * Reason for automation denial. These codes are stable and free of secrets.
 */
enum class DenialReason(val code: String) {
    AUTOMATION_DISABLED("AUTOMATION_DISABLED"),      // global or specific feature disabled
    RATE_LIMIT_EXCEEDED("RATE_LIMIT_EXCEEDED"),      // per-destination or per-conversation
    IDEMPOTENCY_VIOLATION("IDEMPOTENCY_VIOLATION"),  // duplicate detected
    LOOP_DETECTED("LOOP_DETECTED"),                  // echo/self-reply/agent-loop
    EMERGENCY_DISABLED("EMERGENCY_DISABLED"),        // global kill switch
    ALLOWLIST_DENIED("ALLOWLIST_DENIED"),            // shared allowlist check failed
    GUARDRAIL_STATE_CORRUPT("GUARDRAIL_STATE_CORRUPT"), // missing/corrupt state → fail-closed
}

/**
 * Type of automated operation.
 */
enum class AutomationType {
    AUTOMATIC_MESSAGE,
    AUTOMATIC_REPLY,
}

/**
 * Port for the automation guardrail service.
 *
 * Evaluates whether an automated outbound send should proceed based on
 * feature toggles, rate limits, idempotency, loop detection, and allowlist.
 */
interface AutomationService {
    /**
     * Evaluate whether an automated send should be allowed.
     *
     * @param type The type of automation (message or reply).
     * @param destination The target messaging destination.
     * @param conversationId The conversation identifier for rate limiting.
     * @param messageBody The message body (used for idempotency hashing).
     * @param triggerRuleId The ID of the trigger rule that initiated this send.
     * @param triggerRuleVersion The version of the trigger rule.
     * @return Allowed if the send may proceed, Denied with reason otherwise.
     */
    suspend fun evaluate(
        type: AutomationType,
        destination: MessagingDestination,
        conversationId: String,
        messageBody: String,
        triggerRuleId: String,
        triggerRuleVersion: String,
    ): AutomationDecision

    /**
     * Check if a specific automation type is globally enabled.
     */
    fun isEnabled(type: AutomationType): Boolean

    /**
     * Record a successful automated send to update guardrail state.
     *
     * This must be called after the send completes successfully to update
     * rate limit counters, idempotency hashes, and loop detection caches.
     */
    suspend fun recordSend(
        type: AutomationType,
        destination: MessagingDestination,
        conversationId: String,
        messageBody: String,
        triggerRuleId: String,
        triggerRuleVersion: String,
    )
}