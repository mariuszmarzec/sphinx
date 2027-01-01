package dev.mariusz.sphinx.domain

import java.time.Instant

@JvmInline
value class ProviderId(val value: String) {
    init { require(value.isNotBlank()) { "Provider ID must not be blank" } }
}

@JvmInline
value class WorkspaceId(val value: String) {
    init { require(value.isNotBlank()) { "Workspace ID must not be blank" } }
}

@JvmInline
value class UserId(val value: String) {
    init { require(value.isNotBlank()) { "User ID must not be blank" } }
}

@JvmInline
value class AttachmentId(val value: String) {
    init { require(value.isNotBlank()) { "Attachment ID must not be blank" } }
}

/** Stable provider identity. The ID is opaque and is never inferred from a display name. */
data class ProviderReference(
    val id: ProviderId,
    val displayName: String? = null,
)

/** A workspace is always scoped to the provider that issued its opaque ID. */
data class WorkspaceReference(
    val provider: ProviderReference,
    val id: WorkspaceId,
    val displayName: String? = null,
)

/** A user ID is only meaningful inside its provider workspace. */
data class UserReference(
    val workspace: WorkspaceReference,
    val id: UserId,
    val displayName: String? = null,
    val username: String? = null,
)

/** Provider-neutral conversation identity, scoped to one workspace. */
data class ScopedConversationReference(
    val workspace: WorkspaceReference,
    val id: ConversationId,
    val kind: ConversationKind,
    val displayName: String? = null,
    val permalink: String? = null,
    /** Null when the provider did not expose a trustworthy sidebar star state. */
    val isStarred: Boolean? = null,
    /** Provider-native sidebar section ID; null when not exposed. */
    val sectionId: String? = null,
    /**
     * Exact participant evidence for a group conversation. Null means the
     * provider has not exposed a trustworthy participant set; display names
     * are never used to synthesize missing members.
     */
    val participants: List<UserReference>? = null,
) {
    init {
        require(participants == null || kind == ConversationKind.GROUP_DIRECT_MESSAGE) {
            "Participant sets are only valid for group direct messages"
        }
        participants?.let { members ->
            require(members.size >= 2) { "A group direct message requires at least two participants" }
            require(members.all { member ->
                member.workspace.provider.id == workspace.provider.id &&
                    member.workspace.id == workspace.id
            }) { "Group direct-message participants must belong to the same provider workspace" }
            require(members.map { it.id }.distinct().size == members.size) {
                "Group direct-message participant IDs must be unique"
            }
        }
    }
}

data class MessageReference(
    val conversation: ScopedConversationReference,
    val id: MessageId,
    /** Exact thread root timestamp when this reference identifies a reply; null for top-level messages. */
    val threadRootMessageId: MessageId? = null,
)

data class ThreadReference(
    val rootMessage: MessageReference,
)

enum class MentionKind {
    USER,
    HERE,
    CHANNEL,
    EVERYONE,
}

data class MentionTarget(
    val kind: MentionKind,
    val user: UserReference? = null,
    /** Original provider token when no stable user reference exists. */
    val rawToken: String? = null,
) {
    init {
        require((kind == MentionKind.USER) == (user != null)) {
            "USER mentions require a user reference; broadcast mentions must not carry one"
        }
    }
}

data class AttachmentMetadata(
    val id: AttachmentId? = null,
    val fileName: String? = null,
    val mediaType: String? = null,
    val sizeBytes: Long? = null,
    val permalink: String? = null,
) {
    init {
        require(sizeBytes == null || sizeBytes >= 0) { "Attachment size cannot be negative" }
    }
}

/** Reaction evidence returned by a provider for a message. */
data class MessageReaction(
    val name: String,
    val count: Int,
    val users: List<UserReference> = emptyList(),
    val reactedByCurrentUser: Boolean? = null,
) {
    init {
        require(name.isNotBlank()) { "Reaction name must not be blank" }
        require(count >= 0) { "Reaction count cannot be negative" }
    }
}

enum class MessageReadState {
    READ,
    UNREAD,
    UNKNOWN,
}

