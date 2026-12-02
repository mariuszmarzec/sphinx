package dev.mariusz.sphinx.connectors.slack

import java.net.URI

internal data class ParsedSlackMessagePermalink(
    val conversationId: String,
    val messageTimestamp: String,
    val canonicalUrl: String,
)

/**
 * Resolves a captured Slack archive link only when it identifies the exact
 * conversation and message currently being read. Slack DOM evidence contains
 * relative /archives/... paths, so they must be resolved against the live page
 * before the provider-neutral connector can expose an HTTPS permalink.
 */
internal object SlackPermalinkResolver {
    private val archivePath = Regex("^/archives/([CDG][A-Z0-9]{4,30})/(p[0-9]{10,20})$")

    /**
     * Parses a user-supplied link only on a workspace-specific Slack hostname.
     *
     * app.slack.com is shared by many workspaces and the archive path does not
     * encode a team ID, so accepting it would make cross-workspace validation
     * impossible. Require an exact configured workspace subdomain instead.
     */
    fun parseWorkspaceMessageUrl(
        configuredWorkspaceUrl: String,
        rawUrl: String,
    ): ParsedSlackMessagePermalink? = runCatching {
        if (rawUrl.isBlank() || rawUrl != rawUrl.trim()) return null
        val configured = URI(configuredWorkspaceUrl)
        val target = URI(rawUrl)
        val configuredHost = configured.host?.lowercase() ?: return null
        val targetHost = target.host?.lowercase() ?: return null
        if (!isAllowedSlackUri(configured) || !isAllowedSlackUri(target)) return null
        if (configuredHost == "app.slack.com" || configuredHost == "slack.com") return null
        if (targetHost != configuredHost) return null
        if (target.rawQuery != null || target.rawFragment != null) return null
        if (target.rawUserInfo != null || target.rawAuthority?.contains('@') == true) return null
        val rawPath = target.rawPath ?: return null
        val match = archivePath.matchEntire(rawPath) ?: return null
        val conversationId = match.groupValues[1]
        val digits = match.groupValues[2].removePrefix("p")
        if (digits.length <= 10) return null
        val timestamp = digits.take(10) + "." + digits.drop(10)
        // The raw path has already matched an ASCII-only exact pattern, so it
        // can be preserved without re-encoding or accepting encoded separators.
        val canonical = "https://$targetHost$rawPath"
        ParsedSlackMessagePermalink(conversationId, timestamp, canonical)
    }.getOrNull()

    fun resolve(
        currentPageUrl: String,
        rawHref: String?,
        expectedConversationId: String,
        expectedMessageTimestamp: String,
    ): String? = runCatching {
        if (rawHref.isNullOrBlank()) return null

        val current = URI(currentPageUrl)
        if (!isAllowedSlackUri(current)) return null

        val target = current.resolve(rawHref)
        if (!isAllowedSlackUri(target)) return null

        val match = archivePath.matchEntire(target.rawPath.orEmpty()) ?: return null
        val targetConversationId = match.groupValues[1]
        val targetMessageTimestamp = match.groupValues[2].removePrefix("p")
        val expectedTimestamp = expectedMessageTimestamp.replace(".", "")

        if (targetConversationId != expectedConversationId ||
            targetMessageTimestamp != expectedTimestamp
        ) {
            return null
        }

        URI(
            target.scheme,
            null,
            target.host,
            target.port,
            target.path,
            null,
            null,
        ).toASCIIString()
    }.getOrNull()

    private fun isAllowedSlackUri(uri: URI): Boolean {
        val host = uri.host?.lowercase().orEmpty()
        val slackHost = host == "slack.com" || host.endsWith(".slack.com")
        return uri.scheme.equals("https", ignoreCase = true) &&
            slackHost &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)
    }
}
