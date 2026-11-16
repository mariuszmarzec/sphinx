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
interface MessageSender {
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
 */
abstract class CapabilityAwareMessagingConnector(
    final override val descriptor: ConnectorDescriptor,
) : MessagingConnector {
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
        execute(ConnectorCapability.SEND_MESSAGES) { send(command) }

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