/** Edit/delete information is explicit; a deleted message is not represented as an empty message. */
data class MessageMutationState(
    val editedAt: Instant? = null,
    val deletedAt: Instant? = null,
) {
    val isEdited: Boolean get() = editedAt != null
    val isDeleted: Boolean get() = deletedAt != null
}

/** One provider-neutral reply item captured as part of a conversation's thread context. */
data class ThreadMessageContext(
    val messageId: MessageId?,
    val author: UserReference?,
    val sentAt: Instant?,
    val body: String,
    val permalink: String? = null,
    val mentions: List<MentionTarget> = emptyList(),
    val attachments: List<AttachmentMetadata> = emptyList(),
    val mutation: MessageMutationState = MessageMutationState(),
    val mutationStateAvailable: Boolean = false,
    val reactions: List<MessageReaction> = emptyList(),
)

/**
 * Describes whether the provider proved that every reply in this thread was enumerated.
 *
 * UNKNOWN is the conservative default for DOM snapshots and other observations that expose
 * visible replies without proving that the thread has no further pages or virtualized items.
 */
enum class ThreadContextCompleteness {
    /** The provider has positive terminal evidence that no further replies remain. */
    COMPLETE,

    /** The provider observed only part of the thread; a continuation may be available. */
    PARTIAL,

    /** The provider exposed a visible subset or could not prove an end-of-thread boundary. */
    UNKNOWN,
}

/**
 * A non-null context means the provider inspected or observed thread content. The replies list
 * contains the messages actually observed; it is not necessarily the complete thread.
 *
 * An empty list means no replies were observed. It means a thread is known to have no replies
 * only when [completeness] is COMPLETE. Null context means the provider could not inspect it.
 */
data class ThreadContext(
    val replies: List<ThreadMessageContext>,
    val completeness: ThreadContextCompleteness = ThreadContextCompleteness.UNKNOWN,
    /** Opaque provider cursor for a known continuation; callers must not parse it. */
    val nextCursor: String? = null,
) {
    init {
        require(nextCursor == null || nextCursor.isNotBlank()) {
            "Thread continuation cursor must not be blank"
        }
        require(nextCursor == null || completeness == ThreadContextCompleteness.PARTIAL) {
            "A continuation cursor requires PARTIAL thread context"
        }
    }
}

/** Canonical provider-neutral message shape consumed by application use cases. */
data class NormalizedMessage(
    val reference: MessageReference,
    val author: UserReference,
    val sentAt: Instant,
    val body: String,
    val thread: ThreadReference? = null,
    val permalink: String? = null,
    val mentions: List<MentionTarget> = emptyList(),
    val attachments: List<AttachmentMetadata> = emptyList(),
    val readState: MessageReadState = MessageReadState.UNKNOWN,
    val mutation: MessageMutationState = MessageMutationState(),
    val collectedAt: Instant? = null,
    /** Stable reason the configured operator is included in a recent-message result. */
    val operatorRelevance: String? = null,
    /** Null means unavailable/uninspected; a present empty context means no replies were found. */
    val threadContext: ThreadContext? = null,
    /** Null means mutation state was not inspected by the provider. */
    val mutationStateAvailable: Boolean? = null,
    /** Conversation-level state from an explicit provider signal; never inferred from styling. */
    val conversationReadState: MessageReadState = MessageReadState.UNKNOWN,
    val reactions: List<MessageReaction> = emptyList(),
)

enum class ConnectorCapability {
    READ_RECENT_MESSAGES,
    READ_CONVERSATION_HISTORY,
    READ_THREADS,
    READ_GLOBAL_THREADS_VIEW,
    NAVIGATE_GLOBAL_THREADS_VIEW,
    READ_ATTACHMENTS,
    READ_UNREAD_STATE,
    READ_MESSAGE_MUTATIONS,
    RESOLVE_USERS,
    RESOLVE_CHANNELS,
    RESOLVE_GROUP_DIRECT_MESSAGES,
    SEND_MESSAGES,
    MODIFY_EMOJI_REACTIONS,
    SEARCH_MESSAGES,
    READ_SAVED_ITEMS,
    WRITE_SAVED_ITEMS,
    READ_USER_GROUPS,
    WRITE_USER_GROUPS,
}

