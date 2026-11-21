package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PlaywrightSlackThreadsViewDomReaderTest {
    @Test
    fun `global Threads list maps roots and latest visible replies without inferring unread state`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val snapshot = SlackThreadsViewDomReader.capture(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertNotNull(snapshot)
                assertEquals(2, snapshot.entries.size)
                assertEquals(SlackUnreadState.UNKNOWN, snapshot.navigationUnreadState)
                assertEquals(null, snapshot.hasMore)

                val first = snapshot.entries[0]
                assertEquals("C1234567", first.conversationId)
                assertEquals("#channel-one", first.conversationName)
                assertEquals("1794935736.924989", first.rootMessageTs)
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C1234567/p1794935736924989",
                    first.rootMessagePermalink,
                )
                assertEquals("1794936841.942579", first.latestReply?.messageId)
                assertEquals("U1234568", first.latestReply?.senderId)
                assertEquals("Reply two @here @mention", first.latestReply?.text)
                assertEquals(setOf("U1234570"), first.latestReply?.mentionedUserIds)
                assertEquals(true, first.latestReply?.hasHereMention)
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C1234567/p1794936841942579",
                    first.latestReply?.permalink,
                )
                assertEquals(null, first.replyCount)
                assertEquals(SlackUnreadState.UNKNOWN, first.unreadState)

                val second = snapshot.entries[1]
                assertEquals("D1234567", second.conversationId)
                assertEquals("1794935000.100200", second.rootMessageTs)
                assertNull(second.latestReply)
                assertEquals(SlackUnreadState.UNKNOWN, second.unreadState)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `source does not launch or navigate a browser for a passive Threads read`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-passive-read-test")
        val profileDirectory = temporaryDirectory.resolve("browser-profile")
        val selectors = SlackDomSelectors(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-channel-id",
            conversationKindAttribute = "data-channel-type",
            conversationTitle = "[data-qa='view_header']",
            messageContainers = "[data-qa='message_container']",
            messageIdAttribute = "data-msg-ts",
            messageText = "[data-qa='message_content']",
            senderName = "[data-qa='message_sender_name']",
            senderIdSelector = "[data-qa='message_sender_name']",
            senderIdAttribute = "data-message-sender",
            timestampSelector = "[data-ts]",
            timestampAttribute = "data-ts",
            mentionTargetSelector = "[data-member-id]",
            mentionTargetAttribute = "data-member-id",
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Lab",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                workspaceId = "T0CJ373PAR1",
                currentUserId = "U1234567",
                profileDirectory = profileDirectory,
                selectors = selectors,
                headless = true,
            ),
        )

        try {
            assertNull(source.readThreadsViewNow())
            assertFalse(Files.exists(profileDirectory), "A passive read must not create a browser profile")
        } finally {
            source.close()
        }
    }

    @Test
    fun `reader returns null when the global Threads view is not open`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent("<main><h1>Channel</h1></main>")

                val snapshot = SlackThreadsViewDomReader.capture(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertNull(snapshot)
            } finally {
                browser.close()
            }
        }
    }

    private fun fixtureHtml() = """
        <!doctype html>
        <html>
          <body>
            <div role="group" aria-label="Threads"><h1>Threads</h1></div>
            <div role="list" aria-label="Unrelated onboarding list">
              <div role="listitem" data-qa="virtual-list-item">Not a thread</div>
            </div>
            <div role="presentation">
              <div role="list">
                <div role="listitem" data-qa="virtual-list-item">
                  <a href="/archives/C1234567/p1794935736924989">
                    <span data-channel-id="C1234567">#channel-one</span>
                  </a>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="message_container"
                       data-msg-ts="1794935736.924989"
                       data-msg-channel-id="C1234567">
                    <div data-qa="message_content">Root message</div>
                    <button data-qa="message_sender_name" data-message-sender="U1234567">Root author</button>
                    <a data-ts="1794935736.924989" href="/archives/C1234567/p1794935736924989">time</a>
                  </div>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="message_container"
                       data-msg-ts="1794936000.000001"
                       data-msg-channel-id="C1234567">
                    <div data-qa="message_content">Reply one</div>
                    <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author one</button>
                    <a data-ts="1794936000.000001" href="/archives/C1234567/p1794936000000001">time</a>
                  </div>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="message_container"
                       data-msg-ts="1794936841.942579"
                       data-msg-channel-id="C1234567">
                    <div data-qa="message_content">Reply two @here <a data-member-id="U1234570">@mention</a></div>
                    <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author two</button>
                    <a data-ts="1794936841.942579" href="/archives/C1234567/p1794936841942579">time</a>
                  </div>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="reply_container">
                    <div data-qa="message_input"
                         data-channel-id="C1234567"
                         data-thread-ts="1794935736.924989"></div>
                  </div>
                </div>

                <div role="listitem" data-qa="virtual-list-item">
                  <a href="/archives/D1234567/p1794935000100200">
                    <span data-channel-id="D1234567">Direct message</span>
                  </a>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="message_container"
                       data-msg-ts="1794935000.100200"
                       data-msg-channel-id="D1234567">
                    <div data-qa="message_content">Only root</div>
                    <button data-qa="message_sender_name" data-message-sender="U1234569">Root author</button>
                    <a data-ts="1794935000.100200" href="/archives/D1234567/p1794935000100200">time</a>
                  </div>
                </div>
                <div role="listitem" data-qa="virtual-list-item">
                  <div data-qa="reply_container">
                    <div data-qa="message_input"
                         data-channel-id="D1234567"
                         data-thread-ts="1794935000.100200"></div>
                  </div>
                </div>
              </div>
            </div>
          </body>
        </html>
    """.trimIndent()
}
