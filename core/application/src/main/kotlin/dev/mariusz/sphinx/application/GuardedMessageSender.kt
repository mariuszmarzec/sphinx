package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlinx.coroutines.CancellationException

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
    private val auditRecorder: OutboundAuditRecorder = OutboundAuditRecorder.NoOp,
    private val denialNotifier: OutboundDenialNotifier = OutboundDenialNotifier.NoOp,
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

    override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> {
        var decision = policy.evaluate(command)
        var record = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = operationType,
        )
        safeRecord(record)

        if (decision is OutboundDecision.Allowed) {
            // safeRecord() is suspending: a configuration reload may have
            // changed the policy while audit persistence was in progress.
            decision = policy.evaluate(command)
            record = OutboundAuditRecord.build(
                command = command,
                decision = decision,
                operationType = operationType,
            )
            if (decision is OutboundDecision.Denied) {
                safeRecord(record)
                safeNotify(record)
                return deniedResult(decision)
            }
        }

        return when (decision) {
            is OutboundDecision.Allowed -> {
                val result = delegate.sendMessage(command)
                val audit = when (result) {
                    is ConnectorResult.Success -> record.copy(
                        outcome = OutboundOutcome.SENT,
                        providerMessageId = result.value.message.reference.id.value,
                        providerPermalink = result.value.message.permalink,
                    )
                    is ConnectorResult.Failure -> record.copy(
                        outcome = OutboundOutcome.FAILURE,
                        error = result.error.toSafeAuditCode(),
                        errorRetryable = result.error.toSafeAuditRetryable(),
                    )
                }
                safeRecord(audit)
                result
            }
            is OutboundDecision.Denied -> {
                safeNotify(record)
                deniedResult(decision)
            }
        }
    }

    private suspend fun safeRecord(record: OutboundAuditRecord) {
        try {
            auditRecorder.record(record)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Recording failure never changes a denial into an allow.
            // Durable success-send audit wiring is tracked separately.
        }
    }

    private suspend fun safeNotify(record: OutboundAuditRecord) {
        try {
            denialNotifier.notify(record)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Notification failure never changes the denial outcome.
        }
    }

    private fun deniedResult(decision: OutboundDecision.Denied): ConnectorResult<SentMessage> =
        ConnectorResult.Failure(
            ConnectorError.OutboundDenied(
                canonicalAddress = decision.canonicalAddress,
                reason = decision.reason.code,
                policyVersion = decision.policyVersion,
            ),
        )
}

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
}

/** Retryability is safe structured metadata; provider details remain excluded. */
internal fun ConnectorError.toSafeAuditRetryable(): Boolean? = when (this) {
    is ConnectorError.ProviderUnavailable -> retryable
    is ConnectorError.Failed -> retryable
    else -> null
}
