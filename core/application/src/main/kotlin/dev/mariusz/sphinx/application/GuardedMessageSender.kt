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

/**
 * Single shared outbound authorization gate that wraps a provider [MessageSender].
 *
 * This is the only authorized path for any connector send. A connector cannot
 * invoke its provider `send()` without first passing through this guard, which
 * re-evaluates the [OutboundAuthorizationPolicy] immediately before the
 * provider side effect runs.
 *
 * - On denial the delegate is never invoked; zero provider side effects occur.
 * - Every decision (allowed or denied) is recorded by the [OutboundAuditRecorder].
 * - Every denial additionally triggers the [OutboundDenialNotifier].
 * - Audit/notification failure never makes an unauthorized send proceed: the
 *   decision stands regardless of recorder/notifier success.
 */
class GuardedMessageSender(
    private val delegate: MessageSender,
    private val policy: OutboundAuthorizationPolicy,
    private val auditRecorder: OutboundAuditRecorder = OutboundAuditRecorder.NoOp,
    private val denialNotifier: OutboundDenialNotifier = OutboundDenialNotifier.NoOp,
    private val operationType: OutboundOperationType = OutboundOperationType.MANUAL,
) : MessageSender {

    override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> {
        val decision = policy.evaluate(command)
        val record = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = operationType,
        )
        // Audit/notification failure must never change the authorization outcome.
        // The decision stands regardless of recorder/notifier success.
        safeRecord(record)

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
                        error = result.error.toString(),
                    )
                }
                safeRecord(audit)
                result
            }
            is OutboundDecision.Denied -> {
                safeNotify(record)
                ConnectorResult.Failure(
                    ConnectorError.OutboundDenied(
                        canonicalAddress = decision.canonicalAddress,
                        reason = decision.reason.code,
                        policyVersion = decision.policyVersion,
                    ),
                )
            }
        }
    }

    private suspend fun safeRecord(record: OutboundAuditRecord) {
        try {
            auditRecorder.record(record)
        } catch (_: Throwable) {
            // Recording failure must not abort the send decision.
        }
    }

    private suspend fun safeNotify(record: OutboundAuditRecord) {
        try {
            denialNotifier.notify(record)
        } catch (_: Throwable) {
            // Notification failure must not abort the denial.
        }
    }
}