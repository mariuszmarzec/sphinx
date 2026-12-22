package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConversationReference
import dev.mariusz.sphinx.domain.IncomingMessage
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReadFreshness
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.MessageSourceType
import dev.mariusz.sphinx.domain.Person
import dev.mariusz.sphinx.domain.PersonId
import java.time.Instant

data class SlackAttachmentSnapshot(
    val name: String?,
    val url: String,
    val id: String? = null,
)

data class SlackThreadMessageSnapshot(
    val messageId: String?,
    val senderId: String?,
    val senderName: String?,
    val sentAt: String?,
    val text: String,
    val permalink: String?,
    val mentionedUserIds: Set<String> = emptySet(),
    val hasHereMention: Boolean = false,
    val attachments: List<SlackAttachmentSnapshot> = emptyList(),
)

/**
 * Result of resolving a message permalink to its observed thread root using the existing
 * in-memory snapshot cache only. The requested message may be the root or a captured reply.
 *
 * The root's ThreadContext carries an explicit completeness state; current Slack DOM snapshots
 * remain UNKNOWN unless the provider can prove a terminal thread boundary.
 */
data class SlackThreadByPermalinkReadResult(
    val rootMessage: NormalizedMessage,
    val requestedMessageId: String,
    val requestedMessageIsRoot: Boolean,
    val freshness: MessageReadFreshness,
)

data class SlackMessageSnapshot(
    val workspaceName: String,
    val workspaceUrl: String,
    val conversationId: String,
    val conversationName: String,
    val conversationKind: ConversationKind,
    val messageTs: String,
    val senderId: String,
    val senderDisplayName: String,
    val senderUsername: String?,
    val text: String,
    val sentAt: Instant,
    val collectedAt: Instant,
    val permalink: String?,
    val threadRootTs: String?,
    val threadContextText: String?,
    val threadMessages: List<SlackThreadMessageSnapshot>,
    val mentionedUserIds: Set<String>,
    val hasHereMention: Boolean,
    val attachments: List<SlackAttachmentSnapshot>,
    /** Correlates this snapshot with the Playwright scan and downstream intake diagnostics. */
    val traceId: String? = null,
    val sourceMode: String = "UNKNOWN",
    /** Derived only from the optional configured read-state attribute, never from generic badges or styling. */
    val conversationReadState: SlackConversationReadState = SlackConversationReadState.UNKNOWN,
    /** Explicit Slack sidebar metadata; null means the DOM value was absent or unrecognized. */
    val conversationIsStarred: Boolean? = null,
    /** Bounded explicit Slack sidebar section ID; null when absent or unrecognized. */
    val conversationSectionId: String? = null,
)

class SlackMessageMapper(
    private val currentUserId: String,
) {
    fun map(snapshot: SlackMessageSnapshot): IncomingMessage = IncomingMessage(
        id = MessageId(snapshot.messageTs),
        source = MessageSourceType.SLACK,
        conversation = ConversationReference(
            id = ConversationId(snapshot.conversationId),
            name = snapshot.conversationName,
            kind = snapshot.conversationKind,
            permalink = snapshot.permalink,
            isStarred = snapshot.conversationIsStarred,
            sectionId = snapshot.conversationSectionId,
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
        mentionedCurrentUser = currentUserId in snapshot.mentionedUserIds,
    )
}
