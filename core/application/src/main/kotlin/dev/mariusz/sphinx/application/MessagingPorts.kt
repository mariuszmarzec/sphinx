package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage

/**
 * Provider-neutral application boundary. Implementations declare capabilities and must never
 * represent an unsupported operation as a successful empty result.
 *
 * The send method is an infrastructure port only. Application send use cases must enforce the
 * shared outbound authorization and approval/automation policy before invoking it.
 */
interface MessagingConnector {
    val descriptor: ConnectorDescriptor

    suspend fun getRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> =
        unsupported(ConnectorCapability.READ_RECENT_MESSAGES)

    suspend fun getConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> =
        unsupported(ConnectorCapability.READ_CONVERSATION_HISTORY)

    suspend fun resolveDestination(query: DestinationQuery): ConnectorResult<DestinationResolution> =
        unsupported(
            when (query.kind) {
                dev.mariusz.sphinx.domain.DestinationKind.USER -> ConnectorCapability.RESOLVE_USERS
                dev.mariusz.sphinx.domain.DestinationKind.CHANNEL -> ConnectorCapability.RESOLVE_CHANNELS
            },
        )

    /**
     * Low-level provider operation. Do not expose this directly to MCP/UI callers: a later
     * application use case must perform authorization immediately before this side effect.
     */
    suspend fun sendMessage(command: SendMessageCommand): ConnectorResult<SentMessage> =
        unsupported(ConnectorCapability.SEND_MESSAGES)
}

private fun <T> unsupported(capability: ConnectorCapability): ConnectorResult<T> =
    ConnectorResult.Failure(ConnectorError.UnsupportedCapability(capability))
