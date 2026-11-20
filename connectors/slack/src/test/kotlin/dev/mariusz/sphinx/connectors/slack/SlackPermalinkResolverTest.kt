package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SlackPermalinkResolverTest {
    private val pageUrl = "https://app.slack.com/client/T0CJ373PAR1/C1234567"
    private val conversationId = "C1234567"
    private val messageTimestamp = "1794852000.000100"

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
                currentPageUrl = pageUrl,
                rawHref = "https://user:pass@app.slack.com/archives/C1234567/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
        assertNull(
            SlackPermalinkResolver.resolve(
                currentPageUrl = pageUrl,
                rawHref = "https://app.slack.com:8443/archives/C1234567/p1794852000000100",
                expectedConversationId = conversationId,
                expectedMessageTimestamp = messageTimestamp,
            ),
        )
    }
}
