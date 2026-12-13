package dev.mariusz.sphinx.recorder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceUrlPolicyTest {
    private val policy = WorkspaceUrlPolicy(
        allowedHosts = setOf("*.slack.com"),
        allowedPathPrefixes = setOf("/client/T1234567"),
    )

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
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/%252e%252e/admin"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://app.slack.com/client/T1234567/%252fadmin"))
    }

    @Test
    fun `rejects hosts outside the allowlist`() {
        assertFalse(policy.isAllowedWorkspaceUrl("https://evil-slack.com/client/T1234567"))
        assertFalse(policy.isAllowedWorkspaceUrl("https://accounts.google.com/client/T1234567"))
    }

    @Test
    fun `initial entry must be an exact configured workspace path prefix root`() {
        val policy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
        )
        assertTrue(policy.isAllowedWorkspaceEntryUrl("https://app.slack.com/client/T1234567"))
        assertTrue(policy.isAllowedWorkspaceEntryUrl("https://app.slack.com/client/T1234567/"))
        assertFalse(policy.isAllowedWorkspaceEntryUrl("https://app.slack.com/client/T1234567/C12345678"))
        assertFalse(policy.isAllowedWorkspaceEntryUrl("https://app.slack.com/client/T12345678"))
    }

    @Test
    fun `authentication redirect hosts must be explicitly configured`() {
        val defaultPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
        )
        assertFalse(defaultPolicy.isAllowedNavigationUrl("https://accounts.example.test/signin"))

        val explicitPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
            allowedAuthenticationHosts = setOf("accounts.example.test", "*.identity.example.test"),
        )
        assertTrue(explicitPolicy.isAllowedNavigationUrl("https://accounts.example.test/signin?state=opaque"))
        assertTrue(explicitPolicy.isAllowedNavigationUrl("https://login.identity.example.test/oauth/start"))
        assertFalse(explicitPolicy.isAllowedWorkspaceUrl("https://accounts.example.test/signin"))
        assertFalse(explicitPolicy.isAllowedNavigationUrl("https://evil.example.test/signin"))
    }

    @Test
    fun `same Slack host authentication routes are navigable but never capturable`() {
        val slackAuthPolicy = WorkspaceUrlPolicy(
            allowedHosts = setOf("app.slack.com"),
            allowedPathPrefixes = setOf("/client/T1234567"),
            allowedAuthenticationHosts = setOf("app.slack.com"),
        )
        assertTrue(slackAuthPolicy.isAllowedNavigationUrl("https://app.slack.com/signin"))
        assertTrue(slackAuthPolicy.isAllowedNavigationUrl("https://app.slack.com/ssb/redirect"))
        assertFalse(slackAuthPolicy.isAllowedWorkspaceUrl("https://app.slack.com/signin"))
        assertFalse(slackAuthPolicy.isAllowedWorkspaceUrl("https://app.slack.com/ssb/redirect"))
    }

    @Test
    fun `safe origin removes workspace paths query and fragments`() {
        assertEquals(
            "https://app.slack.com",
            policy.safeOrigin("https://app.slack.com/client/T1234567/C1234567?token=secret#reply"),
        )
        assertNull(policy.safeOrigin("https://evil-slack.com/client/T1234567"))
    }

    @Test
    fun `rejects unsafe configured path prefixes`() {
        assertFailsWith<IllegalArgumentException> {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("app.slack.com"),
                allowedPathPrefixes = setOf("/client/../admin"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("app.slack.com"),
                allowedPathPrefixes = setOf("/client\\workspace"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceUrlPolicy(
                allowedHosts = setOf("app.slack.com"),
                allowedPathPrefixes = setOf("/client/%2e%2e/admin"),
            )
        }
    }

    @Test
    fun `manifest url removes query parameters and fragments`() {
        assertEquals(
            "https://app.slack.com/client/T1234567/C1234567",
            policy.safeUrl("https://app.slack.com/client/T1234567/C1234567?token=secret#reply"),
        )
        assertNull(policy.safeUrl("https://example.com/client/T1234567"))
    }
}
