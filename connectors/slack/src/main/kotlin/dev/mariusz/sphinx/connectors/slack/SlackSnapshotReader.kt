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
