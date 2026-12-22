package dev.mariusz.sphinx.connectors.slack

import java.math.BigDecimal
import java.net.URI

internal data class ParsedSlackMessagePermalink(
    val conversationId: String,
    val messageTimestamp: String,
    val canonicalUrl: String,
)

internal data class ParsedSlackThreadPermalink(
    val conversationId: String,
    val messageTimestamp: String,
    val threadRootTimestamp: String,
    val isReply: Boolean,
    val canonicalUrl: String,
)

/**
 * Resolves a captured Slack archive link only when it identifies the exact
 * conversation and message currently being read. Slack DOM evidence may contain
 * relative /archives/... paths or absolute app.slack.com archive URLs. Both forms
 * are resolved against the validated live workspace page before a canonical HTTPS
 * permalink is exposed by the provider-neutral connector.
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


    /**
     * Parses a user-supplied workspace permalink into its exact message and thread root.
     *
     * Root permalinks omit `thread_ts`; their message timestamp is the thread root.
     * Reply permalinks carry `thread_ts` and may carry `cid`. Only these two query
     * parameters are accepted, and cid (when present) must match the path conversation.
     * This parser does not resolve UI state or claim that any replies have been read.
     */
    fun parseWorkspaceThreadUrl(
        configuredWorkspaceUrl: String,
        rawUrl: String,
    ): ParsedSlackThreadPermalink? = runCatching {
        if (rawUrl.isBlank() || rawUrl != rawUrl.trim()) return null
        val configured = URI(configuredWorkspaceUrl)
        val target = URI(rawUrl)
        val configuredHost = configured.host?.lowercase() ?: return null
        val targetHost = target.host?.lowercase() ?: return null
        if (!isAllowedSlackUri(configured) || !isAllowedSlackUri(target)) return null
        if (configuredHost == "app.slack.com" || configuredHost == "slack.com") return null
        if (targetHost != configuredHost) return null
        if (target.rawFragment != null) return null
        if (target.rawUserInfo != null || target.rawAuthority?.contains('@') == true) return null

        val rawPath = target.rawPath ?: return null
        val match = archivePath.matchEntire(rawPath) ?: return null
        val conversationId = match.groupValues[1]
        val pathDigits = match.groupValues[2].removePrefix("p")
        val messageTimestamp = normalizeSlackPermalinkTimestamp(pathDigits) ?: return null

        val parameters = linkedMapOf<String, String>()
        val rawQuery = target.rawQuery
        if (rawQuery != null) {
            if (rawQuery.isBlank()) return null
            for (part in rawQuery.split('&')) {
                val separator = part.indexOf('=')
                if (separator <= 0 || separator != part.lastIndexOf('=')) return null
                val key = part.substring(0, separator)
                val value = part.substring(separator + 1)
                if (key !in setOf("thread_ts", "cid") || value.isBlank()) return null
                if (parameters.put(key, value) != null) return null
            }
        }

        val suppliedConversationId = parameters["cid"]
        if (suppliedConversationId != null && suppliedConversationId != conversationId) return null

        val threadRootTimestamp = parameters["thread_ts"]
            ?.let(::normalizeSlackPermalinkTimestamp)
            ?: messageTimestamp.takeIf { "thread_ts" !in parameters }
            ?: return null
        val rootVsMessage = BigDecimal(threadRootTimestamp).compareTo(BigDecimal(messageTimestamp))
        if (rootVsMessage > 0) return null

        val isReply = rootVsMessage < 0
        val canonicalParameters = buildList {
            if ("thread_ts" in parameters) add("thread_ts=" + threadRootTimestamp)
            if (suppliedConversationId != null) add("cid=" + suppliedConversationId)
        }
        val canonicalQuery = canonicalParameters.joinToString("&")
        val canonicalUrl = "https://" + targetHost + rawPath +
            if (canonicalQuery.isEmpty()) "" else "?" + canonicalQuery

        ParsedSlackThreadPermalink(
            conversationId = conversationId,
            messageTimestamp = messageTimestamp,
            threadRootTimestamp = threadRootTimestamp,
            isReply = isReply,
            canonicalUrl = canonicalUrl,
        )
    }.getOrNull()

    private fun normalizeSlackPermalinkTimestamp(raw: String): String? {
        val compactPattern = Regex("^[0-9]{11,20}$")
        val decimalPattern = Regex("^[0-9]{10}\\.[0-9]{1,10}$")
        return when {
            compactPattern.matches(raw) -> raw.take(10) + "." + raw.drop(10)
            decimalPattern.matches(raw) -> raw
            else -> null
        }
    }

    /**
     * Parses a permalink captured from the live Slack DOM.
     *
     * Slack may expose archive links as either relative paths or absolute
     * `https://app.slack.com/archives/...` URLs. The inventory collector
     * normalizes both forms to a path, so runtime readers must do the same
     * without accepting an unrelated host.
     *
     * A captured link may use the current workspace host or Slack's canonical
     * app.slack.com host. The current page itself must already be a validated
     * HTTPS Slack workspace page; arbitrary user-supplied links use the stricter
     * parseWorkspaceMessageUrl path above.
     */
    fun parseCapturedArchiveLink(
        currentPageUrl: String,
        rawHref: String?,
        configuredWorkspaceUrl: String? = null,
    ): ParsedSlackMessagePermalink? = runCatching {
        if (rawHref.isNullOrBlank() || rawHref != rawHref.trim()) return null

        val current = URI(currentPageUrl)
        if (!isAllowedSlackUri(current)) return null
        val configuredWorkspace = configuredWorkspaceUrl?.let(::URI)
        if (configuredWorkspace != null && !isAllowedSlackUri(configuredWorkspace)) return null

        val target = current.resolve(rawHref)
        if (!isAllowedSlackUri(target)) return null

        val currentHost = current.host.orEmpty().lowercase()
        val configuredHost = configuredWorkspace?.host?.lowercase()
        val targetHost = target.host.orEmpty().lowercase()
        // A DOM-captured archive link is trusted on the current workspace host,
        // the configured workspace host, or the shared app.slack.com host. In
        // addition, when the validated current page is itself on the shared
        // app.slack.com host (which encodes no workspace identity), the live DOM
        // legitimately renders the link on the workspace's own subdomain
        // (<workspace>.slack.com); accept that subdomain here unless the
        // configured workspace URL pins a concrete subdomain. When the current
        // page is already on a specific workspace subdomain the workspace is
        // pinned, so links on other Slack subdomains remain rejected above.
        val targetIsSlackWorkspaceSubdomain =
            targetHost != "slack.com" && targetHost.endsWith(".slack.com")
        // The any-subdomain fallback below applies only when the configured
        // workspace does not pin a concrete subdomain; a configured concrete
        // subdomain already accepts its own host above (and nothing else).
        val configuredPinsConcreteSubdomain =
            configuredHost != null &&
                configuredHost != "slack.com" &&
                configuredHost != "app.slack.com" &&
                configuredHost.endsWith(".slack.com")
        val sharedHostSubdomainFallback =
            currentHost == "app.slack.com" &&
                !configuredPinsConcreteSubdomain &&
                targetIsSlackWorkspaceSubdomain
        if (targetHost != currentHost &&
            targetHost != configuredHost &&
            targetHost != "app.slack.com" &&
            !sharedHostSubdomainFallback
        ) return null
        if (target.rawUserInfo != null || target.rawAuthority?.contains('@') == true) return null

        val rawPath = target.rawPath ?: return null
        val match = archivePath.matchEntire(rawPath) ?: return null
        val conversationId = match.groupValues[1]
        val digits = match.groupValues[2].removePrefix("p")
        if (digits.length <= 10) return null
        val timestamp = digits.take(10) + "." + digits.drop(10)
        val canonical = URI(
            target.scheme,
            null,
            target.host,
            if (target.port == 443) -1 else target.port,
            target.path,
            null,
            null,
        ).toASCIIString()
        ParsedSlackMessagePermalink(conversationId, timestamp, canonical)
    }.getOrNull()

    fun resolve(
        currentPageUrl: String,
        rawHref: String?,
        expectedConversationId: String,
        expectedMessageTimestamp: String,
        configuredWorkspaceUrl: String? = null,
    ): String? {
        val parsed = parseCapturedArchiveLink(
            currentPageUrl = currentPageUrl,
            rawHref = rawHref,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
        ) ?: return null
        val expectedTimestamp = expectedMessageTimestamp.replace(".", "")
        if (parsed.conversationId != expectedConversationId ||
            parsed.messageTimestamp.replace(".", "") != expectedTimestamp
        ) {
            return null
        }
        return parsed.canonicalUrl
    }

    private fun isAllowedSlackUri(uri: URI): Boolean {
        val host = uri.host?.lowercase().orEmpty()
        val slackHost = host == "slack.com" || host.endsWith(".slack.com")
        return uri.scheme.equals("https", ignoreCase = true) &&
            slackHost &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)
    }
}