data class ConnectorCapabilities(
    val supported: Set<ConnectorCapability> = emptySet(),
) {
    fun supports(capability: ConnectorCapability): Boolean = capability in supported
}

data class ConnectorDescriptor(
    val provider: ProviderReference,
    val capabilities: ConnectorCapabilities,
)

data class MessagePageRequest(
    val limit: Int = 20,
    /** Opaque cursor issued by the provider adapter; callers must not parse it. */
    val cursor: String? = null,
) {
    init { require(limit in 1..100) { "Page limit must be between 1 and 100" } }
}

enum class PageDirection {
    OLDER,
    NEWER,
}

data class MessageReadFreshness(
    val sourceState: String,
    val lastSuccessfulScanAt: Instant? = null,
    val refreshedAt: Instant? = null,
    val stale: Boolean = false,
)

data class MessagePage(
    val messages: List<NormalizedMessage>,
    /** Null means there is no next page in the requested direction. */
    val nextCursor: String? = null,
    val freshness: MessageReadFreshness? = null,
    /** Optional machine-readable provider metadata; consumers must treat unknown keys as opaque. */
    val metadata: Map<String, String> = emptyMap(),
)

data class RecentMessagesQuery(
    val workspace: WorkspaceReference,
    val operatorUser: UserReference? = null,
    val since: Instant? = null,
    val page: MessagePageRequest = MessagePageRequest(),
    val unreadOnly: Boolean = false,
    val providerFilter: ProviderId? = null,
    val conversationIdFilter: ConversationId? = null,
    val conversationKindFilter: ConversationKind? = null,
    val refresh: Boolean = true,
)

data class ConversationHistoryQuery(
    val conversation: ScopedConversationReference,
    val page: MessagePageRequest = MessagePageRequest(limit = 50),
    val direction: PageDirection = PageDirection.OLDER,
    val refresh: Boolean = true,
    val includeThreadContext: Boolean = true,
    val oldest: Instant? = null,
    val latest: Instant? = null,
) {
    init {
        require(oldest == null || latest == null || !oldest.isAfter(latest)) {
            "Conversation history oldest bound must not be after latest bound"
        }
    }
}

/** Provider-neutral query for bounded message search. */
data class MessageSearchQuery(
    val text: String,
    val conversationId: ConversationId? = null,
    val fromUserId: UserId? = null,
    val toUserId: UserId? = null,
    val after: java.time.LocalDate? = null,
    val before: java.time.LocalDate? = null,
    val on: java.time.LocalDate? = null,
    val threadOnly: Boolean = false,
    val page: Int = 1,
    val pageSize: Int = 100,
) {
    init {
        require(text.isNotBlank()) { "Message search text is required" }
        require(text.length <= 1_000) { "Message search text is too long" }
        require(page >= 1) { "Message search page must be positive" }
        require(pageSize in 1..100) { "Message search page size must be between 1 and 100" }
        require(after == null || before == null || !after.isAfter(before)) {
            "Message search after date cannot be later than before date"
        }
    }
}

/** Provider-neutral single message returned by a search operation. */
data class MessageSearchMatch(
    val conversation: ScopedConversationReference,
    val message: MessageReference,
    val author: UserReference?,
    val sentAt: Instant,
    val body: String,
    val permalink: String?,
    val threadRootMessageId: MessageId? = null,
    val username: String? = null,
)

/** Bounded provider search result; next page is explicit and never inferred from missing data. */
data class MessageSearchPage(
    val matches: List<MessageSearchMatch>,
    val page: Int,
    val pageSize: Int,
    val totalMatches: Int? = null,
    val totalPages: Int? = null,
    val hasMore: Boolean = false,
    val requestId: String? = null,
    val providerQuery: String? = null,
)

enum class DestinationKind {
    USER,
    CHANNEL,
    GROUP_DIRECT_MESSAGE,
}

