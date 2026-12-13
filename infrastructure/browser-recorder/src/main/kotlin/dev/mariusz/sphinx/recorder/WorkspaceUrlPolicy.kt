package dev.mariusz.sphinx.recorder

import java.net.URI

/**
 * Restricts which HTTPS workspace pages may be captured.
 *
 * Host rules support exact hosts ("app.example.com") and explicit domain
 * suffixes ("*.example.com"). Path prefixes are checked on segment boundaries,
 * so "/workspace/123" does not match "/workspace/1234".
 */
data class WorkspaceUrlPolicy(
    val allowedHosts: Set<String>,
    val allowedPathPrefixes: Set<String> = setOf("/"),
    /** Explicit HTTPS origins that may be used for manual SSO/login redirects. */
    val allowedAuthenticationHosts: Set<String> = emptySet(),
) {
    init {
        require(allowedHosts.isNotEmpty()) { "At least one allowed host is required." }
        require(allowedPathPrefixes.isNotEmpty()) { "At least one allowed path prefix is required." }
        require((allowedHosts + allowedAuthenticationHosts).all(::isValidHostRule)) {
            "Allowed hosts must be valid host names or explicit *.domain suffix rules without ports or paths."
        }
        require(allowedPathPrefixes.all { prefix ->
            prefix.startsWith("/") &&
                !prefix.contains('\\') &&
                !prefix.contains('%') &&
                !prefix.contains('?') &&
                !prefix.contains('#') &&
                prefix.split('/').none { it == "." || it == ".." }
        }) {
            "Allowed path prefixes must be absolute paths without traversal segments or backslashes."
        }
    }

    fun isAllowedWorkspaceUrl(rawUrl: String): Boolean {
        val uri = parseHttpsUrl(rawUrl) ?: return false
        if (!isAllowedHost(uri.host.orEmpty())) return false
        return pathMatches(uri.path.orEmpty())
    }

    /** Only an explicitly configured path-prefix root can be used as initial browser page. */
    fun isAllowedWorkspaceEntryUrl(rawUrl: String): Boolean {
        val uri = parseHttpsUrl(rawUrl) ?: return false
        if (!isAllowedHost(uri.host.orEmpty())) return false
        val path = uri.path.orEmpty().trimEnd('/').ifEmpty { "/" }
        return allowedPathPrefixes.any { prefix ->
            path == prefix.trimEnd('/').ifEmpty { "/" }
        }
    }

    /**
     * Navigation destinations are restricted to the configured workspace routes
     * plus authentication hosts explicitly opted into by the operator. Auth hosts
     * are never considered workspace pages and can never be captured.
     */
    fun isAllowedNavigationUrl(rawUrl: String): Boolean {
        val uri = parseHttpsUrl(rawUrl) ?: return false
        val host = uri.host.orEmpty()
        if (isAllowedHost(host) && pathMatches(uri.path.orEmpty())) return true
        // Authentication may share the workspace host but use a different path
        // (for example app.slack.com/signin). Such pages are navigable only when
        // that exact host is also explicitly in the authentication allowlist.
        return isAllowedAuthenticationHost(host)
    }

    /**
     * Returns a URL safe for a manifest: credentials, query parameters and
     * fragments are never retained. Host allowlisting is still enforced.
     */
    fun safeUrl(rawUrl: String): String? {
        val uri = parseHttpsUrl(rawUrl) ?: return null
        if (!isAllowedHost(uri.host.orEmpty())) return null
        return "https://" + uri.host.lowercase() + (uri.rawPath?.takeIf(String::isNotEmpty) ?: "/")
    }

    /**
     * Returns only the allowlisted host origin for network metadata. Paths,
     * workspace/channel IDs, query strings and fragments are never emitted.
     */
    fun safeOrigin(rawUrl: String): String? {
        val uri = parseHttpsUrl(rawUrl) ?: return null
        if (!isAllowedHost(uri.host.orEmpty())) return null
        return "https://" + uri.host.lowercase()
    }

    private fun pathMatches(path: String): Boolean =
        allowedPathPrefixes.any { prefix ->
            val normalized = prefix.trimEnd('/').ifEmpty { "/" }
            normalized == "/" ||
                path == normalized ||
                path.startsWith(normalized + "/")
        }

    private fun isAllowedHost(host: String): Boolean =
        allowedHosts.any { hostRuleMatches(host, it) }

    private fun isAllowedAuthenticationHost(host: String): Boolean =
        allowedAuthenticationHosts.any { hostRuleMatches(host, it) }

    private fun hostRuleMatches(host: String, rule: String): Boolean {
        val normalized = host.lowercase()
        val value = rule.lowercase()
        return if (value.startsWith("*.")) {
            val suffix = value.removePrefix("*.")
            normalized == suffix || normalized.endsWith(".$suffix")
        } else {
            normalized == value
        }
    }

    private fun isValidHostRule(rule: String): Boolean {
        val value = rule.removePrefix("*.")
        if (value.isBlank() || rule.count { it == '*' } > 1 || (rule.contains('*') && !rule.startsWith("*."))) {
            return false
        }
        if (value.length > 253 || value.startsWith(".") || value.endsWith(".")) return false
        return value.split('.').all { label ->
            label.isNotBlank() &&
                label.length <= 63 &&
                label.first().isLetterOrDigit() &&
                label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }

    private fun parseHttpsUrl(rawUrl: String): URI? = runCatching {
        URI(rawUrl).takeIf { uri ->
            val path = uri.path.orEmpty()
            val hasTraversalSegment = path.split('/').any { it == "." || it == ".." }
            val hasEncodedTraversal = Regex("(?i)%(?:2e|2f|5c|25)").containsMatchIn(uri.rawPath.orEmpty())
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host != null &&
                uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443) &&
                !hasTraversalSegment &&
                !hasEncodedTraversal &&
                !path.contains('\\')
        }
    }.getOrNull()
}
