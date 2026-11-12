package dev.mariusz.sphinx.application

import dev.mariusz.sphinx.domain.InboxItemId
import dev.mariusz.sphinx.domain.InboxStatus
import dev.mariusz.sphinx.domain.IncomingMessage
import kotlinx.coroutines.flow.collect

class InboxService(
    private val repository: InboxRepository,
) {
    suspend fun collectFrom(source: MessageSource) {
        source.observeMessages().collect { message ->
            repository.addIncomingMessage(message)
        }
    }

    suspend fun accept(message: IncomingMessage): Boolean =
        repository.addIncomingMessage(message)

    suspend fun getInboxItems() = repository.getInboxItems()

    suspend fun updateStatus(id: InboxItemId, status: InboxStatus) =
        repository.updateStatus(id, status)

    suspend fun saveSuggestedReply(id: InboxItemId, reply: String?) =
        repository.saveSuggestedReply(id, reply)
}
