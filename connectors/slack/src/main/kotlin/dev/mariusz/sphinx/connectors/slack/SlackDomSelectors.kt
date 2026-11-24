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
