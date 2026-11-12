package dev.mariusz.sphinx.domain

import java.time.Instant

@JvmInline
value class InboxItemId(val value: String)

enum class InboxStatus {
    NEW,
    NEEDS_REPLY,
    DRAFTED,
    WAITING_FOR_REPLY,
    FYI,
    IGNORED,
    REPLIED,
}

enum class MessagePriority {
    LOW,
    NORMAL,
    HIGH,
    URGENT,
}

data class InboxItem(
    val id: InboxItemId,
    val message: IncomingMessage,
    val status: InboxStatus,
    val priority: MessagePriority,
    val suggestedReply: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
)