data class DestinationQuery(
    val workspace: WorkspaceReference,
    val kind: DestinationKind,
    val searchTerm: String,
    val limit: Int = 20,
    val refresh: Boolean = true,
) {
    init { require(limit in 1..100) { "Destination limit must be between 1 and 100" } }
}

sealed interface MessagingDestination {
    val workspace: WorkspaceReference
    val displayName: String?

    data class User(
        override val workspace: WorkspaceReference,
        val userId: UserId,
        override val displayName: String? = null,
        /** Provider-resolved Slack member handle; display names never authorize. */
        val username: String? = null,
    ) : MessagingDestination

    data class Channel(
        override val workspace: WorkspaceReference,
        val conversationId: ConversationId,
        override val displayName: String? = null,
        /** Provider-resolved Slack channel name; not the canonical destination identity. */
        val channelName: String? = null,
    ) : MessagingDestination

    /** A group direct message is a conversation destination, never an individual participant. */
    data class GroupDirectMessage(
        override val workspace: WorkspaceReference,
        val conversationId: ConversationId,
        override val displayName: String? = null,
        /** Complete participants only when proven by the provider's exact group header. */
        val participants: List<UserReference>? = null,
    ) : MessagingDestination {
        init {
            participants?.let { members ->
                require(members.size >= 2) { "A group direct message requires at least two participants" }
                require(members.all { member ->
                    member.workspace.provider.id == workspace.provider.id &&
                        member.workspace.id == workspace.id
                }) { "Group direct-message participants must belong to the same provider workspace" }
                require(members.map { it.id }.distinct().size == members.size) {
                    "Group direct-message participant IDs must be unique"
                }
            }
        }
    }
}

/** Zero, one or multiple candidates are represented explicitly; ambiguity is not auto-resolved. */
data class DestinationResolution(
    val candidates: List<MessagingDestination>,
)

data class SendMessageCommand(
    val destination: MessagingDestination,
    val body: String,
    val thread: ThreadReference? = null,
    val requestId: String,
)

data class SentMessage(
    val message: NormalizedMessage,
)

sealed interface ConnectorError {
    data class UnsupportedCapability(val capability: ConnectorCapability) : ConnectorError
    data class AuthenticationRequired(val detail: String? = null) : ConnectorError
    data class ProviderUnavailable(val detail: String? = null, val retryable: Boolean = true) : ConnectorError
    data class Failed(val code: String, val detail: String, val retryable: Boolean = false) : ConnectorError
    /**
     * The shared outbound authorization policy denied this send before any
     * provider side effect. Carries the canonical destination and a stable,
     * secret-free denial reason code (see security `DenialReason`).
     */
    data class OutboundDenied(
        val canonicalAddress: String,
        val reason: String,
        val policyVersion: Long,
    ) : ConnectorError

    /**
     * The reaction target could not be confirmed (wrong workspace, wrong conversation,
     * missing message, or message in UNKNOWN/UNREAD state).
     */
    data class SlackReactionTargetNotConfirmed(
        val workspaceId: String,
        val conversationId: String,
        val messageId: String,
        val reason: String,
    ) : ConnectorError

    /**
     * The post-click state could not be confirmed (picker ambiguity, disabled control,
     * network hiccup, or ambiguous UI outcome).
     */
    data class SlackReactionOutcomeUnknown(
        val emoji: String,
        val action: EmojiReactionAction,
        val reason: String,
    ) : ConnectorError
}

enum class EmojiReactionAction {
    ADD,
    REMOVE,
}

data class EmojiReactionCommand(
    val message: MessageReference,
    val emoji: String,
    val action: EmojiReactionAction,
    val requestId: String,
)

data class EmojiReactionResult(
    val message: MessageReference,
    val emoji: String,
    val action: EmojiReactionAction,
    val changed: Boolean,
    val postActionState: String, // "added" or "removed"
)

sealed interface ConnectorResult<out T> {
    data class Success<T>(val value: T) : ConnectorResult<T>
    data class Failure(val error: ConnectorError) : ConnectorResult<Nothing>
}
