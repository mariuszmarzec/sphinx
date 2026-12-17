package dev.mariusz.sphinx.connectors.slack

/** CSS selectors/attributes must be captured from an actual Slack UI session and supplied by config. */
data class SlackDomSelectors(
    val conversationItems: String,
    val conversationIdAttribute: String,
    val conversationKindAttribute: String,
    val conversationTitle: String,
    val messageContainers: String,
    val messageIdAttribute: String,
    val messageConversationIdAttribute: String? = null,
    val messageText: String,
    val senderName: String,
    val senderIdSelector: String,
    val senderIdAttribute: String,
    val timestampSelector: String,
    val timestampAttribute: String,
    val permalinkSelector: String? = null,
    val threadRootAttribute: String? = null,
    val threadContextSelector: String? = null,
    val threadMessageContainers: String? = null,
    val threadMessageIdAttribute: String? = null,
    val threadMessageSenderIdSelector: String? = null,
    val threadMessageSenderIdAttribute: String? = null,
    val threadMessageSenderNameSelector: String? = null,
    val threadMessageTimestampSelector: String? = null,
    val threadMessageTimestampAttribute: String? = null,
    val threadMessageTextSelector: String? = null,
    val threadMessagePermalinkSelector: String? = null,
    val mentionTargetSelector: String? = null,
    val mentionTargetAttribute: String? = null,
    val attachmentSelector: String? = null,
    val attachmentNameSelector: String? = null,
    val attachmentIdAttribute: String? = null,
    /** Explicit DOM attribute whose value positively identifies read/unread state. */
    val conversationReadStateAttribute: String? = null,
    val conversationReadValue: String? = null,
    val conversationUnreadValue: String? = null,
    /** Evidence-backed selectors for the currently open global Threads view. */
    val threads: SlackThreadsDomSelectors? = SlackThreadsDomSelectors(),
    /** Evidence-backed composer/send controls; absent means provider sending stays unavailable. */
    val sendComposerRootSelector: String? = null,
    val sendComposerSelector: String? = null,
    val sendComposerConversationIdAttribute: String? = null,
    val sendComposerEditorSelector: String? = null,
    val sendButtonSelector: String? = null,
    val sendButtonLabelAttribute: String? = null,
    val sendButtonExactLabels: List<String> = emptyList(),
    /** Evidence-backed emoji reaction controls for Slack UI; absent means reactions stay unavailable. */
    val reactions: SlackReactionsDomSelectors? = null,
    /** Evidence-backed DM intro-row peer identity; absent means DM sends fail closed. */
    val directMessagePeerRowSelector: String? = null,
    val directMessagePeerMemberSelector: String? = null,
    val directMessagePeerMemberIdAttribute: String? = null,
) {
    fun validate() {
        val required = listOf(
            conversationItems, conversationIdAttribute, conversationKindAttribute,
            conversationTitle, messageContainers, messageIdAttribute, messageText,
            senderName, senderIdSelector, senderIdAttribute, timestampSelector, timestampAttribute,
        )
        require(required.all(String::isNotBlank)) {
            "Slack DOM selectors are incomplete. Inspect the Slack UI and configure every required selector; defaults are intentionally not guessed."
        }
        require(required.none { it.contains("__SET_AFTER_INSPECTING_REAL_SLACK_DOM__") }) {
            "Slack DOM selector placeholders remain. Inspect a real Slack workspace and replace every placeholder before starting the watcher."
        }
        val sendFields = listOf(
            sendComposerRootSelector,
            sendComposerSelector,
            sendComposerConversationIdAttribute,
            sendComposerEditorSelector,
            sendButtonSelector,
            sendButtonLabelAttribute,
        )
        require(sendFields.all { it == null } || sendFields.all { !it.isNullOrBlank() }) {
            "Send composer selectors must be configured as a complete set"
        }
        val normalizedSendButtonLabels = sendButtonExactLabels.map {
            it.trim().lowercase().replace(Regex("\\s+"), " ")
        }
        val observedSendButtonLabels = setOf("send", "send message", "send now")
        require(
            sendFields.all { it == null } ||
                (normalizedSendButtonLabels.isNotEmpty() &&
                    normalizedSendButtonLabels.all { it in observedSendButtonLabels } &&
                    normalizedSendButtonLabels.distinct().size == normalizedSendButtonLabels.size),
        ) {
            "Send button labels must be unique observed send actions (Send, Send message, Send now)"
        }
        require(sendFields.all { it != null } || sendButtonExactLabels.isEmpty()) {
            "Send button labels require the complete send selector set"
        }
        val directMessagePeerFields = listOf(
            directMessagePeerRowSelector,
            directMessagePeerMemberSelector,
            directMessagePeerMemberIdAttribute,
        )
        require(directMessagePeerFields.all { it == null } || directMessagePeerFields.all { !it.isNullOrBlank() }) {
            "Direct-message peer selectors must be configured as a complete set"
        }
        val readStateFields = listOf(conversationReadStateAttribute, conversationReadValue, conversationUnreadValue)
        require(readStateFields.all { it == null } || readStateFields.all { !it.isNullOrBlank() }) {
            "Conversation read-state attribute and both values must be configured together"
        }
        require(conversationReadValue == null || conversationReadValue != conversationUnreadValue) {
            "Conversation read and unread values must be different"
        }
        threads?.validate()
        require(!mentionTargetSelector.isNullOrBlank() && !mentionTargetAttribute.isNullOrBlank()) {
            "mentionTargetSelector and mentionTargetAttribute are required to detect configured user mentions"
        }
        require(attachmentIdAttribute.isNullOrBlank() || !attachmentSelector.isNullOrBlank()) {
            "attachmentIdAttribute requires an attachmentSelector"
        }
        reactions?.validate()
        val threadFields = listOf(
            threadMessageContainers,
            threadMessageIdAttribute,
            threadMessageSenderIdSelector,
            threadMessageSenderIdAttribute,
            threadMessageSenderNameSelector,
            threadMessageTimestampSelector,
            threadMessageTimestampAttribute,
            threadMessageTextSelector,
        )
        require(threadFields.all { it == null } || threadFields.all { !it.isNullOrBlank() }) {
            "Thread message selectors must be configured as a complete set"
        }
    }
}

