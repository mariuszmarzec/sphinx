package dev.mariusz.sphinx.recorder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceUrlPolicySecurityTest {
    // Base policy matching original tests - allows client workspace
    private val policy = WorkspaceUrlPolicy(
        allowedHosts = setOf("*.slack.com"),
        allowedPathPrefixes = setOf("/client/T1234567"),
    )

    // === Basic allowlist tests (existing functionality) ===

    @Test
    fun `allows configured Slack workspace routes`() {
        assertTrue(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/C1234567"))
        assertTrue(policy.isAllowedWorkspaceUrl("https://sphinx-lab.slack.com/client/T1234567"))
        assertTrue(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/C1234567/thread"))
    }

    @Test
    fun `rejects sibling workspace identifiers and unrelated routes`() {
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T12345678/C1234567"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T9999999/C1234567"))
    }

    @Test
    fun `rejects non HTTPS urls credentials and nonstandard ports`() {
        assertFalse(policy.isAllowedWorkspaceUrl("http://app.slack.com/client/T1234567"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://user:password@app.slack.com/client/T1234567"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com:8443/client/T1234567"))
    }

    @Test
    fun `rejects path traversal even when the path begins with the allowed workspace prefix`() {
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/../admin"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/%2e%2e/admin"))
    }

    @Test
    fun `rejects hosts outside the allowlist`() {
        assertFalse(policy.isAllowedWorkspaceUrl("https://evil-slack.com/client/T1234567"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://accounts.google.com/client/T1234567"))
    }

    // === Query/header/secret redaction tests ===

    @Test
    fun `safeUrl removes query parameters`() {
        assertEquals(
            "https://app.slack.com/client/T1234567/C1234567",
            policy.safeUrl("https://app.slack.com/client/T1234567/C1234567?token=secret123&user_email=admin@example.com"),
        )
    }

    @Test
    fun `safeUrl removes fragments`() {
        assertEquals(
            "https://app.slack.com/client/T1234567/C1234567",
            policy.safeUrl("https://app.slack.com/client/T1234567/C1234567#reply-123"),
        )
    }

    @Test
    fun `safeUrl removes both query parameters and fragments`() {
        assertEquals(
            "https://app.slack.com/client/T1234567/C1234567",
            policy.safeUrl("https://app.slack.com/client/T1234567/C1234567?token=secret#reply-123"),
        )
    }

    @Test
    fun `safeUrl rejects URLs with embedded credentials (security)`() {
        // URLs with credentials should be rejected, not accepted with safe URL
        assertNull(policy.safeUrl("https://user:password@app.slack.com/client/T1234567"))
    }

    @Test
    fun `safeUrl returns null for disallowed URLs`() {
        assertNull(policy.safeUrl("https://evil.com/client/T1234567"))
    }

    @Test
    fun `sanitizeUrl removes secrets without host allowlist check`() {
        // sanitizeUrl removes query/fragments but doesn't check host allowlist
        assertEquals(
            "https://app.slack.com/client/T1234567/C1234567",
            policy.sanitizeUrl("https://app.slack.com/client/T1234567/C1234567?access_token=xoxb-secret"),
        )
    }

    @Test
    fun `URL-encoded path traversal is rejected via parsed path`() {
        // URL-encoded double-dot for path traversal - when URI decodes it, it becomes ".." in path
        assertFalse(
            policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/%2e%2e/admin"),
        )
    }

    // === Redirect handling tests ===

    @Test
    fun `validateUrlChain approves chain within same host`() {
        val result = policy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf("https://app.slack.com/client/T1234567?redirect=true"),
        )
        assertEquals("https://app.slack.com/client/T1234567?redirect=true", result)
    }

    @Test
    fun `validateUrlChain rejects chain leaving allowed hosts`() {
        val result = policy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf("https://evil.com/phishing"),
        )
        assertNull(result)
    }

    @Test
    fun `validateUrlChain rejects redirect to sibling workspace`() {
        val result = policy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf("https://app.slack.com/client/T9999999/C1234567"),
        )
        assertNull(result)
    }

    @Test
    fun `validateUrlChain detects redirect loops`() {
        val result = policy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf(
                "https://app.slack.com/client/T1234567/C1234567", // Same as initial, loop
            ),
        )
        assertNull(result)
    }

    @Test
    fun `validateUrlChain respects maxRedirects limit`() {
        val smallPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
            maxRedirects = 3,
        )
        val chain = listOf(
            "https://app.slack.com/page/1",
            "https://app.slack.com/page/2",
            "https://app.slack.com/page/3",
            "https://app.slack.com/page/4", // Would exceed maxRedirects=3
        )
        val result = smallPolicy.validateUrlChain("https://app.slack.com/page/1", chain)
        assertNull(result)
    }

    @Test
    fun `validateUrlChain enforces same-host by default`() {
        val result = policy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf("https://custom.slack.com/client/T1234567/C1234567"),
        )
        // Different subdomain but same base domain - should be rejected without allowCrossOriginRedirects
        assertNull(result)
    }

    @Test
    fun `validateUrlChain allows cross-origin with flag enabled`() {
        val permissivePolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com", "custom.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
            allowCrossOriginRedirects = true,
        )
        val result = permissivePolicy.validateUrlChain(
            "https://app.slack.com/client/T1234567/C1234567",
            listOf("https://custom.slack.com/client/T1234567/C1234567"),
        )
        assertEquals("https://custom.slack.com/client/T1234567/C1234567", result)
    }

    // === Planted secret redaction tests ===

    @Test
    fun `safeUrl does not leak session tokens in URL`() {
        // Verify that even if a URL contains a session token as query parameter,
        // it is removed in the safe URL
        val urlWithToken = "https://app.slack.com/client/T1234567?d=1&gs=1&xoxp-test-secret-token"
        val safe = policy.safeUrl(urlWithToken)
        // Safe URL should not contain any token parameters
        assertFalse(safe!!.contains("token"))
        assertFalse(safe.contains("xoxp"))
    }

    @Test
    fun `safeUrl does not leak workspace IDs in unexpected places`() {
        // Workspace IDs in query params should not appear in safe URL
        val url = "https://app.slack.com/client/T1234567?team=T9999999"
        val safe = policy.safeUrl(url)
        assertEquals("https://app.slack.com/client/T1234567", safe)
        assertFalse(safe!!.contains("T9999999"))
    }

    // === Edge case tests ===

    @Test
    fun `maxRedirects must be between 1 and 50`() {
        var error: IllegalArgumentException? = null
        try {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("example.com"),
                allowedPathPrefixes = setOf("/"),
                maxRedirects = 0,
            )
        } catch (e: IllegalArgumentException) {
            error = e
        }
        assertTrue(error != null && error.message?.contains("maxRedirects") == true)

        error = null
        try {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("example.com"),
                allowedPathPrefixes = setOf("/"),
                maxRedirects = 100,
            )
        } catch (e: IllegalArgumentException) {
            error = e
        }
        assertTrue(error != null && error.message?.contains("maxRedirects") == true)
    }

    @Test
    fun `wildcard host matching works correctly`() {
        val wildcardPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("*.slack.com"),
            allowedPathPrefixes = setOf("/"),
        )
        assertTrue(wildcardPolicy.isAllowedWorkspaceUrl("https://app.slack.com"))
        assertTrue(wildcardPolicy.isAllowedWorkspaceUrl("https://team.slack.com"))
        assertTrue(wildcardPolicy.isAllowedWorkspaceUrl("https://sub.team.slack.com"))
        assertFalse(wildcardPolicy.isAllowedWorkspaceUrl("https://slack.com.evil.com"))
    }

    @Test
    fun `path prefix boundary matching works correctly`() {
        // Path prefix should match on segment boundaries
        val strictPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("example.com"),
            allowedPathPrefixes = setOf("/workspace/123"),
        )
        assertTrue(strictPolicy.isAllowedWorkspaceUrl("https://example.com/workspace/123"))
        assertTrue(strictPolicy.isAllowedWorkspaceUrl("https://example.com/workspace/123/channel/456"))
        // Should NOT match /workspace/1234 (different workspace ID)
        assertFalse(strictPolicy.isAllowedWorkspaceUrl("https://example.com/workspace/1234"))
    }

    @Test
    fun `empty allowed hosts is rejected`() {
        var error: IllegalArgumentException? = null
        try {
            WorkspaceUrlPolicy(
                allowedHosts = setOf(),
                allowedPathPrefixes = setOf("/"),
            )
        } catch (e: IllegalArgumentException) {
            error = e
        }
        assertTrue(error != null && error.message?.contains("allowed host") == true)
    }

    @Test
    fun `hosts containing slash are rejected`() {
        var error: IllegalArgumentException? = null
        try {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("example.com/malicious"),
                allowedPathPrefixes = setOf("/"),
            )
        } catch (e: IllegalArgumentException) {
            error = e
        }
        assertTrue(error != null && error.message?.contains("host names") == true)
    }

    @Test
    fun `path prefixes not starting with slash are rejected`() {
        var error: IllegalArgumentException? = null
        try {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("example.com"),
                allowedPathPrefixes = setOf("client"),
            )
        } catch (e: IllegalArgumentException) {
            error = e
        }
        assertTrue(error != null && error.message?.contains("path prefixes") == true)
    }
}