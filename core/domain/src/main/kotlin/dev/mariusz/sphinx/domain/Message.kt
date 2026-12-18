package dev.mariusz.sphinx.domain

import java.time.Instant

@JvmInline
value class MessageId(val value: String)

@JvmInline
value class ConversationId(val value: String)

@JvmInline
value class PersonId(val value: String)

enum class MessageSourceType {
    SLACK,
}

enum class ConversationKind {
    DIRECT_MESSAGE,
    GROUP_DIRECT_MESSAGE,
    PUBLIC_CHANNEL,
    PRIVATE_CHANNEL,
}

data class Person(
    val id: PersonId,
    val displayName: String,
)

data class ConversationReference(
    val id: ConversationId,
    val name: String?,
    val kind: ConversationKind,
    val permalink: String? = null,
    /** Null when the provider did not expose a trustworthy sidebar star state. */
    val isStarred: Boolean? = null,
    /** Provider-native sidebar section ID; null when not exposed. */
    val sectionId: String? = null,
)

/** A normalized, immutable message received from an external source. */
data class IncomingMessage(
    val id: MessageId,
    val source: MessageSourceType,
    val conversation: ConversationReference,
    val sender: Person,
    val text: String,
    val sentAt: Instant,
    val collectedAt: Instant,
    val permalink: String? = null,
    val threadRootMessageId: MessageId? = null,
    val mentionedCurrentUser: Boolean = false,
)