/**
 * Evidence-backed emoji reaction selectors for the Slack UI.
 *
 * Every field must be captured from a real Slack session and supplied by config.
 * Absent (null) fields mean the reaction capability stays unavailable; partially
 * configured sets are rejected by [validate].
 */
data class SlackReactionsDomSelectors(
    /** Root reaction row inside a message container; required to enable reactions. */
    val containerSelector: String? = null,
    /** Each existing reaction chip inside the container. */
    val reactionButtonSelector: String? = null,
    /** Attribute on a chip identifying the emoji (for example a data-emoji-name attribute). */
    val reactionEmojiAttribute: String? = null,
    /** Attribute on a chip carrying the reaction count. */
    val reactionCountAttribute: String? = null,
    /** Sub-element of a chip confirming the operator has already reacted with that emoji. */
    val operatorReactedIndicatorSelector: String? = null,
    /** The add-reaction trigger that opens the emoji picker. */
    val addReactionButtonSelector: String? = null,
    /** Root of the open emoji picker overlay. */
    val pickerRootSelector: String? = null,
    /** Individual emoji entries inside the picker. */
    val pickerEmojiSelector: String? = null,
    /** Attribute on a picker entry identifying the emoji. */
    val pickerEmojiAttribute: String? = null,
    /** Attributes on the open picker root that bind it to its owning exact message and conversation. */
    val pickerMessageIdAttribute: String? = null,
    val pickerConversationIdAttribute: String? = null,
    /** Explicit control that closes the picker without selecting an emoji. */
    val pickerCloseSelector: String? = null,
) {
    fun validate() {
        val requiredFields = listOf(
            containerSelector,
            reactionButtonSelector,
            reactionEmojiAttribute,
            operatorReactedIndicatorSelector,
            addReactionButtonSelector,
            pickerRootSelector,
            pickerEmojiSelector,
            pickerEmojiAttribute,
            pickerMessageIdAttribute,
            pickerConversationIdAttribute,
        )
        // Either reactions are completely absent (safe default) or the complete
        // evidence-backed read/add/remove selector profile is supplied. The picker root
        // must also identify the exact message and conversation that opened it.
        require(requiredFields.all { it == null } || requiredFields.all { !it.isNullOrBlank() }) {
            "Emoji reaction selectors must be absent or configured as a complete set"
        }
        require(requiredFields.filterNotNull().none {
            it.contains("__SET_AFTER_INSPECTING_REAL_SLACK_DOM__")
        }) {
            "Emoji reaction selectors must be captured from the real Slack DOM; placeholders are not valid"
        }
        require(reactionCountAttribute.isNullOrBlank() || !containerSelector.isNullOrBlank()) {
            "Reaction count attribute requires the reaction container selector"
        }
        require(pickerCloseSelector.isNullOrBlank() || !pickerRootSelector.isNullOrBlank()) {
            "Reaction picker close selector requires the picker root selector"
        }
    }
}
