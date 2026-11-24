package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.RecentMessagesQuery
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

interface RecentMessageReader {
    suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage>
}

interface ConversationHistoryReader {
    suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage>
}

interface DestinationResolver {
    suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution>
}

/**
 * Low-level provider send port. Application use cases must enforce shared outbound authorization
 * and manual-confirmation/automation policy immediately before invoking this operation.
 */
fun interface MessageSender {
    suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage>
}

/** Provider-neutral aggregate implemented by each connector adapter. */
interface MessagingConnector :
    RecentMessageReader,
    ConversationHistoryReader,
    DestinationResolver,
    MessageSender {
    val descriptor: ConnectorDescriptor
}

/**
 * Base adapter that makes the declared capability set authoritative. Unsupported operations
 * fail with a typed error before provider code can run; they are never represented as empty data.
 *
 * Every outbound send is additionally gated by a shared [OutboundAuthorizationPolicy], evaluated
 * immediately before any provider side effect. The policy is a required constructor parameter with
 * a fail-closed default (deny-all) so that a connector with SEND_MESSAGES capability cannot
 * bypass authorization by omission.
 */
abstract class CapabilityAwareMessagingConnector(
    final override val descriptor: ConnectorDescriptor,
    private val outboundPolicy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(),
    private val outboundAuditRecorder: OutboundAuditRecorder = OutboundAuditRecorder.NoOp,
    private val outboundDenialNotifier: OutboundDenialNotifier = OutboundDenialNotifier.NoOp,
    private val operationType: OutboundOperationType = OutboundOperationType.MANUAL,
) : MessagingConnector {
    init {
        if (descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES)) {
            require(outboundAuditRecorder !== OutboundAuditRecorder.NoOp) {
                "SEND_MESSAGES connectors must inject an explicit outbound audit recorder"
            }
            require(outboundDenialNotifier !== OutboundDenialNotifier.NoOp) {
                "SEND_MESSAGES connectors must inject an explicit outbound denial notifier"
            }
        }
    }

    final override suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        execute(ConnectorCapability.READ_RECENT_MESSAGES) { readRecentMessages(query) }

    final override suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        execute(ConnectorCapability.READ_CONVERSATION_HISTORY) { readConversationHistory(query) }

    final override suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution> =
        execute(
            when (query.kind) {
                DestinationKind.USER -> ConnectorCapability.RESOLVE_USERS
                DestinationKind.CHANNEL -> ConnectorCapability.RESOLVE_CHANNELS
            },
        ) { resolve(query) }

    final override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        execute(ConnectorCapability.SEND_MESSAGES) {
            var decision = outboundPolicy.evaluate(command)
            var record = OutboundAuditRecord.build(
                command = command,
                decision = decision,
                operationType = operationType,
            )
            safeRecord(record)

            if (decision is OutboundDecision.Allowed) {
                // The preceding audit call is suspending. Re-evaluate after it
                // and immediately before invoking provider code.
                decision = outboundPolicy.evaluate(command)
                record = OutboundAuditRecord.build(
                    command = command,
                    decision = decision,
                    operationType = operationType,
                )
                if (decision is OutboundDecision.Denied) {
                    safeRecord(record)
                    safeNotify(record)
                    return@execute ConnectorResult.Failure(
                        ConnectorError.OutboundDenied(
                            canonicalAddress = decision.canonicalAddress,
                            reason = decision.reason.code,
                            policyVersion = decision.policyVersion,
                        ),
                    )
                }
            }

            return@execute when (decision) {
                is OutboundDecision.Allowed -> {
                    val result = send(command)
                    // A send adapter may re-check policy at the last UI boundary after preparing
                    // a draft. Such a denial is already durably audited/notified by that boundary;
                    // do not turn it into a second, misleading provider FAILURE record.
                    if (result is ConnectorResult.Failure && result.error is ConnectorError.OutboundDenied) {
                        return@execute result
                    }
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
            outboundAuditRecorder.record(record)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (record.outcome == OutboundOutcome.DENIED) safeNotify(record)
            throw OutboundAuditUnavailableException(record.outcome, error)
        }
    }

    private suspend fun safeNotify(record: OutboundAuditRecord) {
        try {
            outboundDenialNotifier.notify(record)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Notification failure never changes the denial outcome.
        }
    }

    protected open suspend fun readRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        unsupported(ConnectorCapability.READ_RECENT_MESSAGES)

    protected open suspend fun readConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        unsupported(ConnectorCapability.READ_CONVERSATION_HISTORY)

    protected open suspend fun resolve(query: DestinationQuery): ConnectorResult<DestinationResolution> =
        unsupported(
            when (query.kind) {
                DestinationKind.USER -> ConnectorCapability.RESOLVE_USERS
                DestinationKind.CHANNEL -> ConnectorCapability.RESOLVE_CHANNELS
            },
        )

    protected open suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> =
        unsupported(ConnectorCapability.SEND_MESSAGES)

    private suspend fun <T> execute(
        capability: ConnectorCapability,
        operation: suspend () -> ConnectorResult<T>,
    ): ConnectorResult<T> {
        if (!descriptor.capabilities.supports(capability)) return unsupported(capability)
        return operation()
    }
}

private fun <T> unsupported(capability: ConnectorCapability): ConnectorResult<T> =
    ConnectorResult.Failure(ConnectorError.UnsupportedCapability(capability))
