package dev.mariusz.sphinx.connectors.slack

/** CSS selectors/attributes must be captured from an actual Slack UI session and supplied by config. */
data class SlackDomSelectors(
    val conversationItems: String,
    val conversationIdAttribute: String,
    val conversationKindAttribute: String,
    val conversationTitle: String,
    val messageContainers: String,
    val messageIdAttribute: String,
    val messageText: String,
    val senderName: String,
    val senderIdSelector: String,
    val senderIdAttribute: String,
    val timestampSelector: String,
    val timestampAttribute: String,
    val permalinkSelector: String? = null,
    val threadRootAttribute: String? = null,
    val threadContextSelector: String? = null,
    val mentionTargetSelector: String? = null,
    val mentionTargetAttribute: String? = null,
    val attachmentSelector: String? = null,
    val attachmentNameSelector: String? = null,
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
        require(!mentionTargetSelector.isNullOrBlank() && !mentionTargetAttribute.isNullOrBlank()) {
            "mentionTargetSelector and mentionTargetAttribute are required to detect configured user mentions"
        }
    }
}
