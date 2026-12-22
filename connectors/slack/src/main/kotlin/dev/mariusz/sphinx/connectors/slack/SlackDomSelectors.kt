package dev.mariusz.sphinx.connectors.slack

/** CSS selectors/attributes must be captured from an actual Slack UI session and supplied by config. */
data class SlackDomSelectors(
    val conversationItems: String,
    val conversationIdAttribute: String,
    val conversationKindAttribute: String,
    /** Explicit Slack sidebar flag; strict true/false values only, otherwise UNKNOWN. */
    val conversationStarredAttribute: String? = "data-qa-channel-sidebar-is-starred",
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
    /** Optional captured username node inside each sender message; never infer from display name. */
    val senderUsernameSelector: String? = null,
    /** Optional captured username node inside the exact DM peer link. */
    val directMessagePeerUsernameSelector: String? = null,
    /** Explicit Slack sidebar section identity; null when the row exposes no safe section ID. */
    val conversationSectionIdAttribute: String? = "data-qa-channel-sidebar-channel-section-id",
    /**
     * Group-DM identity and composer selectors. This remains null until the live
     * Slack DOM capture proves a complete member list and G-scoped composer.
     */
    val groupDirectMessages: SlackGroupDirectMessageDomSelectors? = null,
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
        require(senderUsernameSelector == null || senderUsernameSelector.isNotBlank()) {
            "senderUsernameSelector must be null or a non-blank captured selector"
        }
        require(directMessagePeerUsernameSelector == null || directMessagePeerUsernameSelector.isNotBlank()) {
            "directMessagePeerUsernameSelector must be null or a non-blank captured selector"
        }
        require(directMessagePeerUsernameSelector == null || directMessagePeerFields.all { it != null }) {
            "directMessagePeerUsernameSelector requires the complete direct-message peer identity selector set"
        }
        val readStateFields = listOf(conversationReadStateAttribute, conversationReadValue, conversationUnreadValue)
        require(readStateFields.all { it == null } || readStateFields.all { !it.isNullOrBlank() }) {
            "Conversation read-state attribute and both values must be configured together"
        }
        require(conversationReadValue == null || conversationReadValue != conversationUnreadValue) {
            "Conversation read and unread values must be different"
        }
        require(conversationStarredAttribute == null || conversationStarredAttribute.isNotBlank()) {
            "conversationStarredAttribute must be null or a non-blank attribute name"
        }
        require(conversationSectionIdAttribute == null || conversationSectionIdAttribute.isNotBlank()) {
            "conversationSectionIdAttribute must be null or a non-blank attribute name"
        }
        threads?.validate()
        require(!mentionTargetSelector.isNullOrBlank() && !mentionTargetAttribute.isNullOrBlank()) {
            "mentionTargetSelector and mentionTargetAttribute are required to detect configured user mentions"
        }
        require(attachmentIdAttribute.isNullOrBlank() || !attachmentSelector.isNullOrBlank()) {
            "attachmentIdAttribute requires an attachmentSelector"
        }
        reactions?.validate()
        groupDirectMessages?.validate()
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
 * Capture-backed selectors required to send to Slack group DMs.
 *
 * The member-count attribute must be an observed total count for the complete
 * participant list, not a count of only the currently rendered/virtualized rows.
 * The sender compares it with the visible stable U… member IDs on every final
 * pre-click revalidation. No selectors are guessed or enabled by default.
 */
data class SlackGroupDirectMessageDomSelectors(
    val memberListSelector: String? = null,
    val memberCountAttribute: String? = null,
    val memberSelector: String? = null,
    val memberIdAttribute: String? = null,
    /** Optional exact group-heading selector, required only when authorizing by groupName. */
    val conversationTitleSelector: String? = null,
    val composerRootSelector: String? = null,
    val composerSelector: String? = null,
    val composerConversationIdAttribute: String? = null,
    val composerEditorSelector: String? = null,
    val sendButtonSelector: String? = null,
    val sendButtonLabelAttribute: String? = null,
    val sendButtonExactLabels: List<String> = emptyList(),
) {
    fun validate() {
        val required = listOf(
            memberListSelector,
            memberCountAttribute,
            memberSelector,
            memberIdAttribute,
            composerRootSelector,
            composerSelector,
            composerConversationIdAttribute,
            composerEditorSelector,
            sendButtonSelector,
            sendButtonLabelAttribute,
        )
        require(conversationTitleSelector == null || conversationTitleSelector.isNotBlank()) {
            "conversationTitleSelector must be null or a non-blank captured selector"
        }
        val hasAnyConfiguration = required.any { !it.isNullOrBlank() } ||
            sendButtonExactLabels.isNotEmpty() || conversationTitleSelector != null
        if (!hasAnyConfiguration) return

        require(required.all { !it.isNullOrBlank() } && sendButtonExactLabels.isNotEmpty()) {
            "Slack group-DM member and composer selectors must be configured as a complete set"
        }
        val labels = sendButtonExactLabels.map {
            it.trim().lowercase().replace(Regex("\\s+"), " ")
        }
        val observedLabels = setOf("send", "send message", "send now")
        require(labels.all { it in observedLabels } && labels.distinct().size == labels.size) {
            "Group-DM send button labels must be unique observed send actions"
        }
        require((required.filterNotNull() + listOfNotNull(conversationTitleSelector)).none {
            it.contains("__SET_AFTER_INSPECTING_REAL_SLACK_DOM__")
        }) {
            "Group-DM selectors must be captured from the real Slack DOM; placeholders are not valid"
        }
    }

    val isConfigured: Boolean
        get() = runCatching {
            validate()
            memberListSelector != null && memberCountAttribute != null &&
                memberSelector != null && memberIdAttribute != null &&
                composerRootSelector != null && composerSelector != null &&
                composerConversationIdAttribute != null && composerEditorSelector != null &&
                sendButtonSelector != null && sendButtonLabelAttribute != null &&
                sendButtonExactLabels.isNotEmpty()
        }.getOrDefault(false)
}

/** Determines how a Slack emoji picker is bound to the exact message that opened it. */
enum class SlackReactionPickerOwnershipMode {
    /** Require the picker root to expose exact message and conversation ID attributes. */
    EXPLICIT_TARGET_ATTRIBUTES,

    /** Prove a unique picker appeared after clicking the exact message's add-reaction control. */
    CAUSAL_SINGLETON,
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
    /** Attribute identifying the emoji; read from the chip or [reactionEmojiElementSelector]. */
    val reactionEmojiAttribute: String? = null,
    /** Optional child element that carries [reactionEmojiAttribute], e.g. the captured Slack emoji img. */
    val reactionEmojiElementSelector: String? = null,
    /** Attribute on a chip carrying the reaction count. */
    val reactionCountAttribute: String? = null,
    /** Legacy child indicator for the operator-owned state; mutually exclusive with operatorReactedAttribute. */
    val operatorReactedIndicatorSelector: String? = null,
    /** Optional state attribute on the chip itself, e.g. aria-pressed. */
    val operatorReactedAttribute: String? = null,
    /** Exact attribute value meaning the operator owns this reaction, e.g. true. */
    val operatorReactedValue: String? = null,
    /** Exact attribute value meaning the operator does not own this reaction, e.g. false. */
    val operatorNotReactedValue: String? = null,
    /** The add-reaction trigger that opens the emoji picker. */
    val addReactionButtonSelector: String? = null,
    /** Root of the open emoji picker overlay. */
    val pickerRootSelector: String? = null,
    /** Individual emoji entries inside the picker. */
    val pickerEmojiSelector: String? = null,
    /** Attribute on a picker entry identifying the emoji. */
    val pickerEmojiAttribute: String? = null,
    /** Picker ownership proof; defaults to explicit owner attributes. */
    val pickerOwnershipMode: SlackReactionPickerOwnershipMode = SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES,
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
            addReactionButtonSelector,
            pickerRootSelector,
            pickerEmojiSelector,
            pickerEmojiAttribute,
        )
        val hasAnyPickerOwnerAttribute =
            !pickerMessageIdAttribute.isNullOrBlank() || !pickerConversationIdAttribute.isNullOrBlank()
        val hasCompletePickerOwnerAttributes =
            !pickerMessageIdAttribute.isNullOrBlank() && !pickerConversationIdAttribute.isNullOrBlank()
        val hasValidPickerOwnership = when (pickerOwnershipMode) {
            SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES -> hasCompletePickerOwnerAttributes
            SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON -> !hasAnyPickerOwnerAttribute
        }
        val operatorStateFields = listOf(
            operatorReactedAttribute,
            operatorReactedValue,
            operatorNotReactedValue,
        )
        val hasLegacyOperatorIndicator = !operatorReactedIndicatorSelector.isNullOrBlank()
        val hasOperatorStateAttribute = operatorStateFields.all { !it.isNullOrBlank() }
        val hasAnyOperatorStateAttribute = operatorStateFields.any { !it.isNullOrBlank() }
        val optionalFields = listOf(
            reactionEmojiElementSelector,
            operatorReactedIndicatorSelector,
            operatorReactedAttribute,
            operatorReactedValue,
            operatorNotReactedValue,
            pickerMessageIdAttribute,
            pickerConversationIdAttribute,
        )
        require(optionalFields.all { it == null || !it.isNullOrBlank() }) {
            "Optional emoji reaction selectors and attributes must not be blank"
        }
        val isCompletelyUnconfigured =
            requiredFields.all { it == null } &&
                optionalFields.all { it == null } &&
                !hasAnyPickerOwnerAttribute
        require(
            isCompletelyUnconfigured ||
                (requiredFields.all { !it.isNullOrBlank() } &&
                    hasValidPickerOwnership &&
                    (hasLegacyOperatorIndicator xor hasOperatorStateAttribute) &&
                    (!hasAnyOperatorStateAttribute || hasOperatorStateAttribute)),
        ) {
            "Emoji reaction selectors must be absent or configured as a complete set with exactly one operator-state strategy"
        }
        require(operatorReactedValue == null || operatorReactedValue != operatorNotReactedValue) {
            "Operator-reacted and not-reacted values must be different"
        }
        val configuredFields = requiredFields + optionalFields
        require(configuredFields.filterNotNull().none {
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
