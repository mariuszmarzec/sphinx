package dev.mariusz.sphinx.connectors.slack

/**
 * Read-only access to the latest visible Slack snapshots.
 *
 * Implementations must serialize browser access with the background watcher and must not
 * persist/advance the watcher cursor or invoke downstream intake processors.
 */
fun interface SlackSnapshotReader {
    suspend fun readSnapshotsNow(): List<SlackMessageSnapshot>
}

/**
 * Explicit navigation to Slack's global Threads destination.
 *
 * Implementations must resolve the target inside the sidebar, refuse ambiguous
 * labels, and confirm the destination in the same workspace before reporting success.
 */
fun interface SlackThreadsNavigationReader {
    suspend fun navigateToThreadsViewNow(): SlackThreadsNavigationResult
}
