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

    @Test
    fun `parses a root permalink as its own thread root`() {
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935682.674949", parsed?.messageTimestamp)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(false, parsed?.isReply)
        assertEquals(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `parses a reply permalink without confusing its timestamp with the thread root`() {
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?thread_ts=1794935682.674949&cid=C0CK3QVB8AC",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935694.518399", parsed?.messageTimestamp)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(true, parsed?.isReply)
        assertEquals(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?thread_ts=1794935682.674949&cid=C0CK3QVB8AC",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `canonicalizes supported query parameters and accepts a group conversation root`() {
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/G0CJ46HL6E9/p1794935682674949?cid=G0CJ46HL6E9&thread_ts=1794935682674949",
        )

        assertEquals("G0CJ46HL6E9", parsed?.conversationId)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(false, parsed?.isReply)
        assertEquals(
            "https://sphinx-lab.slack.com/archives/G0CJ46HL6E9/p1794935682674949?thread_ts=1794935682.674949&cid=G0CJ46HL6E9",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `rejects malformed or ambiguous thread permalink query parameters`() {
        val configured = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val prefix = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399"
        val invalidUrls = listOf(
            "$prefix?thread_ts=not-a-timestamp",
            "$prefix?thread_ts=1794935699.000001",
            "$prefix?cid=COTHER12345",
            "$prefix?thread_ts=1794935682.674949&thread_ts=1794935682.674949",
            "$prefix?cid=C0CK3QVB8AC&cid=C0CK3QVB8AC",
            "$prefix?unknown=value",
            "$prefix?thread_ts=",
            "$prefix?thread_ts=1794935682%2E674949",
            "$prefix?thread_ts=1794935682.674949&extra=value",
            "$prefix?",
            "$prefix#reply",
        )

        invalidUrls.forEach { raw ->
            assertNull(SlackPermalinkResolver.parseWorkspaceThreadUrl(configured, raw), raw)
        }
    }

    @Test
    fun `rejects foreign shared app malformed and insecure thread permalink URLs`() {
        val configured = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val invalidUrls = listOf(
            "https://other-workspace.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            "https://app.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            "http://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            "https://sphinx-lab.slack.com:8443/archives/C0CK3QVB8AC/p1794935682674949",
            "https://user:pass@sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/pbad?thread_ts=1794935682.674949",
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949/extra",
        )

        invalidUrls.forEach { raw ->
            assertNull(SlackPermalinkResolver.parseWorkspaceThreadUrl(configured, raw), raw)
        }
    }

    // ==== Additional edge case tests for parseWorkspaceThreadUrl ====

    @Test
    fun `parses compact timestamp format without decimal point as thread permalink`() {
        // Compact timestamps (11+ digits without decimal) should be normalized
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935682.674949", parsed?.messageTimestamp)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(false, parsed?.isReply)
    }

    @Test
    fun `accepts workspace subdomain host matching configured workspace`() {
        // Workspace subdomain should match when configured
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935682.674949", parsed?.messageTimestamp)
    }

    @Test
    fun `rejects workspace permalink on different workspace subdomain`() {
        // When configured workspace pins a subdomain, other subdomains should be rejected
        assertNull(
            SlackPermalinkResolver.parseWorkspaceThreadUrl(
                configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
                rawUrl = "https://other-workspace.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
            ),
        )
    }

    @Test
    fun `accepts thread_ts query parameter with compact timestamp format`() {
        // thread_ts can use compact (11-20 digit) format
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?thread_ts=1794935682674949",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935694.518399", parsed?.messageTimestamp)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(true, parsed?.isReply)
    }

    @Test
    fun `canonicalizes query parameters in deterministic order`() {
        // Parameters should be sorted: thread_ts first, then cid
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?cid=C0CK3QVB8AC&thread_ts=1794935682.674949",
        )

        // Check canonical URL has parameters in correct order
        assertEquals(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?thread_ts=1794935682.674949&cid=C0CK3QVB8AC",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `rejects blank rawUrl and whitespace padded URLs`() {
        assertNull(SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "",
        ))
        assertNull(SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "  ", // whitespace only
        ))
        assertNull(SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "  https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949  ", // padded with spaces
        ))
    }

    @Test
    fun `rejects thread_ts value that would make timestamp earlier than message timestamp`() {
        // thread_ts must be <= message timestamp for a valid permalink
        // This test verifies the comparison logic in the parser
        val configured = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val prefix = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399"

        // thread_ts value is greater than message timestamp - should be rejected
        assertNull(
            SlackPermalinkResolver.parseWorkspaceThreadUrl(
                configured,
                "$prefix?thread_ts=1794935700.000000", // later than message timestamp
            ),
        )
    }

    @Test
    fun `accepts thread permalink with only thread_ts (omits cid) for group conversation`() {
        // cid is optional when it can be inferred from the path
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/G0CJ46HL6E9/p1794935682674949?thread_ts=1794935682.674949",
        )

        assertEquals("G0CJ46HL6E9", parsed?.conversationId)
        assertEquals("1794935682.674949", parsed?.threadRootTimestamp)
        assertEquals(false, parsed?.isReply)
        // cid should not appear in canonicalUrl when not supplied
        assertEquals(
            "https://sphinx-lab.slack.com/archives/G0CJ46HL6E9/p1794935682674949?thread_ts=1794935682.674949",
            parsed?.canonicalUrl,
        )
    }

    @Test
    fun `accepts message timestamp with exactly 11 digits compact format`() {
        // The minimum valid compact timestamp format is 11 digits (normalized to 10.1)
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p10000000000", // 11 digits
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1000000000.0", parsed?.messageTimestamp)
    }

    @Test
    fun `accepts message timestamp with exactly 20 digits compact format`() {
        // The maximum valid compact timestamp format is 20 digits
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p17949356826749499999", // 20 digits
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935682.6749499999", parsed?.messageTimestamp)
    }

    @Test
    fun `rejects thread permalink with more than 20 digits in timestamp`() {
        // The regex maximum is 20 digits for compact format
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p123456789012345678901", // 21 digits
        )

        assertNull(parsed)
    }

    @Test
    fun `rejects thread permalink with 10 digits in timestamp (requires 11+ for compact format)`() {
        // The normalization requires 11+ digits for compact format
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1234567890", // 10 digits
        )

        assertNull(parsed)
    }

    @Test
    fun `rejects thread permalink with fewer than 10 digits in timestamp`() {
        // The regex minimum is 10 digits for the path
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p123456789", // 9 digits
        )

        assertNull(parsed)
    }

    @Test
    fun `accepts decimal thread_ts query parameter with minimum 1 digit after decimal`() {
        // The thread_ts query parameter can use decimal format (10 digits with 1-10 after decimal)
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            rawUrl = "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935694518399?thread_ts=1794935682.1",
        )

        assertEquals("C0CK3QVB8AC", parsed?.conversationId)
        assertEquals("1794935694.518399", parsed?.messageTimestamp)
        assertEquals("1794935682.1", parsed?.threadRootTimestamp)
        assertEquals(true, parsed?.isReply)
    }

}
