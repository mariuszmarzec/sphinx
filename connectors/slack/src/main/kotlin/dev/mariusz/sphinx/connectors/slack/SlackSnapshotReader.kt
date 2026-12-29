package dev.mariusz.sphinx.connectors.slack

/**
 * Read-only access to the latest visible Slack snapshots.
 *
 * Implementations must serialize browser access with the background watcher and must not
 * persist/advance the watcher cursor or invoke downstream intake processors.
 */

/** A workspace-scoped conversation state read passively from the visible sidebar. */
data class SlackConversationReadStateSnapshot(
    val conversationId: String,
    val conversationName: String?,
    val conversationKind: dev.mariusz.sphinx.domain.ConversationKind,
    val readState: SlackConversationReadState,
)

/**
 * Outcome of a bounded Slack sidebar observation. A candidate is not considered observed
 * until its exact route has been confirmed and its message containers have been inspected.
 * This lets history distinguish a genuinely empty conversation from a blocked navigation.
 */
data class SlackSnapshotObservation(
    val snapshots: List<SlackMessageSnapshot>,
    val discoveredConversationIds: Set<String>,
    val observedConversationIds: Set<String>,
    val blockedConversationReasons: Map<String, String> = emptyMap(),
    val globalBlockReason: String? = null,
)

/** Result of a targeted, read-only history traversal for one exact Slack conversation. */
data class SlackConversationHistoryObservation(
    val snapshots: List<SlackMessageSnapshot>,
    val reachedConversationStart: Boolean,
    val scrollIterations: Int,
    /** Unique messages visible before the first upward scroll was attempted. */
    val initialVisibleMessageCount: Int = 0,
)

/** Optional provider capability for traversing older virtualized messages in one conversation. */
interface SlackConversationHistoryReader {
    val supportsTargetedConversationHistory: Boolean
        get() = true

    suspend fun readConversationHistoryNow(
        conversationId: String,
        traceId: String,
    ): SlackConversationHistoryObservation?
}

/**
 * Reads only the already-rendered conversation/sidebar rows. Implementations must not
 * click, scroll, open unread conversations, or change provider read state.
 */
fun interface SlackConversationReadStateReader {
    suspend fun readConversationReadStatesNow(): List<SlackConversationReadStateSnapshot>
}

fun interface SlackSnapshotReader {
    /** Source mode is available even when a successful scan returns no snapshots. */
    val sourceMode: String
        get() = "UNKNOWN"

    /** True only when the source has a configured, explicit read-state attribute and exact values. */
    val supportsConversationReadState: Boolean
        get() = false

    suspend fun readSnapshotsNow(): List<SlackMessageSnapshot>

    /** Optional observation metadata. Legacy readers may return null and keep their old contract. */
    suspend fun readSnapshotObservationNow(traceId: String): SlackSnapshotObservation? = null

    /** Optional correlation hook; readers that do not support it keep their original behavior. */
    suspend fun readSnapshotsNow(traceId: String): List<SlackMessageSnapshot> = readSnapshotsNow()
}

/**
 * Explicit navigation to Slack's global Threads destination.
 *
 * Implementations must resolve the target inside the sidebar, refuse ambiguous
 * labels, and confirm the destination in the same workspace before reporting success.
 */
fun interface SlackThreadsNavigationReader {
    suspend fun navigateToThreadsViewNow(): SlackThreadsNavigationResult

    /** Optional correlation hook for connector → Playwright diagnostics. */
    suspend fun navigateToThreadsViewNow(traceId: String): SlackThreadsNavigationResult =
        navigateToThreadsViewNow()
}
