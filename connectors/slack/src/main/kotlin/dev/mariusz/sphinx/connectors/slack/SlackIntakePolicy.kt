package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConversationKind

enum class SlackTriggerType {
    DIRECT_MESSAGE,
    USER_MENTION,
    HERE_MENTION,
}

data class SlackIntakeSettings(
    val currentUserId: String,
    val includeDirectMessages: Boolean = true,
    val includeGroupDirectMessages: Boolean = true,
    val includeHereMentions: Boolean = true,
) {
    init {
        require(currentUserId.isNotBlank()) { "currentUserId must be configured" }
    }
}

class SlackIntakePolicy(
    private val settings: SlackIntakeSettings,
) {
    fun classify(message: SlackMessageSnapshot): SlackTriggerType? {
        if (message.senderId == settings.currentUserId) return null

        when (message.conversationKind) {
            ConversationKind.DIRECT_MESSAGE ->
                if (settings.includeDirectMessages) return SlackTriggerType.DIRECT_MESSAGE
            ConversationKind.GROUP_DIRECT_MESSAGE ->
                if (settings.includeGroupDirectMessages) return SlackTriggerType.DIRECT_MESSAGE
            ConversationKind.PUBLIC_CHANNEL,
            ConversationKind.PRIVATE_CHANNEL -> Unit
        }

        if (settings.currentUserId in message.mentionedUserIds) {
            return SlackTriggerType.USER_MENTION
        }

        // @here is only a candidate. Manul decides whether every notified person
        // is expected to contribute after reviewing the message and thread context.
        if (settings.includeHereMentions && message.hasHereMention) {
            return SlackTriggerType.HERE_MENTION
        }
        return null
    }
}
