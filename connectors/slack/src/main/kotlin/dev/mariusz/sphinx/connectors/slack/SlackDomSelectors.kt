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
    /** DOM attribute carrying the explicit conversation read state. */
    val conversationReadStateAttribute: String? = null,
    /** Exact value that positively identifies READ. Required when the attribute is configured. */
    val conversationReadValue: String? = null,
    /** Optional exact value identifying UNREAD. Other values remain UNKNOWN. */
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
    /** Sidebar-row member identity used to locate an exact 1:1 DM by USER ID. */
    val directMessageSidebarPeerSelector: String? = null,
    val directMessageSidebarPeerMemberIdAttribute: String? = null,
    /** Complete group-DM participant evidence, scoped to an exact conversation ID. */
    val groupDmParticipantsContainerSelector: String? = null,
    val groupDmParticipantsConversationIdAttribute: String? = null,
    val groupDmParticipantsCountAttribute: String? = null,
    val groupDmParticipantMemberSelector: String? = null,
    val groupDmParticipantMemberIdAttribute: String? = null,
    /** Optional captured username node inside each sender message; never infer from display name. */
    val senderUsernameSelector: String? = null,
    /** Optional captured username node inside the exact DM peer link. */
    val directMessagePeerUsernameSelector: String? = null,
    /** Explicit Slack sidebar section identity; null when the row exposes no safe section ID. */
    val conversationSectionIdAttribute: String? = "data-qa-channel-sidebar-channel-section-id",
    /** Optional, capture-backed autocomplete and selected-mention selectors for outbound @mentions. */
    val mentionSuggestions: SlackMentionDomSelectors? = null,
    /** Optional, capture-backed global Slack people-search UI selectors. */
    val userSearch: SlackUserSearchDomSelectors? = null,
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
        val directMessageSidebarPeerFields = listOf(
            directMessageSidebarPeerSelector,
            directMessageSidebarPeerMemberIdAttribute,
        )
        require(
            directMessageSidebarPeerFields.all { it == null } ||
                directMessageSidebarPeerFields.all { !it.isNullOrBlank() },
        ) {
            "Direct-message sidebar peer selectors must be configured as a complete set"
        }
        val groupDmParticipantFields = listOf(
            groupDmParticipantsContainerSelector,
            groupDmParticipantsConversationIdAttribute,
            groupDmParticipantsCountAttribute,
            groupDmParticipantMemberSelector,
            groupDmParticipantMemberIdAttribute,
        )
        require(
            groupDmParticipantFields.all { it == null } ||
                groupDmParticipantFields.all { !it.isNullOrBlank() },
        ) {
            "Group-DM participant selectors must be configured as a complete set"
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
        val readStateUnconfigured =
            conversationReadStateAttribute == null &&
                conversationReadValue == null &&
                conversationUnreadValue == null
        val readStatePositiveReadConfigured =
            !conversationReadStateAttribute.isNullOrBlank() &&
                !conversationReadValue.isNullOrBlank() &&
                (conversationUnreadValue == null || conversationUnreadValue.isNotBlank())
        require(readStateUnconfigured || readStatePositiveReadConfigured) {
            "Conversation READ evidence requires an attribute and exact READ value; the UNREAD value is optional"
        }
        require(conversationReadValue == null || conversationReadValue != conversationUnreadValue) {
            "Conversation READ and UNREAD values must be different"
        }
        require(conversationStarredAttribute == null || conversationStarredAttribute.isNotBlank()) {
            "conversationStarredAttribute must be null or a non-blank attribute name"
        }
        require(conversationSectionIdAttribute == null || conversationSectionIdAttribute.isNotBlank()) {
            "conversationSectionIdAttribute must be null or a non-blank attribute name"
        }
        threads?.validate()
        mentionSuggestions?.validate()
        userSearch?.validate()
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

/**
 * DOM selectors for Slack's visible people-search surface. Every selector must be
 * captured from the authenticated workspace; there are intentionally no defaults.
 */
data class SlackUserSearchDomSelectors(
    val searchTriggerSelector: String,
    val searchInputSelector: String,
    /** Must select only people result rows, never channel/message results. */
    val userResultItemsSelector: String,
    val userIdAttribute: String,
    val displayNameSelector: String? = null,
    val realNameSelector: String? = null,
    val usernameSelector: String? = null,
    /** Captured action inside one exact person result that opens its 1:1 DM. */
    val openDirectMessageSelector: String? = null,
) {
    fun validate() {
        val required = listOf(
            searchTriggerSelector,
            searchInputSelector,
            userResultItemsSelector,
            userIdAttribute,
        )
        require(required.all(String::isNotBlank)) {
            "Slack people-search selectors must be captured and configured as a complete set"
        }
        val optional = listOf(displayNameSelector, realNameSelector, usernameSelector)
        require(optional.all { it == null || it.isNotBlank() }) {
            "Optional Slack people-search field selectors must not be blank"
        }
        require(optional.any { it != null }) {
            "At least one captured Slack people-search name field selector is required"
        }
        require(openDirectMessageSelector == null || openDirectMessageSelector.isNotBlank()) {
            "openDirectMessageSelector must be null or a captured non-blank action selector"
        }
    }
}


/**
 * Complete, capture-backed Slack composer autocomplete selectors.
 * A mention is accepted only after selecting the unique suggestion whose opaque
 * member ID matches the request and observing the corresponding selected token.
 */
data class SlackMentionDomSelectors(
    val suggestionItemsSelector: String,
    val suggestionUserIdAttribute: String,
    val suggestionDisplayNameSelector: String,
    val selectedMentionSelector: String,
    val selectedMentionUserIdAttribute: String,
) {
    fun validate() {
        val fields = listOf(
            suggestionItemsSelector,
            suggestionUserIdAttribute,
            suggestionDisplayNameSelector,
            selectedMentionSelector,
            selectedMentionUserIdAttribute,
        )
        require(fields.all(String::isNotBlank)) {
            "Outbound mention selectors must be captured and configured as a complete set"
        }
        require(fields.none { it.contains("__SET_AFTER_INSPECTING_REAL_SLACK_DOM__") }) {
            "Outbound mention selector placeholders remain; capture the actual Slack composer first"
        }
    }
}
