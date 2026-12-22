package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SlackPermalinkResolverTest {
    private val pageUrl = "https://app.slack.com/client/T0CJ373PAR1/C1234567"
    private val conversationId = "C1234567"
    private val messageTimestamp = "1794852000.000100"


    @Test
    fun `parses a message permalink only on the exact workspace specific hostname`() {
        val parsed = SlackPermalinkResolver.parseWorkspaceMessageUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
        )

        assertEquals("C1234567", parsed?.conversationId)
        assertEquals("1794852000.000100", parsed?.messageTimestamp)
        assertEquals(
            "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `rejects shared app host because it cannot prove the workspace`() {
        assertNull(
            SlackPermalinkResolver.parseWorkspaceMessageUrl(
                configuredWorkspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
                rawUrl = "https://app.slack.com/archives/C1234567/p1794852000000100",
            ),
        )
    }

    @Test
    fun `rejects foreign workspace host query fragment credentials and malformed paths`() {
        val configured = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val invalidUrls = listOf(
            "https://another-workspace.slack.com/archives/C1234567/p1794852000000100",
            "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100?origin=thread",
            "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100#message",
            "https://user:pass@sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
            "http://sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
            "https://sphinx-lab.slack.com:8443/archives/C1234567/p1794852000000100",
            "https://sphinx-lab.slack.com/archives/C1234567",
            "https://sphinx-lab.slack.com/archives/C1234567/pbad",
            "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100/extra",
            "https://sphinx-lab.slack.com/archives%2FC1234567%2Fp1794852000000100",
            "https://sphinx-lab.slack.com/archives/C1234567%2Fp1794852000000100",
        )

        invalidUrls.forEach { raw ->
            assertNull(
                SlackPermalinkResolver.parseWorkspaceMessageUrl(configured, raw),
                raw,
            )
        }
    }

    @Test
    fun `resolves the observed relative archive path against the current Slack page`() {
        val permalink = SlackPermalinkResolver.resolve(
            currentPageUrl = pageUrl,
            rawHref = "/archives/C1234567/p1794852000000100?origin=thread#message",
            expectedConversationId = conversationId,
            expectedMessageTimestamp = messageTimestamp,
        )

        assertEquals(
            "https://app.slack.com/archives/C1234567/p1794852000000100",
            permalink,
        )
    }

    @Test
    fun `resolves absolute canonical app links from the workspace vanity host`() {
        val permalink = SlackPermalinkResolver.resolve(
            currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1/C1234567",
            rawHref = "https://app.slack.com/archives/C1234567/p1794852000000100",
            expectedConversationId = conversationId,
            expectedMessageTimestamp = messageTimestamp,
        )

        assertEquals(
            "https://app.slack.com/archives/C1234567/p1794852000000100",
            permalink,
        )
    }

    @Test
    fun `resolves the configured vanity host when the active browser page uses app Slack`() {
        val permalink = SlackPermalinkResolver.resolve(
            currentPageUrl = "https://app.slack.com/client/T0CJ373PAR1/C1234567",
            rawHref = "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
            expectedConversationId = conversationId,
            expectedMessageTimestamp = messageTimestamp,
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
        )

        assertEquals(
            "https://sphinx-lab.slack.com/archives/C1234567/p1794852000000100",
            permalink,
        )
    }

    @Test
    fun `rejects an absolute archive link on a different Slack workspace host`() {
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1/C1234567",
                rawHref = "https://another-workspace.slack.com/archives/C1234567/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
    }

    @Test
    fun `rejects an archive link for another conversation`() {
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = pageUrl,
                rawHref = "/archives/C7654321/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
    }

    @Test
    fun `rejects an archive link for another message timestamp`() {
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = pageUrl,
                rawHref = "/archives/C1234567/p1794852000000999",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
    }

    @Test
    fun `rejects non Slack hosts and insecure URLs`() {
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = pageUrl,
                rawHref = "https://evil.example/archives/C1234567/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = "http://app.slack.com/client/T0CJ373PAR1/C1234567",
                rawHref = "/archives/C1234567/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
    }

    @Test
    fun `rejects a Slack archive link with credentials or non standard port`() {
        assertNull(
            SlackPermalinkResolver.resolve(
                pageUrl,
                "https://user:pass@app.slack.com/archives/C1234567/p1794852000000100",
                conversationId,
                messageTimestamp,
            ),
        )
        assertNull(
            SlackPermalinkResolver.resolve(
                pageUrl,
                "https://app.slack.com:8443/archives/C1234567/p1794852000000100",
                conversationId,
                messageTimestamp,
            ),
        )
    }

    // ==== Regression tests for REQ-SLACK-002: global Threads view on app.slack.com ====

    @Test
    fun `shared app host accepts absolute workspace subdomain archive links`() {
        // When the current page is on app.slack.com (no workspace identity pinned),
        // live DOM renders archive links on the workspace's own subdomain
        val parsed = SlackPermalinkResolver.parseCapturedArchiveLink(
            "https://app.slack.com/client/T0CJ373PAR1",
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
            "https://app.slack.com/client/T0CJ373PAR1",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935736.924989", parsed?.messageTimestamp)
        assertEquals(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `shared app host accepts relative archive links resolving onto the shared host`() {
        // When the current page is on app.slack.com, a relative /archives/...
        // href resolves back onto the app.slack.com host and still parses;
        // live DOM may emit either relative paths or absolute subdomain hrefs.
        val parsed = SlackPermalinkResolver.parseCapturedArchiveLink(
            "https://app.slack.com/client/T0CJ373PAR1",
            "/archives/C0CK3QVB8AC/p1794935736924989",
            "https://app.slack.com/client/T0CJ373PAR1",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935736.924989", parsed?.messageTimestamp)
        // Relative path resolves to app.slack.com when current page is on app.slack.com
        assertEquals(
            "https://app.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `shared app host rejects archive links on the slack root host`() {
        // A target on bare slack.com (without workspace prefix) should be rejected
        // because it's not a concrete workspace subdomain
        assertNull(
            SlackPermalinkResolver.parseCapturedArchiveLink(
                "https://app.slack.com/client/T0CJ373PAR1",
                "https://slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                "https://app.slack.com/client/T0CJ373PAR1",
            ),
        )
    }

    @Test
    fun `shared app host rejects non-Slack archive targets`() {
        // Non-Slack hosts should still be rejected
        assertNull(
            SlackPermalinkResolver.parseCapturedArchiveLink(
                "https://app.slack.com/client/T0CJ373PAR1",
                "https://evil.com/archives/C0CK3QVB8AC/p1794935736924989",
                "https://app.slack.com/client/T0CJ373PAR1",
            ),
        )
        assertNull(
            SlackPermalinkResolver.parseCapturedArchiveLink(
                "https://app.slack.com/client/T0CJ373PAR1",
                "http://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                "https://app.slack.com/client/T0CJ373PAR1",
            ),
        )
    }

    @Test
    fun `workspace subdomain page rejects cross-workspace archive links`() {
        // When the current page is on a specific workspace subdomain,
        // links on another-workspace.slack.com should be rejected
        assertNull(
            SlackPermalinkResolver.parseCapturedArchiveLink(
                "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                "https://other-workspace.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                "https://sphinx-lab.slack.com",
            ),
        )
    }

    @Test
    fun `shared app host pins the configured workspace subdomain when one is configured`() {
        // When the configured workspace URL pins a concrete subdomain, the
        // any-subdomain fallback must not accept other subdomains; only the
        // configured subdomain itself is trusted.
        val configured = "https://sphinx-lab.slack.com"
        assertNull(
            SlackPermalinkResolver.parseCapturedArchiveLink(
                "https://app.slack.com/client/T0CJ373PAR1",
                "https://other-workspace.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                configured,
            ),
        )
        val parsed = SlackPermalinkResolver.parseCapturedArchiveLink(
            "https://app.slack.com/client/T0CJ373PAR1",
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
            configured,
        )
        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935736.924989", parsed?.messageTimestamp)
    }
}
