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

    suspend fun getInboxItems(): List<InboxItem>

    suspend fun updateStatus(id: InboxItemId, status: InboxStatus)

    suspend fun saveSuggestedReply(id: InboxItemId, reply: String?)
}

/** Executes a prompt in an already-configured reasoning/runtime provider. */
fun interface PromptExecutor {
    suspend fun execute(prompt: String): String
}
