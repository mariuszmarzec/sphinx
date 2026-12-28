package dev.mariusz.sphinx.connectors.slack

enum class SlackConversationReadState { READ, UNREAD, UNKNOWN }

/**
 * Fail-closed gate for browser navigation during observation.
 * The operator must manually enable Slack's leave-unseen-messages-unread
 * preference and explicitly confirm it in Sphinx config. Sphinx never changes it.
 */
object SlackObservationSafetyPolicy {
    fun mayNavigateToConversation(
        readState: SlackConversationReadState,
        leaveUnseenMessagesUnreadPreferenceConfirmed: Boolean,
    ): Boolean =
        leaveUnseenMessagesUnreadPreferenceConfirmed && readState == SlackConversationReadState.READ

    /**
     * Global Threads is reached through a browser click, which may affect Slack
     * read state. This explicit opt-in is best-effort, not a guarantee.
     */
    fun mayNavigateToGlobalThreadsView(
        leaveUnseenMessagesUnreadPreferenceConfirmed: Boolean,
    ): Boolean = leaveUnseenMessagesUnreadPreferenceConfirmed
}
