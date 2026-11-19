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

        // The intake path preserves @here as a candidate for downstream Manul assessment.
        if (settings.includeHereMentions && message.hasHereMention) {
            return SlackTriggerType.HERE_MENTION
        }
        return null
    }

    /**
     * Conservative read-only qualification. The background intake keeps forwarding @here
     * candidates to Manul; the personal "addressed to me" read omits obvious FYI broadcasts.
     */
    fun classifyForPersonalRead(message: SlackMessageSnapshot): SlackTriggerType? {
        val trigger = classify(message) ?: return null
        if (trigger == SlackTriggerType.HERE_MENTION && !isActionableHereMention(message)) return null
        return trigger
    }

    private fun isActionableHereMention(message: SlackMessageSnapshot): Boolean {
        if (!message.hasHereMention) return false
        val context = sequenceOf(message.text, message.threadContextText.orEmpty())
            .joinToString(" ")
            .lowercase()
        if (NON_ACTIONABLE_BROADCAST.containsMatchIn(context)) return false
        return ACTION_REQUEST.containsMatchIn(context)
    }

    private companion object {
        val NON_ACTIONABLE_BROADCAST = Regex(
            """\b(?:fyi|for your information|for visibility|no action (?:is )?(?:required|needed)|nothing to do|announcement|broadcast|just sharing|informational)\b""",
            RegexOption.IGNORE_CASE,
        )
        val ACTION_REQUEST = Regex(
            """\b(?:please|can you|could you|would you|need(?:s)?|review|check|confirm|test|help|fix|update|share|respond|reply|handle|take(?: ownership)?|look at|investigate|verify|add feedback|follow up)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}
