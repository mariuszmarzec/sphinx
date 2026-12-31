package dev.mariusz.sphinx.connectors.slack

import java.time.Instant

/**
 * Minimal identity metadata observed in the configured Slack workspace.
 * The opaque user ID is the only stable identity; names are search/display metadata.
 */
data class SlackUserDirectoryEntry(
    val workspaceId: String,
    val userId: String,
    val displayName: String? = null,
    val realName: String? = null,
    val username: String? = null,
    val isBot: Boolean? = null,
    val isDeleted: Boolean? = null,
    val isRestricted: Boolean? = null,
    val firstSeenAt: Instant,
    val lastSeenAt: Instant,
    val updatedAt: Instant,
)

enum class SlackUserMatchField {
    USER_ID,
    DISPLAY_NAME,
    REAL_NAME,
    USERNAME,
    EMAIL,
}

data class SlackUserSearchMatch(
    val user: SlackUserDirectoryEntry,
    val matchedFields: Set<SlackUserMatchField>,
    val matchType: String,
)

/** Durable workspace-scoped storage. Implementations must merge partial observations. */
interface SlackUserDirectoryStore {
    suspend fun upsert(entries: List<SlackUserDirectoryEntry>)
    suspend fun search(workspaceId: String, query: String, limit: Int = 50): List<SlackUserSearchMatch>
}

/** Optional live, browser-only people search. Null capability is represented explicitly. */
interface SlackUserDirectorySearchReader {
    val supportsUserDirectorySearch: Boolean
    suspend fun searchUsersNow(query: String, traceId: String): List<SlackUserDirectoryEntry>
}


/**
 * Slack user IDs are opaque workspace/enterprise identities. Enterprise Grid may use W-prefixed
 * IDs; callers must treat those exactly like the traditional U-prefixed IDs.
 */
object SlackUserIdFormat {
    private val canonicalPattern = Regex("^[UW][A-Z0-9]{4,30}$")

    fun isValid(value: String): Boolean = canonicalPattern.matches(value)
}
