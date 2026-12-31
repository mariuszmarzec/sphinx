package dev.mariusz.sphinx.slackapi.history

import dev.mariusz.sphinx.domain.AttachmentId
import dev.mariusz.sphinx.domain.AttachmentMetadata
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.MentionKind
import dev.mariusz.sphinx.domain.MentionTarget
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageMutationState
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessageReadFreshness
import dev.mariusz.sphinx.domain.MessageReaction
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadContext
import dev.mariusz.sphinx.domain.ThreadContextCompleteness
import dev.mariusz.sphinx.domain.ThreadMessageContext
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.slackapi.http.SlackApiErrorCode
import dev.mariusz.sphinx.slackapi.http.SlackApiException
import dev.mariusz.sphinx.slackapi.http.SlackApiHttpMethod
import dev.mariusz.sphinx.slackapi.http.SlackApiPaginator
import dev.mariusz.sphinx.slackapi.http.SlackRequestSafety
import dev.mariusz.sphinx.slackapi.http.SlackWebApiClient
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant

/**
 * Native Slack conversation history + thread replies adapter.
 *
 * It is deliberately scoped to one workspace and uses only conversations.history and
 * conversations.replies. Slack's opaque cursor is passed through unchanged. A cursor-bounded
 * page is explicitly marked PARTIAL; reaching a terminal cursor proves COMPLETE. Thread
 * inspection failures do not masquerade as an empty thread: they remain UNKNOWN.
 */
