package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import java.time.Instant

/**
 * Source-neutral snapshot of the Slack fields needed by the inbox.
 * API, browser, or imported-history adapters should map into this type.
 */
data class SlackMessageSnapshot(
    val messageTs: String,
    val conversationId: String,
    val conversationName: String?,
    val conversationKind: ConversationKind,
    val senderId: String,
    val senderDisplayName: String,
    val text: String,
    val sentAt: Instant,
    val collectedAt: Instant,
    val permalink: String? = null,
    val threadRootTs: String? = null,
    val mentionedCurrentUser: Boolean = false,
)

class SlackMessageMapper {
    fun map(snapshot: SlackMessageSnapshot): IncomingMessage = IncomingMessage(
        id = MessageId(snapshot.messageTs),
        source = MessageSourceType.SLACK,
        conversation = ConversationReference(
            id = ConversationId(snapshot.conversationId),
            name = snapshot.conversationName,
            kind = snapshot.conversationKind,
        ),
        sender = Person(
            id = PersonId(snapshot.senderId),
            displayName = snapshot.senderDisplayName,
        ),
        text = snapshot.text,
        sentAt = snapshot.sentAt,
        collectedAt = snapshot.collectedAt,
        permalink = snapshot.permalink,
        threadRootMessageId = snapshot.threadRootTs?.let(::MessageId),
        mentionedCurrentUser = snapshot.mentionedCurrentUser,
    )
}
