package dev.mariusz.sphinx.automation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** In-memory fake preserving the same all-or-nothing semantics as the SQLite store. */
class FakeGuardrailStore(
    private val config: AutomationConfig = AutomationConfig(),
) : GuardrailStore {
    private data class Window(var start: Long, var count: Int)
    private data class Trigger(
        val eventId: String,
        val messageId: String,
        val authorId: String?,
        val threadRootMessageId: String?,
        val timestamp: Long,
        var outboundMessageId: String? = null,
        var outboundAuthorId: String? = null,
    )

    private val destinationWindows = mutableMapOf<String, Window>()
    private val conversationWindows = mutableMapOf<String, Window>()
    private val idempotency = mutableMapOf<String, Long>()
    private val triggers = mutableMapOf<String, Trigger>()
    private val outboundByMessageId = mutableMapOf<String, Trigger>()
    private val mutex = Mutex()

    override suspend fun reserve(request: GuardrailReservationRequest): GuardrailReservationResult =
        mutex.withLock {
            val now = System.currentTimeMillis()
            cleanup(now)

            if (idempotency.containsKey(request.idempotencyHash)) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.IDEMPOTENCY_VIOLATION)
            }

            val echo = outboundByMessageId[request.triggerMessageId]
                ?: request.threadRootMessageId?.let(outboundByMessageId::get)
            if (echo != null && (echo.outboundAuthorId == null || echo.outboundAuthorId == request.triggerAuthorId)) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
            }
            if (triggers.containsKey(request.triggerEventId)) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.LOOP_DETECTED)
            }

            val destination = destinationWindows[request.destinationKey]
            val destinationStart = now - config.rateLimitPerDestination.windowMillis
            if (destination != null && destination.start >= destinationStart &&
                destination.count >= config.rateLimitPerDestination.maxRequests
            ) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.RATE_LIMIT_EXCEEDED)
            }

            val conversation = conversationWindows[request.conversationId]
            val conversationStart = now - config.rateLimitPerConversation.windowMillis
            if (conversation != null && conversation.start >= conversationStart &&
                conversation.count >= config.rateLimitPerConversation.maxRequests
            ) {
                return@withLock GuardrailReservationResult.Denied(GuardrailDenialReason.RATE_LIMIT_EXCEEDED)
            }

            // Mutate state only after every check passes: fake mirrors SQLite rollback semantics.
            updateWindow(destinationWindows, request.destinationKey, now, destinationStart)
            updateWindow(conversationWindows, request.conversationId, now, conversationStart)
            idempotency[request.idempotencyHash] = now
            val reservationId = UUID.randomUUID().toString()
            triggers[request.triggerEventId] = Trigger(
                eventId = request.triggerEventId,
                messageId = request.triggerMessageId,
                authorId = request.triggerAuthorId,
                threadRootMessageId = request.threadRootMessageId,
                timestamp = now,
            ).also { it.outboundMessageId = "reservation:$reservationId" }
            GuardrailReservationResult.Reserved(reservationId)
        }

    override suspend fun recordOutbound(
        reservationId: String,
        outboundMessageId: String,
        outboundAuthorId: String,
    ) = mutex.withLock {
        val trigger = triggers.values.firstOrNull { it.outboundMessageId == "reservation:$reservationId" }
            ?: throw IllegalStateException("Automation reservation was not found")
        trigger.outboundMessageId = outboundMessageId
        trigger.outboundAuthorId = outboundAuthorId
        outboundByMessageId[outboundMessageId] = trigger
    }

    override suspend fun cleanupExpired() = mutex.withLock { cleanup(System.currentTimeMillis()) }

    private fun cleanup(now: Long) {
        val destinationCutoff = now - config.rateLimitPerDestination.windowMillis
        val conversationCutoff = now - config.rateLimitPerConversation.windowMillis
        val idempotencyCutoff = now - config.idempotencyWindowMillis
        val loopCutoff = now - config.loopDetectionWindowMillis
        destinationWindows.entries.removeIf { it.value.start < destinationCutoff }
        conversationWindows.entries.removeIf { it.value.start < conversationCutoff }
        idempotency.entries.removeIf { it.value < idempotencyCutoff }
        val expired = triggers.filterValues { it.timestamp < loopCutoff }.keys
        expired.forEach { key -> triggers.remove(key)?.outboundMessageId?.let(outboundByMessageId::remove) }
    }

    private fun updateWindow(
        windows: MutableMap<String, Window>,
        key: String,
        now: Long,
        cutoff: Long,
    ) {
        val current = windows[key]
        if (current == null || current.start < cutoff) windows[key] = Window(now, 1)
        else current.count += 1
    }

    override fun close() = Unit
}