class SlackApiHistoryClient(
    private val workspace: WorkspaceReference,
    private val api: SlackWebApiClient,
    private val maxThreadPages: Int = 10,
    private val maxThreadsPerHistoryPage: Int = 20,
    private val maxPermalinkLookupsPerPage: Int = 20,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val threadPaginator = SlackApiPaginator(maxPages = maxThreadPages)

    init {
        require(workspace.provider.id.value == "slack") { "Slack API history requires a Slack workspace." }
        require(maxThreadPages in 1..100) { "Thread page bound must be between 1 and 100." }
        require(maxThreadsPerHistoryPage in 1..100) { "Thread inspection bound must be between 1 and 100." }
        require(maxPermalinkLookupsPerPage in 0..100) { "Permalink lookup bound must be between 0 and 100." }
    }

    fun readConversationHistory(query: ConversationHistoryQuery): MessagePage {
        require(query.conversation.workspace == workspace) {
            "Conversation history cannot cross the configured workspace boundary."
        }
        if (query.direction == PageDirection.NEWER) {
            throw SlackApiException(
                SlackApiErrorCode.SLACK_API_ERROR,
                "Slack Web API cursor pagination only provides an older-history continuation. Use OLDER or provide a bounded oldest/latest time range.",
                slackError = "history_direction_unsupported",
            )
        }

        val parameters = linkedMapOf(
            "channel" to query.conversation.id.value,
            "limit" to query.page.limit.toString(),
        )
        query.page.cursor?.let { parameters["cursor"] = it }
        query.oldest?.let { parameters["oldest"] = it.toSlackTimestamp() }
        query.latest?.let { parameters["latest"] = it.toSlackTimestamp() }
        if (query.oldest != null || query.latest != null) parameters["inclusive"] = "true"

        val response = api.call(
            method = "conversations.history",
            parameters = parameters,
            httpMethod = SlackApiHttpMethod.GET,
            safety = SlackRequestSafety.READ_ONLY,
        )
        val rawMessages = response.payload.array("messages")
        val nextCursor = response.payload.nextCursor()
        val hasMore = response.payload.boolean("has_more") == true

        val threadContexts = if (query.includeThreadContext) {
            inspectThreadContexts(query.conversation, rawMessages)
        } else {
            emptyMap()
        }
        val permalinkMap = resolvePermalinks(query.conversation.id.value, rawMessages)
        val normalized = rawMessages.map { raw ->
            decodeMessage(
                raw = raw,
                conversation = query.conversation,
                threadContext = raw.threadContextKey()?.let { root ->
                    threadContexts[root] ?: ThreadContext(
                        replies = emptyList(),
                        completeness = ThreadContextCompleteness.UNKNOWN,
                    )
                },
                resolvedPermalink = raw.string("permalink") ?: raw.string("permalink_public")
                    ?: raw.string("permalink_url") ?: raw.string("ts")?.let(permalinkMap::get),
            )
        }.sortedByDescending { it.sentAt }

        val completeness = if (nextCursor == null && !hasMore) "COMPLETE" else "PARTIAL"
        return MessagePage(
            messages = normalized,
            nextCursor = nextCursor,
            freshness = MessageReadFreshness(
                sourceState = "LIVE_SLACK_WEB_API",
                refreshedAt = clock.instant(),
                stale = false,
            ),
            metadata = buildMap {
                put("source", "conversations.history")
                put("completeness", completeness)
                put("hasMore", hasMore.toString())
                put("direction", PageDirection.OLDER.name)
                put("pageLimit", query.page.limit.toString())
                put("threadContextsRequested", query.includeThreadContext.toString())
                put("threadContextsInspected", threadContexts.size.toString())
                put("permalinksResolved", (rawMessages.count { raw ->
                    raw.string("permalink") != null || raw.string("permalink_public") != null ||
                        raw.string("permalink_url") != null || raw.string("ts")?.let(permalinkMap::containsKey) == true
                }).toString())
                put("workspaceId", workspace.id.value)
                query.oldest?.let { put("oldest", it.toString()) }
                query.latest?.let { put("latest", it.toString()) }
                response.requestId?.let { put("slackRequestId", it) }
            },
        )
    }

    private fun inspectThreadContexts(
        conversation: ScopedConversationReference,
        messages: List<kotlinx.serialization.json.JsonObject>,
    ): Map<String, ThreadContext> {
        val roots = messages.mapNotNull { raw ->
            val timestamp = raw.string("ts") ?: return@mapNotNull null
            val root = raw.threadRootTimestamp()
                ?: timestamp.takeIf { raw.int("reply_count") == 0 }
                ?: return@mapNotNull null
            val replyCount = raw.int("reply_count")
            if (replyCount == 0 && root == timestamp) {
                root to ThreadContext(
                    replies = emptyList(),
                    completeness = ThreadContextCompleteness.COMPLETE,
                )
            } else {
                root to null
            }
        }
        val result = linkedMapOf<String, ThreadContext>()
        roots.forEach { (root, knownEmpty) ->
            if (knownEmpty != null) {
                result[root] = knownEmpty
            } else if (root !in result && result.size < maxThreadsPerHistoryPage) {
                result[root] = readThreadContext(conversation.id.value, root)
            }
        }
        return result
    }

    /**
     * conversations.replies accepts either the root timestamp or any message timestamp in
     * that thread. Slack returns the root as the first item; discover that canonical root from
     * the first response and exclude only that message from ThreadContext.replies.
     */
    fun readThreadContext(conversationId: String, messageTimestamp: String): ThreadContext {
        require(conversationId.isNotBlank()) { "Conversation ID is required." }
        require(messageTimestamp.isSlackTimestamp()) { "Thread message timestamp must be a canonical Slack timestamp." }

        var lastHasMore = false
        var canonicalRootTimestamp: String? = null
        return try {
            val page = threadPaginator.collect(
                request = { params ->
                    val response = api.call(
                        method = "conversations.replies",
                        parameters = params + mapOf(
                            "channel" to conversationId,
                            "ts" to messageTimestamp,
                        ),
                        httpMethod = SlackApiHttpMethod.GET,
                        safety = SlackRequestSafety.READ_ONLY,
                    )
                    lastHasMore = response.payload.boolean("has_more") == true
                    if (canonicalRootTimestamp == null) {
                        canonicalRootTimestamp = response.payload.array("messages").firstOrNull()?.string("ts")
                            ?: messageTimestamp
                    }
                    response
                },
                decodeItems = { payload -> payload.array("messages") },
                pageSize = 100,
            )
            val replies = page.items
                .filterNot { it.string("ts") == canonicalRootTimestamp }
                .map { it.toThreadMessageContext() }
            val complete = page.isComplete && !lastHasMore
            ThreadContext(
                replies = replies,
                completeness = if (complete) ThreadContextCompleteness.COMPLETE else ThreadContextCompleteness.PARTIAL,
                nextCursor = page.nextCursor,
            )
        } catch (error: SlackApiException) {
            if (error.code == SlackApiErrorCode.AUTHENTICATION_REQUIRED ||
                error.code == SlackApiErrorCode.AUTHENTICATION_FAILED ||
                error.code == SlackApiErrorCode.MISSING_SCOPE
            ) throw error
            ThreadContext(
                replies = emptyList(),
                completeness = ThreadContextCompleteness.UNKNOWN,
            )
        } catch (_: IllegalArgumentException) {
            ThreadContext(
                replies = emptyList(),
                completeness = ThreadContextCompleteness.UNKNOWN,
            )
        }
    }

    /**
     * Slack history responses do not guarantee a permalink. Resolve only the first bounded
     * number of messages that lack one, using the official chat.getPermalink method. A failure
     * to resolve an optional permalink never turns a successful history page into a failure.
     */
    private fun resolvePermalinks(
        conversationId: String,
        messages: List<kotlinx.serialization.json.JsonObject>,
    ): Map<String, String> {
        val missing = messages.asSequence()
            .filter { it.string("permalink") == null && it.string("permalink_public") == null && it.string("permalink_url") == null }
            .mapNotNull { it.string("ts") }
            .distinct()
            .take(maxPermalinkLookupsPerPage)
            .toList()
        return buildMap {
            missing.forEach { timestamp ->
                val permalink = runCatching {
                    api.call(
                        method = "chat.getPermalink",
                        parameters = mapOf("channel" to conversationId, "message_ts" to timestamp),
                        httpMethod = SlackApiHttpMethod.GET,
                        safety = SlackRequestSafety.READ_ONLY,
                    ).payload.string("permalink")
                }.getOrNull()?.takeIf { it.startsWith("https://") }
                if (permalink != null) put(timestamp, permalink)
            }
        }
    }

    private fun decodeMessage(
        raw: kotlinx.serialization.json.JsonObject,
        conversation: ScopedConversationReference,
        threadContext: ThreadContext?,
        resolvedPermalink: String?,
    ): NormalizedMessage {
        val timestamp = raw.string("ts")?.takeIf(String::isNotBlank)
            ?: throw SlackApiException(
                SlackApiErrorCode.INVALID_RESPONSE,
                "Slack history message did not contain a timestamp.",
            )
        val authorId = raw.string("user")?.takeIf(String::isNotBlank)
            ?: raw.string("bot_id")?.takeIf(String::isNotBlank)
            ?: throw SlackApiException(
                SlackApiErrorCode.INVALID_RESPONSE,
                "Slack history message did not contain a user or bot identity.",
            )
        val sentAt = timestamp.toInstant()
            ?: throw SlackApiException(
                SlackApiErrorCode.INVALID_RESPONSE,
                "Slack history message timestamp was invalid.",
            )
        val rootTimestamp = raw.threadRootTimestamp()
        val rootReference = rootTimestamp?.let { root ->
            MessageReference(conversation, MessageId(root))
        }
        val reference = MessageReference(
            conversation = conversation,
            id = MessageId(timestamp),
            threadRootMessageId = rootTimestamp?.takeIf { it != timestamp }?.let(::MessageId),
        )
        val editedAt = raw.objectValue("edited")?.string("ts")?.toInstant()
        val deletedTimestamp = raw.string("deleted_ts")?.toInstant()
            ?: if (raw.string("subtype") == "message_deleted") sentAt else null

        return NormalizedMessage(
            reference = reference,
            author = UserReference(
                workspace = workspace,
                id = UserId(authorId),
                displayName = raw.string("username"),
                username = raw.string("username"),
            ),
            sentAt = sentAt,
            body = raw.string("text").orEmpty(),
            thread = rootReference?.let(::ThreadReference),
            permalink = resolvedPermalink?.takeIf { it.startsWith("https://") },
            mentions = raw.string("text").orEmpty().toMentions(),
            attachments = raw.attachments(),
            mutation = MessageMutationState(
                editedAt = editedAt,
                deletedAt = deletedTimestamp,
            ),
            collectedAt = clock.instant(),
            threadContext = threadContext,
            mutationStateAvailable = raw.containsKey("edited") ||
                raw.containsKey("deleted_ts") ||
                raw.string("subtype") == "message_deleted",
            reactions = raw.reactions(),
        )
    }

    private fun kotlinx.serialization.json.JsonObject.toThreadMessageContext(): ThreadMessageContext {
        val timestamp = string("ts")
        val authorId = string("user") ?: string("bot_id")
        return ThreadMessageContext(
            messageId = timestamp?.let(::MessageId),
            author = authorId?.let { UserReference(workspace, UserId(it), displayName = string("username")) },
            sentAt = timestamp?.toInstant(),
            body = string("text").orEmpty(),
            permalink = (string("permalink") ?: string("permalink_public") ?: string("permalink_url"))
                ?.takeIf { it.startsWith("https://") },
            mentions = string("text").orEmpty().toMentions(),
            attachments = attachments(),
            mutation = MessageMutationState(
                editedAt = objectValue("edited")?.string("ts")?.toInstant(),
                deletedAt = string("deleted_ts")?.toInstant()
                    ?: if (string("subtype") == "message_deleted") timestamp?.toInstant() else null,
            ),
            mutationStateAvailable = containsKey("edited") || containsKey("deleted_ts") ||
                string("subtype") == "message_deleted",
            reactions = reactions(),
        )
    }

    private fun kotlinx.serialization.json.JsonObject.attachments(): List<AttachmentMetadata> = buildList {
        array("files").forEach { file ->
            val id = file.string("id")
            val title = file.string("name") ?: file.string("title")
            val size = file.long("size")
            add(
                AttachmentMetadata(
                    id = id?.let(::AttachmentId),
                    fileName = title,
                    mediaType = file.string("mimetype"),
                    sizeBytes = size,
                    permalink = (file.string("permalink") ?: file.string("permalink_public"))
                        ?.takeIf { it.startsWith("https://") },
                ),
            )
        }
        array("attachments").forEach { attachment ->
            val title = attachment.string("title") ?: attachment.string("fallback")
            val url = attachment.string("title_link") ?: attachment.string("from_url")
            if (title != null || url != null) {
                add(
                    AttachmentMetadata(
                        id = attachment.string("id")?.let(::AttachmentId),
                        fileName = title,
                        mediaType = attachment.string("mimetype"),
                        permalink = url?.takeIf { it.startsWith("https://") },
                    ),
                )
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObject.reactions(): List<MessageReaction> = array("reactions").mapNotNull { reaction ->
        val name = reaction.string("name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val users = reaction.array("users").mapNotNull { it.jsonPrimitive.contentOrNull }
            .distinct()
            .map { UserReference(workspace, UserId(it)) }
        MessageReaction(
            name = name,
            count = reaction.int("count") ?: users.size,
            users = users,
            reactedByCurrentUser = reaction.boolean("me"),
        )
    }

    private fun String.toMentions(): List<MentionTarget> {
        val result = mutableListOf<MentionTarget>()
        MENTION.findAll(this).forEach { match ->
            val userId = match.groups[1]?.value
            if (userId != null) {
                result += MentionTarget(
                    kind = MentionKind.USER,
                    user = UserReference(workspace, UserId(userId)),
                )
            } else {
                val broadcast = match.groups[2]?.value
                val kind = when (broadcast) {
                    "here" -> MentionKind.HERE
                    "channel" -> MentionKind.CHANNEL
                    "everyone" -> MentionKind.EVERYONE
                    else -> null
                }
                if (kind != null) result += MentionTarget(kind = kind, rawToken = "<!$broadcast>")
            }
        }
        return result.distinct()
    }

    private fun kotlinx.serialization.json.JsonObject.threadContextKey(): String? =
        threadRootTimestamp() ?: string("ts")?.takeIf { int("reply_count") == 0 }

    private fun kotlinx.serialization.json.JsonObject.threadRootTimestamp(): String? {
        val timestamp = string("ts") ?: return null
        val root = string("thread_ts")?.takeIf(String::isNotBlank)
        return when {
            root != null -> root
            (int("reply_count") ?: 0) > 0 -> timestamp
            else -> null
        }
    }

    private fun Instant.toSlackTimestamp(): String =
        "$epochSecond.${(nano / 1_000).toString().padStart(6, '0')}"

    private fun String.isSlackTimestamp(): Boolean = toInstant() != null

    private fun String.toInstant(): Instant? = runCatching {
        val decimal = toBigDecimal()
        val seconds = decimal.toLong()
        val nanos = decimal.subtract(BigDecimal.valueOf(seconds))
            .movePointRight(9)
            .toLong()
            .coerceIn(0L, 999_999_999L)
        Instant.ofEpochSecond(seconds, nanos)
    }.getOrNull()

    private fun kotlinx.serialization.json.JsonObject.array(name: String): List<kotlinx.serialization.json.JsonObject> =
        this[name]?.let { runCatching { it.jsonArray.filterIsInstance<kotlinx.serialization.json.JsonObject>() }.getOrNull() }.orEmpty()

    private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
        this[name]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.boolean(name: String): Boolean? =
        this[name]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.int(name: String): Int? =
        this[name]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.long(name: String): Long? =
        this[name]?.let { runCatching { it.jsonPrimitive.content.toLong() }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.objectValue(name: String): kotlinx.serialization.json.JsonObject? =
        this[name]?.let { runCatching { it.jsonObject }.getOrNull() }

    private fun kotlinx.serialization.json.JsonObject.nextCursor(): String? =
        objectValue("response_metadata")?.string("next_cursor")?.takeIf(String::isNotBlank)

    private companion object {
        val MENTION = Regex("<@([UW][A-Z0-9]{4,30})>|<!((?:here|channel|everyone))>")
    }
}
