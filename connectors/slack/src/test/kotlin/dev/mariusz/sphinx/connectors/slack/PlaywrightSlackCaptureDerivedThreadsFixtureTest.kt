package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PlaywrightSlackCaptureDerivedThreadsFixtureTest {
    @Test
    fun `sanitized schema v4 capture maps visible groups and retains final partial group`() {
        val fixture = checkNotNull(
            javaClass.getResource("/slack/fixtures/sphinx-lab-schema-v4-threads.html"),
        ) { "Sanitized schema-v4 Threads fixture is missing" }
        val html = fixture.openStream().bufferedReader().use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(3, snapshot.entries.size)
                assertEquals(SlackUnreadState.UNKNOWN, snapshot.navigationUnreadState)
                assertNull(snapshot.hasMore)

                val first = snapshot.entries[0]
                assertEquals("C0CK3QVB8AC", first.conversationId)
                assertNull(first.conversationName)
                assertEquals("1794935736.924989", first.rootMessageTs)
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                    first.rootMessagePermalink,
                )
                assertEquals("1794936841.942579", first.latestReply?.messageId)
                assertEquals("U0CJ98TCXPC", first.latestReply?.senderId)
                assertEquals("", first.latestReply?.text)
                assertNull(first.replyCount)
                assertEquals(SlackUnreadState.UNKNOWN, first.unreadState)

                val second = snapshot.entries[1]
                assertEquals("1794935682.674949", second.rootMessageTs)
                assertEquals("1794935694.518399", second.latestReply?.messageId)
                assertEquals("U0CJ98TCXPC", second.latestReply?.senderId)
                assertEquals(SlackUnreadState.UNKNOWN, second.unreadState)

                // This captured viewport ends during the final thread group; retain
                // visible root/reply data without inventing hasMore or replyCount.
                val partial = snapshot.entries[2]
                assertEquals("1794935651.840789", partial.rootMessageTs)
                assertEquals("1794935669.458449", partial.latestReply?.messageId)
                assertEquals("U0CJD7XMS12", partial.latestReply?.senderId)
                assertNull(partial.replyCount)
                assertEquals(SlackUnreadState.UNKNOWN, partial.unreadState)
            } finally {
                browser.close()
            }
        }
    }
}
