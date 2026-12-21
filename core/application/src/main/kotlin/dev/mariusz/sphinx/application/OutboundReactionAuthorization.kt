package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import kotlinx.coroutines.CancellationException

/**
 * Shared fail-closed authorization, audit and provider-invocation sequence for emoji reactions.
 *
 * Both the generic connector base and the optional sender decorator must preserve the same order:
 * persist an initial decision, re-evaluate after the suspending audit write, invoke the provider
 * only when the latest policy still allows the exact command, and persist the final outcome.
 */
internal suspend fun modifyReactionWithOutboundAuthorization(
    command: EmojiReactionCommand,
    policy: OutboundAuthorizationPolicy,
    auditRecorder: OutboundAuditRecorder,
    denialNotifier: OutboundDenialNotifier,
    operationType: OutboundOperationType,
    authorizationDestination: MessagingDestination? = null,
    skipAuditForProviderDenial: Boolean = false,
    providerModify: suspend () -> ConnectorResult<EmojiReactionResult>,
): ConnectorResult<EmojiReactionResult> {
    var decision = policy.evaluate(command, authorizationDestination)
    var record = OutboundAuditRecord.build(
        command = command,
        decision = decision,
        operationType = operationType,
    )
    safeRecord(record, auditRecorder, denialNotifier)

    if (decision is OutboundDecision.Allowed) {
        // The preceding audit call is suspending: a policy reload may have changed
        // authorization while the durable decision was being written.
        decision = policy.evaluate(command, authorizationDestination)
        record = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = operationType,
        )
        if (decision is OutboundDecision.Denied) {
            safeRecord(record, auditRecorder, denialNotifier)
            safeNotify(record, denialNotifier)
            return deniedResult(decision)
        }
    }

    return when (decision) {
        is OutboundDecision.Allowed -> {
            val result = providerModify()
            // Some UI adapters perform a final policy check after preparing the exact
            // draft. That adapter already records and notifies a late denial.
            if (skipAuditForProviderDenial &&
                result is ConnectorResult.Failure &&
                result.error is ConnectorError.OutboundDenied
            ) {
                return result
            }
            val audit = when (result) {
                is ConnectorResult.Success -> record.copy(
                    outcome = OutboundOutcome.ALLOWED,
                    // Unlike a message send, a reaction's providerMessageId is the
                    // target message, not a newly created provider result. Preserve it.
                    providerPermalink = null,
                )
                is ConnectorResult.Failure -> record.copy(
                    outcome = OutboundOutcome.FAILURE,
                    error = result.error.toSafeAuditCode(),
                    errorRetryable = result.error.toSafeAuditRetryable(),
                )
            }
            safeRecord(audit, auditRecorder, denialNotifier)
            result
        }
        is OutboundDecision.Denied -> {
            safeNotify(record, denialNotifier)
            deniedResult(decision)
        }
    }
}

private suspend fun safeRecord(
    record: OutboundAuditRecord,
    auditRecorder: OutboundAuditRecorder,
    denialNotifier: OutboundDenialNotifier,
) {
    try {
        auditRecorder.record(record)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        // A denied destination still needs an operator-visible notification if the audit
        // store is unavailable. Allowed sends remain blocked before provider invocation.
        if (record.outcome == OutboundOutcome.DENIED) safeNotify(record, denialNotifier)
        throw OutboundAuditUnavailableException(record.outcome, error)
    }
}

private suspend fun safeNotify(
    record: OutboundAuditRecord,
    denialNotifier: OutboundDenialNotifier,
) {
    try {
        denialNotifier.notify(record)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // Notification failure never changes the denial outcome.
    }
}

private fun deniedResult(decision: OutboundDecision.Denied): ConnectorResult<EmojiReactionResult> =
    ConnectorResult.Failure(
        ConnectorError.OutboundDenied(
            canonicalAddress = decision.canonicalAddress,
            reason = decision.reason.code,
            policyVersion = decision.policyVersion,
        ),
    )
