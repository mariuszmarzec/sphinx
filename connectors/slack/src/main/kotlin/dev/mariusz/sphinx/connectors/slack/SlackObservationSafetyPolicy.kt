package dev.mariusz.sphinx.connectors.slack

enum class SlackConversationReadState { READ, UNREAD, UNKNOWN }

/**
 * Fail-closed gate for browser navigation during observation.
 * Normally the operator must manually enable Slack's leave-unseen-messages-unread
 * preference and explicitly confirm it in Sphinx config. A separate exact-workspace
 * all-READ attestation can authorize read-only navigation for UNKNOWN rows only;
 * explicit UNREAD/badge evidence always blocks. This attestation never authorizes writes.
 */
object SlackObservationSafetyPolicy {
    fun mayNavigateToConversation(
        readState: SlackConversationReadState,
        leaveUnseenMessagesUnreadPreferenceConfirmed: Boolean,
        workspaceReadAttestationMatches: Boolean = false,
    ): Boolean =
        (leaveUnseenMessagesUnreadPreferenceConfirmed && readState == SlackConversationReadState.READ) ||
            (workspaceReadAttestationMatches && readState == SlackConversationReadState.UNKNOWN)

    /**
     * Global Threads is reached through a browser click, which may affect Slack
     * read state. This explicit opt-in is best-effort, not a guarantee.
     */
    fun mayNavigateToGlobalThreadsView(
        leaveUnseenMessagesUnreadPreferenceConfirmed: Boolean,
    ): Boolean = leaveUnseenMessagesUnreadPreferenceConfirmed
}
