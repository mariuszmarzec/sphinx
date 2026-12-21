package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.InboxItem
import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import kotlinx.coroutines.flow.Flow

interface MessageSource {
    val sourceName: String
    fun observeMessages(): Flow<IncomingMessage>
}

interface InboxRepository {
    /** Returns false when this source message was already collected. */
    suspend fun addIncomingMessage(message: IncomingMessage): Boolean

    /**
     * Resolve the durable Inbox row for an exact provider message. Implementations may
     * override this with an indexed lookup; the default keeps existing adapters compatible.
     */
    suspend fun findInboxItemId(message: IncomingMessage): InboxItemId? =
        getInboxItems().firstOrNull { item ->
            item.message.source == message.source &&
                item.message.conversation.id == message.conversation.id &&
                item.message.id == message.id
        }?.id

    suspend fun getInboxItems(): List<InboxItem>

    suspend fun updateStatus(id: InboxItemId, status: InboxStatus)

    suspend fun saveSuggestedReply(id: InboxItemId, reply: String?)

    /**
     * Save an automatic suggestion only while the Inbox item is still awaiting
     * an operator reply. Implementations with transactional storage should override
     * this method so a concurrent operator status change cannot be overwritten.
     */
    suspend fun saveSuggestedReplyIfUnanswered(id: InboxItemId, reply: String?): Boolean {
        val item = getInboxItems().firstOrNull { it.id == id } ?: return false
        if (item.status !in setOf(InboxStatus.NEW, InboxStatus.NEEDS_REPLY)) return false
        saveSuggestedReply(id, reply)
        return true
    }
}

/** Executes a prompt in an already-configured reasoning/runtime provider. */
fun interface PromptExecutor {
    suspend fun execute(prompt: String): String
}
