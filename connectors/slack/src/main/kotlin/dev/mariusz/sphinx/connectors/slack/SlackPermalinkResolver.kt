package dev.mariusz.sphinx.connectors.slack

import java.net.URI

/**
 * Resolves a captured Slack archive link only when it identifies the exact
 * conversation and message currently being read. Slack DOM evidence contains
 * relative /archives/... paths, so they must be resolved against the live page
 * before the provider-neutral connector can expose an HTTPS permalink.
 */
internal object SlackPermalinkResolver {
    private val archivePath = Regex("^/archives/([CDG][A-Z0-9]{4,30})/(p[0-9]{10,20})$")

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

        val match = archivePath.matchEntire(target.path.orEmpty()) ?: return null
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
