package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome

/**
 * Single shared outbound authorization gate that wraps a provider [MessageSender].
 *
 * Authorization is checked before the first audit write and checked again after
 * that suspending write, immediately before invoking the provider sender. A
 * policy reload during audit persistence therefore cannot reuse a stale ALLOW.
 */
class GuardedMessageSender(
    private val delegate: MessageSender,
    private val policy: OutboundAuthorizationPolicy,
    private val auditRecorder: OutboundAuditRecorder,
    private val denialNotifier: OutboundDenialNotifier,
    private val operationType: OutboundOperationType = OutboundOperationType.MANUAL,
) : MessageSender {
    init {
        require(auditRecorder !== OutboundAuditRecorder.NoOp) {
            "GuardedMessageSender requires an explicit outbound audit recorder"
        }
        require(denialNotifier !== OutboundDenialNotifier.NoOp) {
            "GuardedMessageSender requires an explicit outbound denial notifier"
        }
    }

    override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        sendWithOutboundAuthorization(
            command = command,
            policy = policy,
            auditRecorder = auditRecorder,
            denialNotifier = denialNotifier,
            operationType = operationType,
            providerSend = { delegate.sendMessage(command) },
        )
}

/** Raised when an outbound audit record cannot be durably persisted. */
class OutboundAuditUnavailableException(
    val outcome: OutboundOutcome,
    cause: Throwable,
) : IllegalStateException(
    if (outcome == OutboundOutcome.SENT || outcome == OutboundOutcome.FAILURE) {
        "Outbound provider was invoked but its outcome could not be durably audited; do not retry automatically."
    } else {
        "Outbound authorization could not be durably audited; send was blocked."
    },
    cause,
)

/**
 * Persist only a stable error category. Provider detail strings may contain
 * response fragments, tokens, URLs or private diagnostic information.
 */
internal fun ConnectorError.toSafeAuditCode(): String = when (this) {
    is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
    is ConnectorError.ProviderUnavailable -> "PROVIDER_UNAVAILABLE"
    is ConnectorError.Failed -> "PROVIDER_FAILED"
    is ConnectorError.UnsupportedCapability -> "UNSUPPORTED_CAPABILITY"
    is ConnectorError.OutboundDenied -> "OUTBOUND_DENIED"
    is ConnectorError.SlackReactionTargetNotConfirmed -> "SLACK_REACTION_TARGET_NOT_CONFIRMED"
    is ConnectorError.SlackReactionOutcomeUnknown -> "SLACK_REACTION_OUTCOME_UNKNOWN"
}

/** Retryability is safe structured metadata; provider details remain excluded. */
internal fun ConnectorError.toSafeAuditRetryable(): Boolean? = when (this) {
    is ConnectorError.ProviderUnavailable -> retryable
    is ConnectorError.Failed -> retryable
    else -> null
}
