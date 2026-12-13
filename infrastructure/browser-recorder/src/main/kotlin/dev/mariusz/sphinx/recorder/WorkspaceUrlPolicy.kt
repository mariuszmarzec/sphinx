package dev.mariusz.sphinx.recorder

import java.net.URI

/**
 * Restricts which HTTPS workspace pages may be captured.
 *
 * Host rules support exact hosts ("app.example.com") and explicit domain
 * suffixes ("*.example.com"). Path prefixes are checked on segment boundaries,
 * so "/workspace/123" does not match "/workspace/1234".
 *
 * Redirect handling: the policy validates the final destination URL after
 * following redirects. Intermediate redirect URLs are checked against the
 * same allowlist to prevent open-redirect bypasses.
 */
data class WorkspaceUrlPolicy(
    val allowedHosts: Set<String>,
    val allowedPathPrefixes: Set<String> = setOf("/"),
    /**
     * Maximum number of redirects to follow when validating a navigation
     * chain. Prevents infinite redirect loops.
     */
    val maxRedirects: Int = 10,

    /**
     * Whether to allow cross-origin redirects within the allowlist.
     * When false (default), redirects must stay on the same host.
     */
    val allowCrossOriginRedirects: Boolean = false,
) {
    init {
        require(allowedHosts.isNotEmpty()) { "At least one allowed host is required." }
        require(allowedPathPrefixes.isNotEmpty()) { "At least one allowed path prefix is required." }
        require(allowedHosts.all { it.isNotBlank() && !it.contains("/") }) {
            "Allowed hosts must be host names or explicit *.domain suffix rules."
        }
        require(allowedPathPrefixes.all { it.startsWith("/") }) {
            "Allowed path prefixes must start with '/'."
        }
        require(maxRedirects in 1..50) { "maxRedirects must be between 1 and 50." }
    }

    fun isAllowedWorkspaceUrl(rawUrl: String): Boolean {
        val uri = parseHttpsUrl(rawUrl) ?: return false
        if (!isAllowedHost(uri.host.orEmpty())) return false
        return pathMatches(uri.path.orEmpty())
    }

    /**
     * Validates a URL and its redirect chain. All URLs in the chain must
     * satisfy the allowlist. Returns the final destination URL if valid,
     * or null if any URL in the chain is disallowed or the chain exceeds
     * maxRedirects.
     */
    fun validateUrlChain(initialUrl: String, redirectChain: List<String> = emptyList()): String? {
        var currentUrl = initialUrl
        var redirectCount = 0
        val seenUrls = mutableSetOf<String>()

        // Check initial URL
        if (!isAllowedWorkspaceUrl(currentUrl)) return null
        seenUrls.add(normalizeForComparison(currentUrl))

        // Check each redirect in the chain
        for (redirectUrl in redirectChain) {
            redirectCount++
            if (redirectCount > maxRedirects) return null
            if (!isAllowedWorkspaceUrl(redirectUrl)) return null
            val normalized = normalizeForComparison(redirectUrl)
            if (normalized in seenUrls) return null // Redirect loop detected
            seenUrls.add(normalized)

            // Cross-origin redirect check
            if (!allowCrossOriginRedirects) {
                val currentHost = URI(currentUrl).host?.lowercase() ?: return null
                val redirectHost = URI(redirectUrl).host?.lowercase() ?: return null
                if (currentHost != redirectHost) return null
            }

            currentUrl = redirectUrl
        }

        return currentUrl
    }

    /**
     * Returns a URL safe for a manifest: credentials, query parameters and
     * fragments are never retained. Host allowlisting is still enforced.
     * Returns null if the URL is not allowed.
     */
    fun safeUrl(rawUrl: String): String? {
        val uri = parseHttpsUrl(rawUrl) ?: return null
        if (!isAllowedHost(uri.host.orEmpty())) return null
        // Build URL without query params or fragments for manifest safety
        return "https://" + uri.host.lowercase() + (uri.rawPath?.takeIf(String::isNotEmpty) ?: "/")
    }

    /**
     * Returns a URL with query parameters and fragments removed, but without
     * host allowlisting. Used for diagnostic logging where the host is already
     * known to be allowed.
     */
    fun sanitizeUrl(rawUrl: String): String? {
        val uri = parseHttpsUrl(rawUrl) ?: return null
        return "https://" + uri.host.lowercase() + (uri.rawPath?.takeIf(String::isNotEmpty) ?: "/")
    }

    private fun pathMatches(path: String): Boolean =
        allowedPathPrefixes.any { prefix ->
            val normalized = prefix.trimEnd('/').ifEmpty { "/" }
            normalized == "/" ||
                path == normalized ||
                path.startsWith(normalized + "/")
        }

    private fun isAllowedHost(host: String): Boolean {
        val normalized = host.lowercase()
        return allowedHosts.any { rule ->
            val value = rule.lowercase()
            when {
                value.startsWith("*.") -> {
                    val suffix = value.removePrefix("*.")
                    normalized == suffix || normalized.endsWith(".$suffix")
                }
                else -> normalized == value
            }
        }
    }

    private fun parseHttpsUrl(rawUrl: String): URI? = runCatching {
        // Do NOT decode here - the URI class handles percent-decoding appropriately.
        // We want to reject URLs with explicit credentials (userInfo) but allow
        // percent-encoded characters in the path/query which URI will decode.
        URI(rawUrl).takeIf { uri ->
            val path = uri.path.orEmpty()
            val hasTraversalSegment = path.split('/').any { it == "." || it == ".." }
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host != null &&
                uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443) &&
                !hasTraversalSegment &&
                !path.contains('\\')
        }
    }.getOrNull()

    private fun normalizeForComparison(url: String): String {
        val uri = URI(url)
        val host = uri.host?.lowercase() ?: ""
        val path = uri.rawPath?.takeIf(String::isNotEmpty) ?: "/"
        return "https://$host$path"
    }

    /**
     * Checks if a redirect is safe: within allowlist and not to a credential-containing host.
     * This is used by provider adapters to validate navigation safety.
     */
    fun isSafeRedirect(fromUrl: String, toUrl: String): Boolean {
        // URL with credentials cannot be a safe redirect target
        if (toUrl.contains("://") && toUrl.substring(toUrl.indexOf("://") + 3).contains("@")) {
            return false
        }
        val fromUri = URI(fromUrl)
        val toUri = URI(toUrl)
        // Must stay within allowed hosts
        if (!isAllowedHost(toUri.host.orEmpty())) return false
        // Must stay within allowed paths
        if (!pathMatches(toUri.path.orEmpty())) return false
        return true
    }
}