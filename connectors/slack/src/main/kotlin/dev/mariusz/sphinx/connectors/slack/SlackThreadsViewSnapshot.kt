package dev.mariusz.sphinx.connectors.slack

import java.time.Instant

/**
 * Read state of the global Slack Threads navigation item or one entry in its
 * aggregated Threads view. UNKNOWN is intentional for incomplete/partial observations. The live reader uses
 * an explicit, list-scoped Unread divider; visual styling is never used as evidence.
 */
enum class SlackUnreadState {
    READ,
    UNREAD,
    UNKNOWN,
}

/**
 * One row in Slack's global Threads view. This is deliberately separate from
 * [SlackThreadMessageSnapshot], which represents a reply rendered in a
 * per-conversation thread pane.
 *
 * The root identity scopes a thread; latestReply describes the most recent
 * reply visible in the global Threads list, not necessarily the full thread.
 */
data class SlackThreadListEntrySnapshot(
    val conversationId: String,
    val conversationName: String?,
    val rootMessageTs: String,
    val rootMessagePermalink: String? = null,
    val latestReply: SlackThreadMessageSnapshot? = null,
    val replyCount: Int? = null,
    val unreadState: SlackUnreadState = SlackUnreadState.UNKNOWN,
    /** IDs of every reply observed in a direct conversation thread-pane snapshot. */
    val observedReplyMessageIds: Set<String> = emptySet(),
) {
    init {
        require(conversationId.isNotBlank()) { "Thread conversation ID must not be blank" }
        require(rootMessageTs.isNotBlank()) { "Thread root timestamp must not be blank" }
        require(replyCount == null || replyCount >= 0) { "Thread reply count cannot be negative" }
    }
}

/**
 * A read-only snapshot of Slack's global Threads sidebar destination.
 *
 * navigationUnreadState describes the global sidebar item; entry unreadState
 * describes an individual aggregated thread row. They must not be conflated.
 */
data class SlackThreadsViewSnapshot(
    val capturedAt: Instant,
    val navigationUnreadState: SlackUnreadState = SlackUnreadState.UNKNOWN,
    val entries: List<SlackThreadListEntrySnapshot>,
    /** Null means pagination/continuation was not inspected. */
    val hasMore: Boolean? = null,
) {
    /**
     * Remove repeated observations of the same root thread while preserving
     * Slack's first-seen visual order. Rows without identity cannot be safely
     * deduplicated and are retained.
     */
    fun distinctEntries(): List<SlackThreadListEntrySnapshot> {
        val observationsByRoot =
            linkedMapOf<Pair<String, String>, MutableList<SlackThreadListEntrySnapshot>>()
        entries.forEach { entry ->
            observationsByRoot
                .getOrPut(entry.conversationId to entry.rootMessageTs) { mutableListOf() }
                .add(entry)
        }

        return observationsByRoot.values.map { observations ->
            val first = observations.first()
            val observedStates = observations.map { it.unreadState }.distinct()
            if (observedStates.size == 1) {
                first
            } else {
                // Conflicting/partial duplicate observations must not promote an
                // ambiguous thread to READ or UNREAD based on whichever row came first.
                first.copy(unreadState = SlackUnreadState.UNKNOWN)
            }
        }
    }
}
