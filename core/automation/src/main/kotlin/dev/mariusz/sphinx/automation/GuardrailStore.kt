package dev.mariusz.sphinx.automation

/**
 * Atomic request to reserve all durable automation guardrails for one outbound operation.
 * The event/message identifiers are provider-issued opaque IDs; message bodies are never stored.
 */
data class GuardrailReservationRequest(
    val destinationKey: String,
    val conversationId: String,
    val idempotencyHash: String,
    val triggerEventId: String,
    val triggerMessageId: String,
    val triggerAuthorId: String?,
    val threadRootMessageId: String? = null,
) {
    init {
        require(destinationKey.isNotBlank())
        require(conversationId.isNotBlank())
        require(idempotencyHash.isNotBlank())
        require(triggerEventId.isNotBlank())
        require(triggerMessageId.isNotBlank())
        require(threadRootMessageId == null || threadRootMessageId.isNotBlank())
    }
}

enum class GuardrailDenialReason {
    RATE_LIMIT_EXCEEDED,
    IDEMPOTENCY_VIOLATION,
    LOOP_DETECTED,
}

sealed interface GuardrailReservationResult {
    data class Reserved(val reservationId: String) : GuardrailReservationResult
    data class Denied(val reason: GuardrailDenialReason) : GuardrailReservationResult
}

/**
 * Port for durable automation guardrail state.
 *
 * reserve() is one indivisible operation: rate limits, idempotency, duplicate-trigger and
 * outbound-echo checks must either all commit or all roll back.
 */
interface GuardrailStore : AutoCloseable {
    suspend fun reserve(request: GuardrailReservationRequest): GuardrailReservationResult

    /** Associates the successful provider message with the inbound trigger for future echo checks. */
    suspend fun recordOutbound(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    )

    suspend fun cleanupExpired()
}
