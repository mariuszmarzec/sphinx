package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * Holds short-lived manual-send proposals in memory.
 *
 * Creating a proposal has no provider side effect. The opaque confirmation ID is only consumed by
 * [confirmFromOperatorUi]; MCP providers must never expose that method as a tool or endpoint.
 * Pending proposals are intentionally lost on process restart.
 */
class ManualSendConfirmationService(
    private val sender: MessageSender,
    private val clock: Clock = Clock.systemUTC(),
    private val idGenerator: () -> String = ::newConfirmationId,
    private val ttl: Duration = DEFAULT_TTL,
    private val operatorApprovedSender: suspend (SendMessageCommand) -> ConnectorResult<SentMessage> = { command ->
        sender.sendMessage(command)
    },
) {
    private val mutex = Mutex()
    private val pending = linkedMapOf<String, PendingSend>()
    private val requestRecords = linkedMapOf<String, RequestRecord>()

    init {
        require(!ttl.isNegative && !ttl.isZero && ttl <= DEFAULT_TTL) {
            "Manual send confirmation TTL must be between 1ns and 5 minutes"
        }
    }

    /** Creates a reviewable proposal. Does not call the provider or consume a request ID. */
    suspend fun prepare(command: SendMessageCommand): ManualSendProposal = mutex.withLock {
        require(command.body.isNotBlank()) { "Message body must not be blank" }
        require(command.requestId.isNotBlank()) { "Request ID must not be blank" }
        purgeExpired(clock.instant())

        val previous = requestRecords[command.requestId]
        if (previous != null) {
            check(previous.command == command) {
                "Request ID is already bound to a different message"
            }
            check(!previous.terminal) {
                "Request ID has already been confirmed or cancelled"
            }
            return@withLock previous.proposal
        }

        val id = idGenerator().also {
            require(it.isNotBlank() && it.length <= MAX_CONFIRMATION_ID_LENGTH) {
                "Confirmation ID generator returned an invalid ID"
            }
        }
        check(id !in pending) { "Confirmation ID collision" }
        val now = clock.instant()
        val item = PendingSend(
            confirmationId = id,
            command = command.copy(body = command.body),
            preparedAt = now,
            expiresAt = now.plus(ttl),
        )
        pending[id] = item
        val proposal = item.toProposal()
        requestRecords[command.requestId] = RequestRecord(
            command = command,
            proposal = proposal,
            expiresAt = item.expiresAt,
        )
        proposal
    }

    /**
     * Confirms and sends one proposal. This API is intended to be called only by the desktop UI
     * action handler. Removal occurs under the mutex before suspension, making concurrent and
     * repeated confirmations single-use.
     */
    suspend fun confirmFromOperatorUi(confirmationId: String): ManualSendConfirmationResult {
        val item = mutex.withLock {
            purgeExpired(clock.instant())
            val pendingItem = pending.remove(confirmationId)
                ?: return ManualSendConfirmationResult.Rejected(ManualSendRejection.NOT_FOUND_OR_EXPIRED)
            requestRecords[pendingItem.command.requestId]?.terminal = true
            pendingItem
        }
        if (!clock.instant().isBefore(item.expiresAt)) {
            return ManualSendConfirmationResult.Rejected(ManualSendRejection.NOT_FOUND_OR_EXPIRED)
        }
        return when (val result = operatorApprovedSender(item.command)) {
            is ConnectorResult.Success -> ManualSendConfirmationResult.Sent(result.value)
            is ConnectorResult.Failure -> ManualSendConfirmationResult.Failed(result.error)
        }
    }

    /** Dismissal is also one-way; the proposal cannot be confirmed afterwards. */
    suspend fun cancelFromOperatorUi(confirmationId: String): Boolean = mutex.withLock {
        purgeExpired(clock.instant())
        val item = pending.remove(confirmationId) ?: return@withLock false
        requestRecords[item.command.requestId]?.terminal = true
        true
    }

    /** Safe UI snapshot. The exact body is intentionally included for explicit operator review. */
    suspend fun pendingProposals(): List<ManualSendProposal> = mutex.withLock {
        purgeExpired(clock.instant())
        pending.values.map(PendingSend::toProposal)
    }

    private fun purgeExpired(now: Instant) {
        pending.entries.removeIf { (_, value) -> !now.isBefore(value.expiresAt) }
        requestRecords.entries.removeIf { (_, value) -> !now.isBefore(value.expiresAt) }
    }

    private data class RequestRecord(
        val command: SendMessageCommand,
        val proposal: ManualSendProposal,
        val expiresAt: Instant,
        var terminal: Boolean = false,
    )

    private data class PendingSend(
        val confirmationId: String,
        val command: SendMessageCommand,
        val preparedAt: Instant,
        val expiresAt: Instant,
    ) {
        fun toProposal() = ManualSendProposal(
            confirmationId = confirmationId,
            destinationLabel = command.destination.toSafeDisplayLabel(),
            destinationAddress = command.destination.toCanonicalAddress(),
            body = command.body,
            preparedAt = preparedAt,
            expiresAt = expiresAt,
            requestId = command.requestId,
            threadRootMessageId = command.thread?.rootMessage?.id?.value,
        )
    }

    private companion object {
        val DEFAULT_TTL: Duration = Duration.ofMinutes(5)
        const val MAX_CONFIRMATION_ID_LENGTH = 128
        private val secureRandom = SecureRandom()

        fun newConfirmationId(): String {
            val bytes = ByteArray(32)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}

data class ManualSendProposal(
    val confirmationId: String,
    val destinationLabel: String,
    val destinationAddress: String,
    val body: String,
    val preparedAt: Instant,
    val expiresAt: Instant,
    val requestId: String,
    /** Explicit root identity shown in Desktop review for thread replies. */
    val threadRootMessageId: String? = null,
)

sealed interface ManualSendConfirmationResult {
    data class Sent(val value: SentMessage) : ManualSendConfirmationResult
    data class Failed(val error: ConnectorError) : ManualSendConfirmationResult
    data class Rejected(val reason: ManualSendRejection) : ManualSendConfirmationResult
}

enum class ManualSendRejection {
    NOT_FOUND_OR_EXPIRED,
}

private fun MessagingDestination.toCanonicalAddress(): String {
    val provider = workspace.provider.id.value
    val workspaceId = workspace.id.value
    return when (this) {
        is MessagingDestination.User -> "$provider://$workspaceId/user/${userId.value}"
        is MessagingDestination.Channel -> "$provider://$workspaceId/channel/${conversationId.value}"
        is MessagingDestination.GroupDirectMessage -> "$provider://$workspaceId/group-dm/${conversationId.value}"
    }
}

private fun MessagingDestination.toSafeDisplayLabel(): String = when (this) {
    is MessagingDestination.User -> displayName?.takeIf(String::isNotBlank) ?: "User ${userId.value}"
    is MessagingDestination.Channel -> displayName?.takeIf(String::isNotBlank) ?: "Channel ${conversationId.value}"
    is MessagingDestination.GroupDirectMessage ->
        displayName?.takeIf(String::isNotBlank) ?: "Group DM ${conversationId.value}"
}
