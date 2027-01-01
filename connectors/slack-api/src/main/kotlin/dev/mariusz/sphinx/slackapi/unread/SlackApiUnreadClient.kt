package dev.mariusz.sphinx.slackapi.unread

import dev.mariusz.sphinx.slackapi.directory.SlackApiConversationKind
import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackRequestSafety
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.domain.MessageReadState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant

/**
 * Read-only Slack unread inventory.
 *
 * Slack has no endpoint that returns all unread conversations. This adapter lists
 * conversations visible to the authenticated user, reads their last_read markers, and
 * obtains unread message candidates from bounded conversations.history pages. For DMs,
 * conversations.info may expose Slack's unread_count; that UI count is reported separately
 * and is never substituted for a message list.
 *
 * Results make pagination and inaccessible conversations explicit. One conversation error
 * does not turn the entire inventory into an empty success.
 */
class SlackApiUnreadClient(
    private val workspaceId: String,
    private val api: SlackWebApiClient,
    private val paginator: SlackApiPaginator = SlackApiPaginator(maxPages = 2),
    private val pageSize: Int = 100,
    private val maxConversations: Int = 250,
    private val maxMessagesPerConversation: Int = 100,
) {
    init {
        require(workspaceId.isNotBlank())
        require(pageSize in 1..200)
        require(maxConversations in 1..2_000)
        require(maxMessagesPerConversation in 1..500)
    }

    fun readUnreadInventory(): SlackApiUnreadInventory {
        val listed = paginator.collect(
            request = { params ->
                api.call(
                    "users.conversations",
                    params + mapOf(
                        "types" to "public_channel,private_channel,im,mpim",
                        "exclude_archived" to "true",
                    ),
                    SlackApiHttpMethod.GET,
                    SlackRequestSafety.READ_ONLY,
                )
            },
            decodeItems = { payload -> payload["channels"]?.jsonArray?.map { it.jsonObject }.orEmpty() },
            pageSize = pageSize,
        )
        val candidates = listed.items.take(maxConversations)
        val capApplied = listed.items.size > maxConversations || !listed.isComplete
        val entries = mutableListOf<SlackApiUnreadConversation>()
        val failures = mutableListOf<SlackApiUnreadFailure>()
        candidates.forEach { raw ->
            val id = raw.string("id")
            if (id.isNullOrBlank()) {
                failures += SlackApiUnreadFailure(null, "INVALID_CONVERSATION", null)
                return@forEach
            }
            try {
                val info = api.call(
                    "conversations.info",
                    mapOf("channel" to id),
                    SlackApiHttpMethod.GET,
                    SlackRequestSafety.READ_ONLY,
                )
                val conversation = info.payload["channel"]?.jsonObject
                    ?: throw IllegalStateException("Conversation info response omitted channel.")
                val lastRead = conversation.string("last_read")?.toSlackInstant()
                val uiUnreadCount = conversation["unread_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val latest = conversation["latest"]?.jsonObject?.string("ts")?.toSlackInstant()
                val messages = if (lastRead != null) {
                    readMessagesAfter(id, lastRead)
                } else {
                    failures += SlackApiUnreadFailure(id, "LAST_READ_UNAVAILABLE", info.requestId)
                    SlackApiUnreadMessagePage(emptyList(), false, null)
                }
                val unreadMessages = lastRead?.let { marker ->
                    messages.messages.filter { it.timestamp > marker }
                }.orEmpty()
                entries += SlackApiUnreadConversation(
                    conversationId = id,
                    kind = raw.conversationKind(),
                    name = raw.string("name"),
                    userId = raw.string("user"),
                    lastRead = lastRead,
                    latestMessageAt = latest,
                    dmUnreadCount = uiUnreadCount,
                    unreadMessages = unreadMessages,
                    readState = when {
                        lastRead == null -> dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN
                        (uiUnreadCount ?: 0) > 0 -> dev.mariusz.sphinx.domain.MessageReadState.UNREAD
                        !messages.isComplete -> dev.mariusz.sphinx.domain.MessageReadState.UNKNOWN
                        unreadMessages.isNotEmpty() -> dev.mariusz.sphinx.domain.MessageReadState.UNREAD
                        else -> dev.mariusz.sphinx.domain.MessageReadState.READ
                    },
                    isComplete = messages.isComplete && lastRead != null,
                    nextCursor = messages.nextCursor,
                    slackRequestId = info.requestId,
                )
            } catch (error: Exception) {
                failures += SlackApiUnreadFailure(id, classify(error), (error as? SlackApiException)?.requestId)
                val kind = runCatching { raw.conversationKind() }.getOrNull()
                if (kind != null) {
                    entries += SlackApiUnreadConversation(
                        conversationId = id,
                        kind = kind,
                        name = raw.string("name"),
                        userId = raw.string("user"),
                        lastRead = null,
                        latestMessageAt = null,
                        dmUnreadCount = null,
                        unreadMessages = emptyList(),
                        readState = MessageReadState.UNKNOWN,
                        isComplete = false,
                        nextCursor = null,
                        slackRequestId = (error as? SlackApiException)?.requestId,
                    )
                }
            }
        }
        val complete = listed.isComplete && !capApplied && failures.isEmpty() &&
            entries.all { it.isComplete }
        return SlackApiUnreadInventory(
            workspaceId = workspaceId,
            conversations = entries,
            isComplete = complete,
            nextConversationCursor = listed.nextCursor,
            scannedConversations = candidates.size,
            failedConversations = failures,
            observedAt = Instant.now(),
        )
    }

    private fun readMessagesAfter(channelId: String, lastRead: Instant): SlackApiUnreadMessagePage {
        val collected = paginator.collect(
            request = { params ->
                api.call(
                    "conversations.history",
                    params + mapOf(
                        "channel" to channelId,
                        "oldest" to lastRead.toSlackTimestamp(),
                        "inclusive" to "false",
                    ),
                    SlackApiHttpMethod.GET,
                    SlackRequestSafety.READ_ONLY,
                )
            },
            decodeItems = { payload -> payload["messages"]?.jsonArray?.map { it.jsonObject }.orEmpty() },
            pageSize = maxMessagesPerConversation,
        )
        val messages = collected.items.mapNotNull { item ->
            val ts = item.string("ts")?.toSlackInstant() ?: return@mapNotNull null
            SlackApiUnreadMessage(
                timestamp = ts,
                text = item.string("text").orEmpty(),
                userId = item.string("user"),
                threadRootTimestamp = item.string("thread_ts"),
                replyCount = item["reply_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            )
        }.filter { it.timestamp > lastRead }.sortedBy { it.timestamp }
        return SlackApiUnreadMessagePage(messages, collected.isComplete, collected.nextCursor)
    }

    private fun classify(error: Exception): String =
        (error as? SlackApiException)?.code?.name ?: "READ_FAILED"

    private fun JsonObject.string(key: String): String? =
        this[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    private fun JsonObject.conversationKind(): SlackApiConversationKind = when {
        this["is_im"]?.jsonPrimitive?.contentOrNull == "true" -> SlackApiConversationKind.DIRECT_MESSAGE
        this["is_mpim"]?.jsonPrimitive?.contentOrNull == "true" -> SlackApiConversationKind.GROUP_DIRECT_MESSAGE
        this["is_channel"]?.jsonPrimitive?.contentOrNull == "true" ||
            this["is_group"]?.jsonPrimitive?.contentOrNull == "true" -> SlackApiConversationKind.CHANNEL
        else -> throw IllegalArgumentException("Slack did not provide an explicit conversation kind.")
    }

    private fun String.toSlackInstant(): Instant? = runCatching {
        val decimal = toBigDecimal()
        val seconds = decimal.toLong()
        val nanos = decimal.subtract(java.math.BigDecimal.valueOf(seconds))
            .movePointRight(9).toLong().coerceIn(0L, 999_999_999L)
        Instant.ofEpochSecond(seconds, nanos)
    }.getOrNull()

    private fun Instant.toSlackTimestamp(): String =
        "$epochSecond.${(nano / 1_000).toString().padStart(6, '0')}"
}

data class SlackApiUnreadMessage(
    val timestamp: Instant,
    val text: String,
    val userId: String?,
    val threadRootTimestamp: String?,
    val replyCount: Int,
)

data class SlackApiUnreadMessagePage(
    val messages: List<SlackApiUnreadMessage>,
    val isComplete: Boolean,
    val nextCursor: String?,
)

data class SlackApiUnreadConversation(
    val conversationId: String,
    val kind: SlackApiConversationKind,
    val name: String?,
    val userId: String?,
    val lastRead: Instant?,
    val latestMessageAt: Instant?,
    val dmUnreadCount: Int?,
    val unreadMessages: List<SlackApiUnreadMessage>,
    val readState: MessageReadState,
    val isComplete: Boolean,
    val nextCursor: String?,
    val slackRequestId: String?,
)

data class SlackApiUnreadFailure(
    val conversationId: String?,
    val code: String,
    val slackRequestId: String?,
)

data class SlackApiUnreadInventory(
    val workspaceId: String,
    val conversations: List<SlackApiUnreadConversation>,
    val isComplete: Boolean,
    val nextConversationCursor: String?,
    val scannedConversations: Int,
    val failedConversations: List<SlackApiUnreadFailure>,
    val observedAt: Instant,
)
