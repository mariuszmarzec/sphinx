package dev.mariusz.sphinx.slackapi.mutations

import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackRequestSafety
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Workspace-bound Slack message and reaction mutations.
 *
 * Every operation is explicitly marked MUTATING by the transport, so the HTTP client
 * never retries a request whose side effect may already have reached Slack. Callers
 * must perform application authorization, durable audit and idempotency before using
 * this low-level client.
 */
class SlackApiMutationClient(
    private val workspaceId: String,
    private val api: SlackWebApiClient,
) {
    init {
        require(workspaceId.isNotBlank())
    }

    fun postMessage(
        channelId: String,
        text: String,
        threadRootTimestamp: String? = null,
        clientMessageId: String? = null,
    ): SlackApiPostedMessage {
        require(channelId.matches(CONVERSATION_ID)) { "A Slack conversation ID is required." }
        require(text.isNotBlank() && text.length <= MAX_MESSAGE_LENGTH) {
            "Slack message text must contain 1..40000 characters."
        }
        threadRootTimestamp?.let {
            require(it.matches(SLACK_TIMESTAMP)) { "Slack thread root timestamp is invalid." }
        }
        clientMessageId?.let {
            val parsed = runCatching { UUID.fromString(it) }.getOrNull()
            require(parsed != null && parsed.toString().equals(it, ignoreCase = true)) {
                "Slack client message ID must be a UUID."
            }
        }

        val parameters = linkedMapOf(
            "channel" to channelId,
            "text" to text,
        )
        threadRootTimestamp?.let { parameters["thread_ts"] = it }
        clientMessageId?.let { parameters["client_msg_id"] = it }
        val response = api.call(
            method = "chat.postMessage",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        val message = response.payload.objectValue("message")
            ?: throw IllegalStateException("Slack chat.postMessage response did not contain a message.")
        val returnedChannel = response.payload.string("channel")
            ?: throw IllegalStateException("Slack chat.postMessage response did not contain a channel ID.")
        require(returnedChannel == channelId) {
            "Slack chat.postMessage returned a different conversation than requested."
        }
        val timestamp = message.string("ts")?.takeIf { it.matches(SLACK_TIMESTAMP) }
            ?: throw IllegalStateException("Slack chat.postMessage response did not contain a valid message timestamp.")
        val returnedText = message.string("text").orEmpty()
        val userId = message.string("user") ?: message.string("bot_id")
        val returnedThreadRoot = message.string("thread_ts")
        if (threadRootTimestamp != null && returnedThreadRoot != null) {
            require(returnedThreadRoot == threadRootTimestamp) {
                "Slack chat.postMessage returned a different thread root than requested."
            }
        }
        return SlackApiPostedMessage(
            workspaceId = workspaceId,
            conversationId = returnedChannel,
            messageTimestamp = timestamp,
            threadRootTimestamp = returnedThreadRoot,
            userId = userId,
            text = returnedText,
            requestId = response.requestId,
        )
    }

    /**
     * Advances the current user's read marker to an explicit message timestamp.
     * This is a mutation and therefore never participates in automatic retry.
     */
    fun markConversationRead(channelId: String, messageTimestamp: String): SlackApiReadMarker {
        require(channelId.matches(CONVERSATION_ID)) { "A Slack conversation ID is required." }
        require(messageTimestamp.matches(SLACK_TIMESTAMP)) { "A Slack message timestamp is required." }
        val response = api.call(
            method = "conversations.mark",
            parameters = mapOf(
                "channel" to channelId,
                "ts" to messageTimestamp,
            ),
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        return SlackApiReadMarker(
            workspaceId = workspaceId,
            conversationId = channelId,
            messageTimestamp = messageTimestamp,
            requestId = response.requestId,
        )
    }

    fun addReaction(channelId: String, messageTimestamp: String, emojiName: String): SlackApiReactionMutation =
        mutateReaction("reactions.add", channelId, messageTimestamp, emojiName)

    fun removeReaction(channelId: String, messageTimestamp: String, emojiName: String): SlackApiReactionMutation =
        mutateReaction("reactions.remove", channelId, messageTimestamp, emojiName)

    private fun mutateReaction(
        method: String,
        channelId: String,
        messageTimestamp: String,
        emojiName: String,
    ): SlackApiReactionMutation {
        require(channelId.matches(CONVERSATION_ID)) { "A Slack conversation ID is required." }
        require(messageTimestamp.matches(SLACK_TIMESTAMP)) { "A Slack message timestamp is required." }
        require(emojiName.matches(EMOJI_NAME)) { "A Slack emoji name is invalid." }
        val response = api.call(
            method = method,
            parameters = mapOf(
                "channel" to channelId,
                "timestamp" to messageTimestamp,
                "name" to emojiName,
            ),
            httpMethod = SlackApiHttpMethod.POST,
            safety = SlackRequestSafety.MUTATING,
        )
        return SlackApiReactionMutation(
            workspaceId = workspaceId,
            conversationId = channelId,
            messageTimestamp = messageTimestamp,
            emojiName = emojiName,
            added = method == "reactions.add",
            requestId = response.requestId,
        )
    }

    private fun kotlinx.serialization.json.JsonObject.objectValue(name: String) =
        this[name]?.let { runCatching { it as? kotlinx.serialization.json.JsonObject }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
        this[name]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    private companion object {
        const val MAX_MESSAGE_LENGTH = 40_000
        val CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{4,30}$")
        val SLACK_TIMESTAMP = Regex("^\\d{10}\\.\\d{6}$")
        val EMOJI_NAME = Regex("^[a-z0-9_+-]{1,64}$")
    }
}

data class SlackApiPostedMessage(
    val workspaceId: String,
    val conversationId: String,
    val messageTimestamp: String,
    val threadRootTimestamp: String?,
    val userId: String?,
    val text: String,
    val requestId: String?,
)

data class SlackApiReadMarker(
    val workspaceId: String,
    val conversationId: String,
    val messageTimestamp: String,
    val requestId: String?,
)

data class SlackApiReactionMutation(
    val workspaceId: String,
    val conversationId: String,
    val messageTimestamp: String,
    val emojiName: String,
    val added: Boolean,
    val requestId: String?,
)
