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
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType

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

/**
 * Low-level provider emoji reaction port. Application use cases must enforce shared outbound authorization
 * and manual-confirmation policy immediately before invoking this operation.
 */
fun interface EmojiReactionModifier {
    suspend fun modifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult>

    /**
     * Resolve the exact active provider destination used by the shared outbound policy.
     * The default returns no additional identity evidence. This is safe for destinations
     * whose conversation ID is also their outbound identity (for example channels), but
     * 1:1 Slack DM authorization fails closed until its exact peer USER ID is proven.
     * This is a read-only preflight; it must never navigate or perform a provider mutation.
     */
    suspend fun resolveReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? = null
}

/** Provider-neutral aggregate implemented by each connector adapter. */
interface MessagingConnector :
    RecentMessageReader,
    ConversationHistoryReader,
    DestinationResolver,
    MessageSender,
    EmojiReactionModifier {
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
    // Capability declaration is intentionally independent from runtime infrastructure.
    // Missing audit/denial sinks block mutations at invocation time, but never hide tools
    // or prevent read-only connector construction.

    final override suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        execute(ConnectorCapability.READ_RECENT_MESSAGES) { readRecentMessages(query) }

    final override suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        execute(ConnectorCapability.READ_CONVERSATION_HISTORY) { readConversationHistory(query) }

    final override suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution> =
        execute(
            when (query.kind) {
                DestinationKind.USER -> ConnectorCapability.RESOLVE_USERS
                DestinationKind.CHANNEL -> ConnectorCapability.RESOLVE_CHANNELS
                DestinationKind.GROUP_DIRECT_MESSAGE -> ConnectorCapability.RESOLVE_GROUP_DIRECT_MESSAGES
            },
        ) { resolve(query) }

    final override suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        execute(ConnectorCapability.SEND_MESSAGES) {
            outboundInfrastructureFailure()?.let { return@execute it }
            sendWithOutboundAuthorization(
                command = command,
                policy = outboundPolicy,
                auditRecorder = outboundAuditRecorder,
                denialNotifier = outboundDenialNotifier,
                operationType = operationType,
                // The Slack UI adapter audits and notifies its own final-boundary denial.
                skipAuditForProviderDenial = true,
                providerSend = { send(command) },
            )
        }

    final override suspend fun modifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> =
        execute(ConnectorCapability.MODIFY_EMOJI_REACTIONS) {
            outboundInfrastructureFailure()?.let { return@execute it }
            // A Slack 1:1 DM must resolve its peer USER identity so its canonical
            // allowlist decision matches a normal message send (U… rather than D…).
            // Channel identity is resolved only when a configured name rule may apply;
            // deny-all/invalid policies and canonical channel allows stay UI-free.
            val authorizationDestination =
                if (outboundPolicy.requiresReactionAuthorizationDestinationResolution(command)) {
                    resolveReactionAuthorizationDestination(command)
                } else {
                    null
                }
            modifyReactionWithOutboundAuthorization(
                command = command,
                policy = outboundPolicy,
                auditRecorder = outboundAuditRecorder,
                denialNotifier = outboundDenialNotifier,
                operationType = when (command.action) {
                    EmojiReactionAction.ADD -> OutboundOperationType.EMOJI_REACTION_ADD
                    EmojiReactionAction.REMOVE -> OutboundOperationType.EMOJI_REACTION_REMOVE
                },
                authorizationDestination = authorizationDestination,
                // The Slack UI adapter audits and notifies its own final-boundary denial.
                skipAuditForProviderDenial = true,
                providerModify = { providerModifyReaction(command, authorizationDestination) },
            )
        }

    private fun outboundInfrastructureFailure(): ConnectorResult.Failure? {
        val missing = buildList {
            if (outboundAuditRecorder === OutboundAuditRecorder.NoOp) add("audit recorder")
            if (outboundDenialNotifier === OutboundDenialNotifier.NoOp) add("denial notifier")
        }
        if (missing.isEmpty()) return null
        return ConnectorResult.Failure(
            ConnectorError.Failed(
                code = "OUTBOUND_AUDIT_UNAVAILABLE",
                detail = "Outbound operations require explicit durable audit and denial sinks; missing: ${missing.joinToString()}.",
                retryable = false,
            ),
        )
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
                DestinationKind.GROUP_DIRECT_MESSAGE -> ConnectorCapability.RESOLVE_GROUP_DIRECT_MESSAGES
            },
        )

    protected open suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> =
        unsupported(ConnectorCapability.SEND_MESSAGES)

    /**
     * Provider-resolved authorization metadata for a reaction target. The default returns
     * no destination evidence; in particular, it cannot authorize a Slack 1:1 DM without
     * the exact peer USER identity required by the outbound message policy.
     */
    final override suspend fun resolveReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? {
        if (!descriptor.capabilities.supports(ConnectorCapability.MODIFY_EMOJI_REACTIONS)) return null
        return resolveProviderReactionAuthorizationDestination(command)
    }

    /** Provider-specific, read-only identity lookup used by proposal preparation and final authorization. */
    protected open suspend fun resolveProviderReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? = null

    protected open suspend fun providerModifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> =
        unsupported(ConnectorCapability.MODIFY_EMOJI_REACTIONS)

    protected open suspend fun providerModifyReaction(
        command: EmojiReactionCommand,
        authorizationDestination: MessagingDestination?,
    ): ConnectorResult<EmojiReactionResult> = providerModifyReaction(command)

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
