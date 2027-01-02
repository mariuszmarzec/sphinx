package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path

data class LoadedSlackSettings(
    val browser: PlaywrightSlackConfig,
    val intake: SlackIntakeSettings,
    /** Always-on repository capability; retained as a runtime compatibility signal. */
    val sendMessagesEnabled: Boolean = true,
    /** Always-on repository capability; thread reads are attempted even without captured selectors. */
    val readThreadsEnabled: Boolean = true,
)

object SlackBrowserConfigLoader {
    fun load(file: Path, defaultProfileDirectory: Path): LoadedSlackSettings =
        loadFrom(file, defaultProfileDirectory, null)

    /**
     * Test seam for exercising selector validation without making implementation values
     * user-configurable. Production runtime only calls [load], which reads a classpath resource.
     */
    internal fun loadWithImplementationForTest(
        workspaceFile: Path,
        defaultProfileDirectory: Path,
        implementationFile: Path,
    ): LoadedSlackSettings {
        val override = Json.parseToJsonElement(implementationFile.toFile().readText()).jsonObject
        return loadFrom(workspaceFile, defaultProfileDirectory, override)
    }

    private fun loadFrom(
        file: Path,
        defaultProfileDirectory: Path,
        implementationOverride: JsonObject?,
    ): LoadedSlackSettings {
        val root = Json.parseToJsonElement(file.toFile().readText()).jsonObject
        val schemaVersion = root["schemaVersion"]?.jsonPrimitive?.intOrNull
            ?: throw IllegalArgumentException("Workspace config must declare integer schemaVersion.")
        require(schemaVersion == 1) { "Unsupported workspace config schemaVersion: $schemaVersion" }
        val workspace = root.requiredObject("workspace")
        val provider = workspace.requiredString("provider")
        val implementation = (implementationOverride ?: loadImplementation(provider)).requiredObject("slack")
        val selectorsJson = implementation.requiredObject("selectors")

        fun requiredString(source: JsonObject, key: String): String =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Missing required config value: $key")

        fun optionalString(source: JsonObject, key: String): String? =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

        fun optionalStringList(source: JsonObject, key: String): List<String> =
            source[key]?.jsonArray?.map { element ->
                val primitive = element.jsonPrimitive
                require(primitive.isString) { "Repository Slack implementation '$key' entries must be strings" }
                primitive.content
            }.orEmpty()

        fun optionalBoolean(source: JsonObject, key: String, default: Boolean): Boolean =
            source[key]?.jsonPrimitive?.booleanOrNull ?: default

        fun optionalLong(source: JsonObject, key: String, default: Long): Long {
            val configured = source[key] ?: return default
            return runCatching { configured.jsonPrimitive.longOrNull }.getOrNull()
                ?: throw IllegalArgumentException("Repository Slack implementation '$key' must be an integer; got $configured")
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
                            "Repository Slack implementation 'pickerOwnershipMode' must be one of " +
                                SlackReactionPickerOwnershipMode.values().joinToString { it.name } +
                                "; got '$configured'",
                        )
                } ?: SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES,
                pickerMessageIdAttribute = optionalString(reactionJson, "pickerMessageIdAttribute"),
                pickerConversationIdAttribute = optionalString(reactionJson, "pickerConversationIdAttribute"),
                pickerCloseSelector = optionalString(reactionJson, "pickerCloseSelector"),
            )
        }

        val currentUserId = requiredString(workspace, "currentUserId")
        val workspaceUrl = requiredString(workspace, "url")
        val workspaceName = requiredString(workspace, "name")
        val workspaceId = optionalString(workspace, "id")?.takeUnless { it.startsWith("YOUR_") }
        require(provider == "mock" || workspaceId?.matches(Regex("^T[A-Z0-9]{6,30}$")) == true) {
            "workspace.id must be a Slack workspace/team ID."
        }
        require(!currentUserId.startsWith("YOUR_") && !workspaceUrl.contains("YOUR_") &&
            !workspaceName.startsWith("YOUR_")) {
            "Replace workspace.name, workspace.url and workspace.currentUserId placeholders before starting the watcher."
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
                openDirectMessageSelector = optionalString(searchJson, "openDirectMessageSelector"),
                newMessageButtonSelector = optionalString(searchJson, "newMessageButtonSelector"),
                newMessageRecipientInputSelector = optionalString(searchJson, "newMessageRecipientInputSelector"),
                newMessageRecipientResultItemsSelector = optionalString(searchJson, "newMessageRecipientResultItemsSelector"),
                newMessageRecipientUserIdAttribute = optionalString(searchJson, "newMessageRecipientUserIdAttribute"),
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
            userSearch = userSearchSelectors,
        )

        return LoadedSlackSettings(
            browser = PlaywrightSlackConfig(
                workspaceName = workspaceName,
                workspaceUrl = workspaceUrl,
                currentUserId = currentUserId,
                profileDirectory = optionalString(workspace, "browserProfileDirectory")
                    ?.takeIf(String::isNotBlank)?.let { Path.of(it) } ?: defaultProfileDirectory,
                selectors = selectors,
                leaveUnseenMessagesUnreadPreferenceConfirmed =
                    optionalBoolean(workspace, "leaveUnseenMessagesUnreadPreferenceConfirmed", false),
                mockFixturePath = (optionalString(workspace, "fixturePath")
                    ?: optionalString(implementation, "mockFixturePath"))?.let { Path.of(it) },
                emitExistingMessagesOnFirstScan = optionalBoolean(implementation, "emitExistingMessagesOnFirstScan", false),
                pollIntervalMillis = optionalLong(implementation, "pollIntervalMillis", 60_000),
                maxConversationsPerCycle = optionalLong(implementation, "maxConversationsPerCycle", 100).toInt(),
                maxMessagesPerConversation = optionalLong(implementation, "maxMessagesPerConversation", 40).toInt(),
                navigationTimeoutMillis = optionalLong(implementation, "navigationTimeoutMillis", 12_000).toDouble(),
                headless = optionalBoolean(implementation, "headless", false),
                macOsBackgroundLaunch = optionalBoolean(implementation, "macOsBackgroundLaunch", false),
                workspaceId = workspaceId,
                readOnlyNavigationAttestationWorkspaceId =
                    optionalString(workspace, "readOnlyNavigationAttestationWorkspaceId"),
                initialConversationUrl = optionalString(workspace, "initialConversationUrl"),
                threadRepliesEnabled = true,
            ),
            intake = SlackIntakeSettings(
                currentUserId = currentUserId,
                includeDirectMessages = true,
                includeGroupDirectMessages = true,
                includeHereMentions = true,
            ),
            sendMessagesEnabled = true,
            readThreadsEnabled = true,
        )
    }

    private fun JsonObject.requiredObject(key: String): JsonObject =
        this[key]?.jsonObject ?: throw IllegalArgumentException("Missing JSON object: $key")

    private fun JsonObject.requiredString(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("Missing required workspace value: $key")

    private fun loadImplementation(provider: String): JsonObject {
        val resource = when (provider) {
            "slack" -> "/slack/slack-implementation.json"
            "mock" -> "/slack/mock-implementation.json"
            else -> throw IllegalArgumentException("Unsupported workspace provider: $provider")
        }
        val stream = SlackBrowserConfigLoader::class.java.getResourceAsStream(resource)
            ?: throw IllegalStateException("Repository-owned Slack implementation resource is missing: $resource")
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            Json.parseToJsonElement(reader.readText()).jsonObject
        }
    }
}
