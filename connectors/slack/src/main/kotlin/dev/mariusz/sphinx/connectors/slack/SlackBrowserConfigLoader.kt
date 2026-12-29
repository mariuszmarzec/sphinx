package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path

data class LoadedSlackSettings(
    val browser: PlaywrightSlackConfig,
    val intake: SlackIntakeSettings,
)

object SlackBrowserConfigLoader {
    fun load(file: Path, defaultProfileDirectory: Path): LoadedSlackSettings {
        val root = Json.parseToJsonElement(file.toFile().readText()).jsonObject
        val slack = root.requiredObject("slack")
        val selectorsJson = slack.requiredObject("selectors")

        fun requiredString(source: JsonObject, key: String): String =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Missing required config value: $key")

        fun optionalString(source: JsonObject, key: String): String? =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

        fun optionalStringList(source: JsonObject, key: String): List<String> =
            source[key]?.jsonArray?.map { element ->
                val primitive = element.jsonPrimitive
                require(primitive.isString) { "Slack config '$key' entries must be strings" }
                primitive.content
            }.orEmpty()

        fun optionalBoolean(source: JsonObject, key: String, default: Boolean): Boolean =
            source[key]?.jsonPrimitive?.booleanOrNull ?: default

        fun optionalLong(source: JsonObject, key: String, default: Long): Long {
            val configured = source[key] ?: return default
            return runCatching { configured.jsonPrimitive.longOrNull }.getOrNull()
                ?: throw IllegalArgumentException("Slack config '$key' must be an integer; got $configured")
        }

        val reactionSelectors = selectorsJson["reactions"]?.let { value ->
            val reactionJson = value.jsonObject
            SlackReactionsDomSelectors(
                containerSelector = optionalString(reactionJson, "containerSelector"),
                reactionButtonSelector = optionalString(reactionJson, "reactionButtonSelector"),
                reactionEmojiAttribute = optionalString(reactionJson, "reactionEmojiAttribute"),
                reactionEmojiElementSelector = optionalString(reactionJson, "reactionEmojiElementSelector"),
                reactionCountAttribute = optionalString(reactionJson, "reactionCountAttribute"),
                operatorReactedIndicatorSelector = optionalString(reactionJson, "operatorReactedIndicatorSelector"),
                operatorReactedAttribute = optionalString(reactionJson, "operatorReactedAttribute"),
                operatorReactedValue = optionalString(reactionJson, "operatorReactedValue"),
                operatorNotReactedValue = optionalString(reactionJson, "operatorNotReactedValue"),
                addReactionButtonSelector = optionalString(reactionJson, "addReactionButtonSelector"),
                pickerRootSelector = optionalString(reactionJson, "pickerRootSelector"),
                pickerEmojiSelector = optionalString(reactionJson, "pickerEmojiSelector"),
                pickerEmojiAttribute = optionalString(reactionJson, "pickerEmojiAttribute"),
                pickerOwnershipMode = optionalString(reactionJson, "pickerOwnershipMode")?.let { configured ->
                    SlackReactionPickerOwnershipMode.values().firstOrNull { it.name == configured }
                        ?: throw IllegalArgumentException(
                            "Slack config 'pickerOwnershipMode' must be one of " +
                                SlackReactionPickerOwnershipMode.values().joinToString { it.name } +
                                "; got '$configured'",
                        )
                } ?: SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES,
                pickerMessageIdAttribute = optionalString(reactionJson, "pickerMessageIdAttribute"),
                pickerConversationIdAttribute = optionalString(reactionJson, "pickerConversationIdAttribute"),
                pickerCloseSelector = optionalString(reactionJson, "pickerCloseSelector"),
            )
        }

        val currentUserId = requiredString(slack, "currentUserId")
        val workspaceUrl = requiredString(slack, "workspaceUrl")
        require(!currentUserId.startsWith("YOUR_") && !workspaceUrl.contains("YOUR_")) {
            "Replace Slack workspaceUrl and currentUserId placeholders before starting the watcher."
        }
        val mentionSuggestionSelectors = selectorsJson["mentionSuggestions"]?.jsonObject?.let { mentionJson ->
            SlackMentionDomSelectors(
                suggestionItemsSelector = requiredString(mentionJson, "suggestionItemsSelector"),
                suggestionUserIdAttribute = requiredString(mentionJson, "suggestionUserIdAttribute"),
                suggestionDisplayNameSelector = requiredString(mentionJson, "suggestionDisplayNameSelector"),
                selectedMentionSelector = requiredString(mentionJson, "selectedMentionSelector"),
                selectedMentionUserIdAttribute = requiredString(mentionJson, "selectedMentionUserIdAttribute"),
            )
        }

        val userSearchSelectors = selectorsJson["userSearch"]?.jsonObject?.let { searchJson ->
            SlackUserSearchDomSelectors(
                searchTriggerSelector = requiredString(searchJson, "searchTriggerSelector"),
                searchInputSelector = requiredString(searchJson, "searchInputSelector"),
                userResultItemsSelector = requiredString(searchJson, "userResultItemsSelector"),
                userIdAttribute = requiredString(searchJson, "userIdAttribute"),
                displayNameSelector = optionalString(searchJson, "displayNameSelector"),
                realNameSelector = optionalString(searchJson, "realNameSelector"),
                usernameSelector = optionalString(searchJson, "usernameSelector"),
            )
        }

        val selectors = SlackDomSelectors(
            conversationItems = requiredString(selectorsJson, "conversationItems"),
            conversationIdAttribute = requiredString(selectorsJson, "conversationIdAttribute"),
            conversationKindAttribute = requiredString(selectorsJson, "conversationKindAttribute"),
            conversationStarredAttribute = optionalString(selectorsJson, "conversationStarredAttribute")
                ?: "data-qa-channel-sidebar-is-starred",
            conversationSectionIdAttribute = optionalString(selectorsJson, "conversationSectionIdAttribute")
                ?: "data-qa-channel-sidebar-channel-section-id",
            conversationTitle = requiredString(selectorsJson, "conversationTitle"),
            messageContainers = requiredString(selectorsJson, "messageContainers"),
            messageIdAttribute = requiredString(selectorsJson, "messageIdAttribute"),
            messageConversationIdAttribute = optionalString(selectorsJson, "messageConversationIdAttribute"),
            messageText = requiredString(selectorsJson, "messageText"),
            senderName = requiredString(selectorsJson, "senderName"),
            senderIdSelector = requiredString(selectorsJson, "senderIdSelector"),
            senderIdAttribute = requiredString(selectorsJson, "senderIdAttribute"),
            timestampSelector = requiredString(selectorsJson, "timestampSelector"),
            timestampAttribute = requiredString(selectorsJson, "timestampAttribute"),
            permalinkSelector = optionalString(selectorsJson, "permalinkSelector"),
            threadRootAttribute = optionalString(selectorsJson, "threadRootAttribute"),
            threadContextSelector = optionalString(selectorsJson, "threadContextSelector"),
            threadMessageContainers = optionalString(selectorsJson, "threadMessageContainers"),
            threadMessageIdAttribute = optionalString(selectorsJson, "threadMessageIdAttribute"),
            threadMessageSenderIdSelector = optionalString(selectorsJson, "threadMessageSenderIdSelector"),
            threadMessageSenderIdAttribute = optionalString(selectorsJson, "threadMessageSenderIdAttribute"),
            threadMessageSenderNameSelector = optionalString(selectorsJson, "threadMessageSenderNameSelector"),
            threadMessageTimestampSelector = optionalString(selectorsJson, "threadMessageTimestampSelector"),
            threadMessageTimestampAttribute = optionalString(selectorsJson, "threadMessageTimestampAttribute"),
            threadMessageTextSelector = optionalString(selectorsJson, "threadMessageTextSelector"),
            threadMessagePermalinkSelector = optionalString(selectorsJson, "threadMessagePermalinkSelector"),
            mentionTargetSelector = optionalString(selectorsJson, "mentionTargetSelector"),
            mentionTargetAttribute = optionalString(selectorsJson, "mentionTargetAttribute"),
            attachmentSelector = optionalString(selectorsJson, "attachmentSelector"),
            attachmentNameSelector = optionalString(selectorsJson, "attachmentNameSelector"),
            attachmentIdAttribute = optionalString(selectorsJson, "attachmentIdAttribute"),
            conversationReadStateAttribute = optionalString(selectorsJson, "conversationReadStateAttribute"),
            conversationReadValue = optionalString(selectorsJson, "conversationReadValue"),
            conversationUnreadValue = optionalString(selectorsJson, "conversationUnreadValue"),
            sendComposerRootSelector = optionalString(selectorsJson, "sendComposerRootSelector"),
            sendComposerSelector = optionalString(selectorsJson, "sendComposerSelector"),
            sendComposerConversationIdAttribute = optionalString(selectorsJson, "sendComposerConversationIdAttribute"),
            sendComposerEditorSelector = optionalString(selectorsJson, "sendComposerEditorSelector"),
            sendButtonSelector = optionalString(selectorsJson, "sendButtonSelector"),
            sendButtonLabelAttribute = optionalString(selectorsJson, "sendButtonLabelAttribute"),
            sendButtonExactLabels = optionalStringList(selectorsJson, "sendButtonExactLabels"),
            directMessagePeerRowSelector = optionalString(selectorsJson, "directMessagePeerRowSelector"),
            directMessagePeerMemberSelector = optionalString(selectorsJson, "directMessagePeerMemberSelector"),
            directMessagePeerMemberIdAttribute = optionalString(selectorsJson, "directMessagePeerMemberIdAttribute"),
            directMessageSidebarPeerSelector = optionalString(selectorsJson, "directMessageSidebarPeerSelector"),
            directMessageSidebarPeerMemberIdAttribute = optionalString(selectorsJson, "directMessageSidebarPeerMemberIdAttribute"),
            groupDmParticipantsContainerSelector = optionalString(selectorsJson, "groupDmParticipantsContainerSelector"),
            groupDmParticipantsConversationIdAttribute = optionalString(selectorsJson, "groupDmParticipantsConversationIdAttribute"),
            groupDmParticipantsCountAttribute = optionalString(selectorsJson, "groupDmParticipantsCountAttribute"),
            groupDmParticipantMemberSelector = optionalString(selectorsJson, "groupDmParticipantMemberSelector"),
            groupDmParticipantMemberIdAttribute = optionalString(selectorsJson, "groupDmParticipantMemberIdAttribute"),
            senderUsernameSelector = optionalString(selectorsJson, "senderUsernameSelector"),
            directMessagePeerUsernameSelector = optionalString(selectorsJson, "directMessagePeerUsernameSelector"),
            reactions = reactionSelectors,
            mentionSuggestions = mentionSuggestionSelectors,
            userSearch = userSearchSelectors,
        )

        return LoadedSlackSettings(
            browser = PlaywrightSlackConfig(
                workspaceName = requiredString(slack, "workspaceName"),
                workspaceUrl = workspaceUrl,
                currentUserId = currentUserId,
                profileDirectory = optionalString(slack, "profileDirectory")?.let { Path.of(it) }
                    ?: defaultProfileDirectory,
                selectors = selectors,
                leaveUnseenMessagesUnreadPreferenceConfirmed =
                    optionalBoolean(slack, "leaveUnseenMessagesUnreadPreferenceConfirmed", false),
                mockFixturePath = optionalString(slack, "mockFixturePath")?.let { Path.of(it) },
                emitExistingMessagesOnFirstScan = optionalBoolean(slack, "emitExistingMessagesOnFirstScan", false),
                pollIntervalMillis = optionalLong(slack, "pollIntervalMillis", 60_000),
                maxConversationsPerCycle = optionalLong(slack, "maxConversationsPerCycle", 100).toInt(),
                maxMessagesPerConversation = optionalLong(slack, "maxMessagesPerConversation", 40).toInt(),
                navigationTimeoutMillis = optionalLong(slack, "navigationTimeoutMillis", 12_000).toDouble(),
                headless = optionalBoolean(slack, "headless", false),
                macOsBackgroundLaunch = optionalBoolean(slack, "macOsBackgroundLaunch", false),
                workspaceId = optionalString(slack, "workspaceId")
                    ?.takeUnless { it.startsWith("YOUR_") },
                readOnlyNavigationAttestationWorkspaceId =
                    optionalString(slack, "readOnlyNavigationAttestationWorkspaceId"),
                initialConversationUrl = optionalString(slack, "initialConversationUrl"),
                threadRepliesEnabled = optionalBoolean(slack, "threadRepliesEnabled", false),
            ),
            intake = SlackIntakeSettings(
                currentUserId = currentUserId,
                includeDirectMessages = optionalBoolean(slack, "includeDirectMessages", true),
                includeGroupDirectMessages = optionalBoolean(slack, "includeGroupDirectMessages", true),
                includeHereMentions = optionalBoolean(slack, "includeHereMentions", true),
            ),
        )
    }

    private fun JsonObject.requiredObject(key: String): JsonObject =
        this[key]?.jsonObject ?: throw IllegalArgumentException("Missing JSON object: $key")
}
