package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path

data class LoadedSlackSettings(
    val browser: PlaywrightSlackConfig,
    val intake: SlackIntakeSettings,
)

object SlackBrowserConfigLoader {
    const val DEFAULT_POLL_INTERVAL_MILLIS = 60_000L
    const val MIN_POLL_INTERVAL_MILLIS = 5_000L
    const val MAX_POLL_INTERVAL_MILLIS = 3_600_000L

    fun load(file: Path, defaultProfileDirectory: Path): LoadedSlackSettings {
        val root = Json.parseToJsonElement(file.toFile().readText()).jsonObject
        val slack = root.requiredObject("slack")
        val selectorsJson = slack.requiredObject("selectors")

        fun requiredString(source: JsonObject, key: String): String =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Missing required config value: $key")

        fun optionalString(source: JsonObject, key: String): String? =
            source[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)

        fun optionalBoolean(source: JsonObject, key: String, default: Boolean): Boolean =
            source[key]?.jsonPrimitive?.booleanOrNull ?: default

        fun optionalLong(source: JsonObject, key: String, default: Long): Long =
            source[key]?.jsonPrimitive?.longOrNull ?: default

        val currentUserId = requiredString(slack, "currentUserId")
        val workspaceUrl = requiredString(slack, "workspaceUrl")
        require(!currentUserId.startsWith("YOUR_") && !workspaceUrl.contains("YOUR_")) {
            "Replace Slack workspaceUrl and currentUserId placeholders before starting the watcher."
        }
        val selectors = SlackDomSelectors(
            conversationItems = requiredString(selectorsJson, "conversationItems"),
            conversationIdAttribute = requiredString(selectorsJson, "conversationIdAttribute"),
            conversationKindAttribute = requiredString(selectorsJson, "conversationKindAttribute"),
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
        )

        return LoadedSlackSettings(
            browser = PlaywrightSlackConfig(
                workspaceName = requiredString(slack, "workspaceName"),
                workspaceUrl = workspaceUrl,
                currentUserId = currentUserId,
                profileDirectory = optionalString(slack, "profileDirectory")?.let { Path.of(it) }
                    ?: defaultProfileDirectory,
                selectors = selectors,
                mockFixturePath = optionalString(slack, "mockFixturePath")?.let { Path.of(it) },
                emitExistingMessagesOnFirstScan = optionalBoolean(slack, "emitExistingMessagesOnFirstScan", false),
                pollIntervalMillis = optionalLong(slack, "pollIntervalMillis", DEFAULT_POLL_INTERVAL_MILLIS),
                maxConversationsPerCycle = optionalLong(slack, "maxConversationsPerCycle", 100).toInt(),
                maxMessagesPerConversation = optionalLong(slack, "maxMessagesPerConversation", 40).toInt(),
                navigationTimeoutMillis = optionalLong(slack, "navigationTimeoutMillis", 12_000).toDouble(),
                headless = optionalBoolean(slack, "headless", false),
            ).also { browser ->
                require(browser.pollIntervalMillis in MIN_POLL_INTERVAL_MILLIS..MAX_POLL_INTERVAL_MILLIS) {
                    "slack.pollIntervalMillis must be between $MIN_POLL_INTERVAL_MILLIS and $MAX_POLL_INTERVAL_MILLIS ms, was ${browser.pollIntervalMillis}"
                }
            },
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
