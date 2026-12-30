package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaywrightSlackThreadsViewDomReaderTest {
    @Test
    fun `complete global Threads list without an unread divider marks all confirmed entries read`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    fixtureHtml().replace(
                        """<div role="list">""",
                        """<div role="list" aria-setsize="8">""",
                    ),
                )

                val snapshot = SlackThreadsViewDomReader.capture(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                val actual = assertNotNull(snapshot)
                assertEquals(2, actual.entries.size)
                assertEquals(SlackUnreadState.UNKNOWN, actual.navigationUnreadState)
                assertNull(actual.hasMore)

                val first = actual.entries[0]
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
                assertEquals(SlackUnreadState.READ, first.unreadState)

                val second = actual.entries[1]
                assertEquals("D1234567", second.conversationId)
                assertEquals("1794935000.100200", second.rootMessageTs)
                assertNull(second.latestReply)
                assertEquals(SlackUnreadState.READ, second.unreadState)
            } finally {
                browser.close()
            }
        }
    }


    @Test
    fun `global Threads list without terminal total metadata keeps no-divider state unknown`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                // All visible thread groups have matching composer boundaries, but
                // the list exposes no terminal total. A virtualized subset must not
                // be promoted to READ merely because its visible groups are closed.
                page.setContent(fixtureHtml())

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(2, snapshot.entries.size)
                assertTrue(snapshot.entries.all { it.unreadState == SlackUnreadState.UNKNOWN })
                assertNull(snapshot.hasMore)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader distinguishes a selected thread detail pane from the global root list`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads">
                          <div data-qa="threads_view_column">
                            <div role="list">
                              <div role="listitem" data-qa="virtual-list-item">
                                <div data-qa="message_container"
                                     data-msg-ts="1794936841.942579"
                                     data-msg-channel-id="C1234567">
                                  <div data-qa="message_content">Visible message</div>
                                </div>
                              </div>
                              <div role="listitem" data-qa="virtual-list-item">
                                <div data-qa="reply_container">
                                  <div data-qa="message_input"
                                       data-channel-id="C1234567"
                                       data-thread-ts="1794935736.924989"></div>
                                </div>
                              </div>
                            </div>
                            <div data-qa="threads_footer"></div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.THREAD_DETAIL_VIEW_ONLY, result.status)
                assertNull(result.snapshot)
                assertEquals(1, result.visibleListCount)
                assertEquals(2, result.semanticListItemCount)
                assertEquals(
                    mapOf(
                        "ROW_HAS_MESSAGE_CONTAINER" to 1,
                        "ROW_HAS_REPLY_COMPOSER" to 1,
                    ),
                    result.rootIdentityDiagnostics?.reasonCounts,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader resolves absolute app Slack root and reply permalinks`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="https://app.slack.com/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#channel-one</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Visible reply</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
                              <a data-ts="1794936841.942579"
                                 href="https://app.slack.com/archives/C1234567/p1794936841942579">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                val entry = snapshot.entries.single()
                assertEquals("C1234567", entry.conversationId)
                assertEquals(
                    "https://app.slack.com/archives/C1234567/p1794935736924989",
                    entry.rootMessagePermalink,
                )
                assertEquals("1794936841.942579", entry.latestReply?.messageId)
                assertEquals(
                    "https://app.slack.com/archives/C1234567/p1794936841942579",
                    entry.latestReply?.permalink,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader accepts configured workspace vanity links from canonical app Slack page`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="https://sphinx-lab.slack.com/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#channel-one</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Visible reply</div>
                              <a data-ts="1794936841.942579"
                                 href="https://sphinx-lab.slack.com/archives/C1234567/p1794936841942579">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://app.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                        configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
                    ),
                )
                val entry = snapshot.entries.single()
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C1234567/p1794935736924989",
                    entry.rootMessagePermalink,
                )
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C1234567/p1794936841942579",
                    entry.latestReply?.permalink,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `explicit unread divider marks its thread unread and confirms sibling thread read`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <nav><div class="sidebar-unread-badge">Unread</div></nav>
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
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
                              <div data-qa="message_content">Known READ root</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234567">Root author</button>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Known READ reply</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
                              <a data-ts="1794936841.942579" href="/archives/C1234567/p1794936841942579">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>

                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935682674949">
                              <span data-channel-id="C1234567">#channel-one</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794935682.674949"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Unread thread root</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234567">Root author</button>
                            </div>
                          </div>
                          <!-- Slack renders the unread divider between list rows. -->
                          <hr class="c-threads__unread-divider" aria-hidden="true">
                          <span class="c-threads__unread-label">Unread</span>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794935694.518399"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Known UNREAD reply</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
                              <a data-ts="1794935694.518399" href="/archives/C1234567/p1794935694518399">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935682.674949"></div>
                            </div>
                          </div>

                          <!-- Visible tail of the viewport: this thread has no matching composer boundary. -->
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935651840789">
                              <span data-channel-id="C1234567">#channel-one</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794935651.840789"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Partial thread root</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234567">Root author</button>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794935669.458449"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Visible partial reply</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
                              <a data-ts="1794935669.458449" href="/archives/C1234567/p1794935669458449">time</a>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(3, snapshot.entries.size)
                assertEquals("1794935736.924989", snapshot.entries[0].rootMessageTs)
                assertEquals("1794936841.942579", snapshot.entries[0].latestReply?.messageId)
                assertEquals(SlackUnreadState.READ, snapshot.entries[0].unreadState)
                assertEquals("1794935682.674949", snapshot.entries[1].rootMessageTs)
                assertEquals("1794935694.518399", snapshot.entries[1].latestReply?.messageId)
                assertEquals(SlackUnreadState.UNREAD, snapshot.entries[1].unreadState)
                assertEquals("1794935651.840789", snapshot.entries[2].rootMessageTs)
                assertEquals("1794935669.458449", snapshot.entries[2].latestReply?.messageId)
                assertEquals(SlackUnreadState.UNREAD, snapshot.entries[2].unreadState)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `every confirmed thread below the unread divider stays unread`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <nav><div class="sidebar-unread-badge">Unread</div></nav>
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <!-- Mirrors the new live capture: unread is the first visible thread. -->
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1795900433979959">
                              <span data-channel-id="C1234567">#thread-tests</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1795900433.979959"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Unread thread root</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1795900729.203999"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Unread thread reply before divider</div>
                            </div>
                          </div>
                          <!-- Slack renders the explicit divider between virtual-list rows. -->
                          <hr class="c-threads__unread-divider" aria-hidden="true">
                          <span class="c-threads__unread-label">Unread</span>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1795900733.318719"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Unread thread latest reply</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1795900433.979959"></div>
                            </div>
                          </div>

                          <!-- Every thread after the divider belongs to the unread section. -->
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C7654321/p1794935736924989">
                              <span data-channel-id="C7654321">#all-sphinx-lab</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794935736.924989"
                                 data-msg-channel-id="C7654321">
                              <div data-qa="message_content">Read thread root</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C7654321">
                              <div data-qa="message_content">Read thread latest reply</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C7654321"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(SlackUnreadState.UNKNOWN, snapshot.navigationUnreadState)
                assertEquals(2, snapshot.entries.size)

                val unreadFirst = snapshot.entries[0]
                assertEquals("1795900433.979959", unreadFirst.rootMessageTs)
                assertEquals("1795900733.318719", unreadFirst.latestReply?.messageId)
                assertEquals(SlackUnreadState.UNREAD, unreadFirst.unreadState)

                val readSecond = snapshot.entries[1]
                assertEquals("1794935736.924989", readSecond.rootMessageTs)
                assertEquals("1794936841.942579", readSecond.latestReply?.messageId)
                assertEquals(SlackUnreadState.UNREAD, readSecond.unreadState)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `typography and unrelated badges never promote unknown Threads state`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val styleVariants = listOf(
                    "font-weight: 700; color: rgb(255, 255, 255); background-color: rgb(29, 28, 29);",
                    "font-weight: 400; color: rgb(29, 28, 29); background-color: rgb(255, 255, 255);",
                )

                styleVariants.forEach { style ->
                    // Typography is intentionally varied to guard against treating
                    // bold/white styling as unread evidence without a validated signal.
                    page.setContent(
                        """
                            <nav role="tree" aria-label="Sidebar">
                              <div role="treeitem" aria-label="Notifications">
                                <span data-qa="badge">3</span>
                              </div>
                            </nav>
                            <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                            <div role="list">
                              <div role="listitem" data-qa="virtual-list-item">
                                <a href="/archives/C1234567/p1794935736924989" style="$style">
                                  <span data-channel-id="C1234567">#general</span>
                                </a>
                              </div>
                            </div>
                        """.trimIndent(),
                    )

                    val snapshot = assertNotNull(
                        SlackThreadsViewDomReader.capture(
                            page = page,
                            currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                            selectors = SlackThreadsDomSelectors(),
                        ),
                    )

                    assertEquals(SlackUnreadState.UNKNOWN, snapshot.navigationUnreadState)
                    assertEquals(1, snapshot.entries.size)
                    assertEquals(SlackUnreadState.UNKNOWN, snapshot.entries.single().unreadState)
                }
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `partial final thread without a matching composer boundary stays unknown without an unread divider`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936000.000001"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Visible partial reply</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(1, snapshot.entries.size)
                assertEquals(SlackUnreadState.UNKNOWN, snapshot.entries.single().unreadState)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `virtualized list with more items than rendered keeps no-divider state unknown`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list" aria-setsize="8">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(1, snapshot.entries.size)
                assertEquals(SlackUnreadState.UNKNOWN, snapshot.entries.single().unreadState)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader deduplicates repeated root headings in the visible virtualized list`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(1, snapshot.entries.size)
                assertEquals("C1234567", snapshot.entries.single().conversationId)
                assertEquals("1794935736.924989", snapshot.entries.single().rootMessageTs)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `conflicting duplicate root observations downgrade unread state to unknown`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <hr class="c-threads__unread-divider" aria-hidden="true">
                          <span class="c-threads__unread-label">Unread</span>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567" data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                val entry = assertNotNull(result.snapshot).entries.single()
                assertEquals("C1234567", entry.conversationId)
                assertEquals("1794935736.924989", entry.rootMessageTs)
                assertEquals(SlackUnreadState.UNKNOWN, entry.unreadState)
                assertEquals(2, result.rootIdentityCounts.single().observationCount)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `mismatched composer sentinel does not split the current thread group`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container" data-msg-ts="1794935736.924989"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Root message</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234567">Root author</button>
                              <a data-ts="1794935736.924989" href="/archives/C1234567/p1794935736924989">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="D1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="message_container" data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Latest reply</div>
                              <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
                              <a data-ts="1794936841.942579" href="/archives/C1234567/p1794936841942579">time</a>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <div data-qa="reply_container">
                              <div data-qa="message_input" data-channel-id="C1234567"
                                   data-thread-ts="1794935736.924989"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = assertNotNull(
                    SlackThreadsViewDomReader.capture(
                        page = page,
                        currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                        selectors = SlackThreadsDomSelectors(),
                    ),
                )

                assertEquals(1, snapshot.entries.size)
                assertEquals("1794936841.942579", snapshot.entries.single().latestReply?.messageId)
                assertEquals("Latest reply", snapshot.entries.single().latestReply?.text)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader ignores a hidden Threads view marker`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="display:none"></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val snapshot = SlackThreadsViewDomReader.capture(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertNull(snapshot)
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
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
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
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )

        try {
            assertNull(source.readThreadsViewNow("threads-read-trace"))
            assertEquals(
                SlackThreadsNavigationStatus.UNAVAILABLE,
                source.navigateToThreadsViewNow("threads-navigation-trace").status,
                "Explicit navigation must not create a browser profile or launch a new session",
            )
            assertTrue(
                diagnosticEvents.any {
                    it.traceId == "threads-read-trace" &&
                        it.component == "SLACK_PLAYWRIGHT" &&
                        it.operationName == "sphinx_threads_view" &&
                        it.stage == "THREADS_VIEW_READ_COMPLETED" &&
                        it.outcome == "UNAVAILABLE" &&
                        it.reasonCode == "BROWSER_NOT_RUNNING"
                },
                "A passive Threads read emits a source event with the connector trace ID",
            )
            assertTrue(
                diagnosticEvents.any {
                    it.traceId == "threads-navigation-trace" &&
                        it.component == "SLACK_PLAYWRIGHT" &&
                        it.operationName == "sphinx_navigate_threads_view" &&
                        it.stage == "THREADS_NAVIGATION_COMPLETED" &&
                        it.outcome == "UNAVAILABLE"
                },
                "Threads navigation emits a source event with the connector trace ID",
            )
            assertFalse(Files.exists(profileDirectory), "Passive reads/navigation must not create a browser profile")
        } finally {
            source.close()
        }
    }

    @Test
    fun `reader returns privacy-safe DOM shape when Threads list semantics are absent`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                    <!doctype html>
                    <html>
                      <body>
                        <main>
                          <div data-qa="outside-shell">Outside the Threads marker</div>
                          <div role="group" aria-label="Threads">
                            <section data-qa="threads-panel" data-testid="thread-cards">
                              <button data-qa="thread-card">
                                Private message body must not enter diagnostics
                              </button>
                            </section>
                          </div>
                        </main>
                      </body>
                    </html>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.THREADS_LIST_NOT_FOUND, result.status)
                assertEquals(0, result.visibleListCount)
                val shape = assertNotNull(result.visibleDomShape)
                assertEquals("div", shape.markerTagName)
                assertEquals("group", shape.markerRole)
                assertEquals(0, shape.visibleRoleCounts["list"] ?: 0)
                assertEquals(0, shape.visibleRoleCounts["listitem"] ?: 0)
                assertTrue(shape.visibleDataQaValues.contains("threads-panel"))
                assertTrue(shape.visibleDataQaValues.contains("thread-card"))
                assertTrue(shape.visibleDataTestIdValues.contains("thread-cards"))
                assertEquals(0, shape.visibleVirtualListItemCount)
                assertTrue(shape.markerVisibleDataQaValues.contains("threads-panel"))
                assertTrue(shape.markerVisibleDataQaValues.contains("thread-card"))
                assertFalse(shape.markerVisibleDataQaValues.contains("outside-shell"))
                assertEquals(0, shape.markerVisibleListCount)
                assertFalse(shape.visibleDataQaValues.any { it.contains("Private", ignoreCase = true) })
                assertFalse(shape.visibleDataTestIdValues.any { it.contains("Private", ignoreCase = true) })
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader explains why visible Slack rows do not prove root thread identity`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                    <!doctype html>
                    <html>
                      <body>
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Channel</span>
                            </a>
                            <div data-qa="message_container" data-msg-ts="1794935736.924989"></div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/thread/1794935736924989">
                              <span data-channel-id="C1234567">Channel</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">Link without channel identity</a>
                          </div>
                        </div>
                      </body>
                    </html>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.THREADS_LIST_NOT_FOUND, result.status)
                assertEquals(0, result.validRootIdentityCount)
                val diagnostics = assertNotNull(result.rootIdentityDiagnostics)
                assertEquals(3, diagnostics.inspectedRows)
                assertEquals(
                    mapOf(
                        "ARCHIVE_LINK_UNPARSEABLE" to 1,
                        "ROW_HAS_MESSAGE_CONTAINER" to 1,
                        "ROW_HAS_NO_CHANNEL_ID" to 1,
                    ),
                    diagnostics.reasonCounts,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader ignores a hidden duplicate active view marker`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="display:none"></div>
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">#general</span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.AVAILABLE, result.status)
                assertEquals(2, result.viewMarkerCount)
                assertEquals(1, result.visibleViewMarkerCount)
                assertEquals(1, result.visibleListCount)
                assertEquals(1, result.matchingListCount)
                assertEquals(1, result.visibleThreadRowCount)
                assertEquals(1, result.snapshot?.entries?.size)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `sidebar Threads navigation marker is not mistaken for the open view`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <nav aria-label="Workspace navigation">
                          <div role="tree">
                            <div role="group" aria-label="Threads"><span>Threads</span></div>
                          </div>
                        </nav>
                        <main>
                          <div role="list">
                            <div role="listitem" data-qa="virtual-list-item">
                              <a href="/archives/C1234567/p1794935736924989">
                                <span data-channel-id="C1234567">#general</span>
                              </a>
                            </div>
                          </div>
                        </main>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.VIEW_MARKER_ONLY_IN_NAVIGATION, result.status)
                assertEquals(1, result.viewMarkerCount)
                assertEquals(1, result.visibleViewMarkerCount)
                assertEquals(1, result.navigationViewMarkerCount)
                assertEquals(0, result.visibleContentViewMarkerCount)
                assertNull(result.snapshot)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader accepts an explicitly active Threads sidebar item`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <nav aria-label="Workspace navigation">
                          <div role="tree">
                            <div role="group" aria-label="Threads" aria-current="page">
                              <span>Threads</span>
                            </div>
                          </div>
                        </nav>
                        <main>
                          <div role="list">
                            <div role="listitem" data-qa="virtual-list-item">
                              <a href="/archives/C1234567/p1794935736924989">
                                <span data-channel-id="C1234567">#general</span>
                              </a>
                            </div>
                          </div>
                        </main>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.AVAILABLE, result.status)
                assertEquals(1, result.navigationViewMarkerCount)
                assertEquals(1, result.activeNavigationViewMarkerCount)
                assertEquals(0, result.visibleContentViewMarkerCount)
                assertEquals(1, result.snapshot?.entries?.size)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader falls back to semantic listitem when Slack omits the virtual list data qa`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <main>
                          <div role="list">
                            <div role="listitem">
                              <a href="/archives/C1234567/p1794935736924989">
                                <span data-channel-id="C1234567">#general</span>
                              </a>
                            </div>
                          </div>
                        </main>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.AVAILABLE, result.status)
                assertEquals(0, result.configuredListItemCount)
                assertEquals(1, result.semanticListItemCount)
                assertEquals(1, result.archiveLinkCount)
                assertEquals(1, result.channelIdNodeCount)
                assertEquals(1, result.validRootIdentityCount)
                assertEquals(true, result.usedSemanticListItems)
                assertEquals(1, result.snapshot?.entries?.size)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reader returns null when the global Threads view is not open`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent("<main><h1>Channel</h1></main>")

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.VIEW_MARKER_NOT_FOUND, result.status)
                assertEquals(0, result.viewMarkerCount)
                assertEquals(0, result.visibleViewMarkerCount)
                assertNull(result.snapshot)
            } finally {
                browser.close()
            }
        }
    }


    @Test
    fun `source reads global Threads from the active mock Playwright page without advancing watcher cursor`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-source-e2e")
        val fixture = temporaryDirectory.resolve("global-threads.html")
        Files.writeString(fixture, sourceFixtureHtml())
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val selectors = SlackDomSelectors(
            conversationItems = "[data-sphinx='conversation']",
            conversationIdAttribute = "data-conversation-id",
            conversationKindAttribute = "data-conversation-kind",
            conversationTitle = "[data-sphinx='conversation-title']",
            messageContainers = "[data-sphinx='message']",
            messageIdAttribute = "data-message-id",
            messageConversationIdAttribute = "data-conversation-id",
            messageText = "[data-sphinx='message-text']",
            senderName = "[data-sphinx='message-sender']",
            senderIdSelector = "[data-sphinx='message-sender']",
            senderIdAttribute = "data-user-id",
            timestampSelector = "time[data-ts]",
            timestampAttribute = "data-ts",
            mentionTargetSelector = "[data-member-id]",
            mentionTargetAttribute = "data-member-id",
            conversationReadStateAttribute = "data-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
        )
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                cursorFile = cursorFile,
                selectors = selectors,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                headless = true,
            ),
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
            currentUserId = "U1234567",
            // This fixture covers read-only Threads behavior; sending is not under test.
            sendMessagesEnabled = false,
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )
        var intakeCallbacks = 0
        try {
            source.refreshNow { intakeCallbacks++ }
            val cursorBeforeRead = Files.readString(cursorFile)
            val snapshot = assertNotNull(connector.readGlobalThreadsViewNow())
            val navigation = connector.navigateGlobalThreadsViewNow()
            val cursorAfterRead = Files.readString(cursorFile)

            assertEquals(cursorBeforeRead, cursorAfterRead, "Passive Threads reads/navigation must not advance the watcher cursor")
            assertEquals(1, intakeCallbacks, "Only the baseline watcher scan may invoke the callback")
            assertEquals(SlackThreadsNavigationStatus.ALREADY_OPEN, navigation?.status)
            assertEquals(1, snapshot.entries.size)
            assertEquals("C1234567", snapshot.entries.single().conversationId)
            assertEquals("1794936841.942579", snapshot.entries.single().latestReply?.messageId)
            assertEquals("Latest reply", snapshot.entries.single().latestReply?.text)
            // No Unread divider on a complete root/message/composer group means READ.
            assertEquals(SlackUnreadState.READ, snapshot.entries.single().unreadState)

            val connectorRead = diagnosticEvents.single {
                it.component == "SLACK_CONNECTOR" && it.operationName == "sphinx_threads_view"
            }
            val sourceRead = diagnosticEvents.single {
                it.component == "SLACK_PLAYWRIGHT" &&
                    it.operationName == "sphinx_threads_view" &&
                    it.stage == "THREADS_VIEW_READ_COMPLETED"
            }
            val connectorNavigation = diagnosticEvents.single {
                it.component == "SLACK_CONNECTOR" && it.operationName == "sphinx_navigate_threads_view"
            }
            val sourceNavigation = diagnosticEvents.single {
                it.component == "SLACK_PLAYWRIGHT" &&
                    it.operationName == "sphinx_navigate_threads_view" &&
                    it.stage == "THREADS_NAVIGATION_COMPLETED"
            }
            assertEquals(connectorRead.traceId, sourceRead.traceId, "Connector and Playwright read must share one trace")
            assertEquals(
                connectorNavigation.traceId,
                sourceNavigation.traceId,
                "Connector and Playwright navigation must share one trace",
            )
        } finally {
            source.close()
        }
    }

    @Test
    fun `Threads source and connector record FAILED with the same trace when DOM capture throws`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-source-failure-test")
        val fixture = temporaryDirectory.resolve("threads-failure.html")
        Files.writeString(fixture, navigationFixtureHtml())
        val events = mutableListOf<SlackDiagnosticEvent>()
        val selectors = navigationTestSelectors().copy(
            threads = SlackThreadsDomSelectors(viewContainer = "["),
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                selectors = selectors,
                mockFixturePath = fixture,
                headless = true,
            ),
            diagnostics = SlackDiagnosticLogger { events += it },
        )
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
            currentUserId = "U1234567",
            // This fixture covers failed read-only Threads operations; sending is not under test.
            sendMessagesEnabled = false,
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        try {
            source.refreshNow { }
            assertFailsWith<Exception> { connector.readGlobalThreadsViewNow() }
            assertFailsWith<Exception> { connector.navigateGlobalThreadsViewNow() }

            for (operation in listOf("sphinx_threads_view", "sphinx_navigate_threads_view")) {
                val sourceFailure = events.single {
                    it.component == "SLACK_PLAYWRIGHT" &&
                        it.operationName == operation &&
                        it.outcome == "FAILED"
                }
                val connectorFailure = events.single {
                    it.component == "SLACK_CONNECTOR" &&
                        it.operationName == operation &&
                        it.outcome == "FAILED"
                }
                assertEquals(
                    sourceFailure.traceId,
                    connectorFailure.traceId,
                    "Source and connector failure diagnostics must share the $operation trace",
                )
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun `source reports AlreadyOpen without clicking when the global Threads view is already visible`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-already-open-test")
        val fixture = temporaryDirectory.resolve("threads-already-open.html")
        val html = navigationFixtureHtml()
            .replace(
                "<div id=\"main\"></div>",
                """
                <div id="main">
                  <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                  <div role="list">
                    <div role="listitem" data-qa="virtual-list-item">
                      <a href="/archives/C1234567/p1794935736924989">
                        <span data-channel-id="C1234567">#general</span>
                      </a>
                    </div>
                  </div>
                </div>
                """.trimIndent(),
            )
            .replace(
                "document.querySelector(\"#main\").innerHTML =",
                "document.querySelector(\"#main\").remove(); document.querySelector(\"#main\").innerHTML =",
            )
        Files.writeString(fixture, html)
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                cursorFile = cursorFile,
                selectors = navigationTestSelectors(),
                mockFixturePath = fixture,
                headless = true,
            ),
        )
        try {
            source.refreshNow { }
            val cursorBeforeNavigation = Files.readString(cursorFile)

            val result = source.navigateToThreadsViewNow()

            assertEquals(SlackThreadsNavigationStatus.ALREADY_OPEN, result.status)
            assertEquals("/client/T1234567", result.routePath)
            assertEquals(cursorBeforeNavigation, Files.readString(cursorFile))
            assertEquals(1, assertNotNull(source.readThreadsViewNow()).entries.size)
        } finally {
            source.close()
        }
    }

    @Test
    fun `source blocks global Threads navigation unless leave-unseen preference is confirmed`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-navigation-policy-test")
        val fixture = temporaryDirectory.resolve("navigation-policy.html")
        Files.writeString(fixture, navigationFixtureHtml())
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                cursorFile = cursorFile,
                selectors = navigationTestSelectors(),
                mockFixturePath = fixture,
                headless = true,
            ),
        )
        try {
            source.refreshNow { }
            val cursorBeforeNavigation = Files.readString(cursorFile)

            val result = source.navigateToThreadsViewNow()

            assertEquals(SlackThreadsNavigationStatus.BLOCKED_BY_READ_POLICY, result.status)
            assertEquals(1, result.candidateCount)
            assertEquals(cursorBeforeNavigation, Files.readString(cursorFile))
            assertNull(
                source.readThreadsViewNow(),
                "The Threads view must remain closed when navigation is blocked by the read-state policy",
            )
        } finally {
            source.close()
        }
    }

    @Test
    fun `source navigates only from an exact top level sidebar label and verifies Threads in workspace`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-navigation-test")
        val fixture = temporaryDirectory.resolve("navigation-workspace.html")
        Files.writeString(fixture, navigationFixtureHtml())
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val selectors = SlackDomSelectors(
            conversationItems = "[data-sphinx='conversation']",
            conversationIdAttribute = "data-conversation-id",
            conversationKindAttribute = "data-conversation-kind",
            conversationTitle = "[data-sphinx='conversation-title']",
            messageContainers = "[data-sphinx='message']",
            messageIdAttribute = "data-message-id",
            messageConversationIdAttribute = "data-conversation-id",
            messageText = "[data-sphinx='message-text']",
            senderName = "[data-sphinx='message-sender']",
            senderIdSelector = "[data-sphinx='message-sender']",
            senderIdAttribute = "data-user-id",
            timestampSelector = "time[data-ts]",
            timestampAttribute = "data-ts",
            mentionTargetSelector = "[data-member-id]",
            mentionTargetAttribute = "data-member-id",
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                cursorFile = cursorFile,
                selectors = selectors,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                mockFixturePath = fixture,
                headless = true,
            ),
        )
        try {
            source.refreshNow { }
            val cursorBeforeNavigation = Files.readString(cursorFile)

            val result = source.navigateToThreadsViewNow()

            assertEquals(SlackThreadsNavigationStatus.NAVIGATED, result.status)
            assertEquals(setOf("aria-label", "visible-text"), result.matchedSignals)
            assertEquals("/client/T1234567", result.routePath)
            assertEquals(
                cursorBeforeNavigation,
                Files.readString(cursorFile),
                "Navigating to Threads must not change the message watcher cursor",
            )
            val snapshot = assertNotNull(source.readThreadsViewNow())
            assertEquals(1, snapshot.entries.size)
            assertEquals("C1234567", snapshot.entries.single().conversationId)
        } finally {
            source.close()
        }
    }

    @Test
    fun `source refuses Threads content after a mock sidebar click switches workspace`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-navigation-wrong-workspace-test")
        val fixture = temporaryDirectory.resolve("wrong-workspace.html")
        Files.writeString(fixture, navigationFixtureHtml(workspaceAfterClick = "T7654321"))
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val selectors = navigationTestSelectors()
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                cursorFile = cursorFile,
                selectors = selectors,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                mockFixturePath = fixture,
                headless = true,
            ),
        )
        try {
            source.refreshNow { }
            val cursorBeforeNavigation = Files.readString(cursorFile)

            val result = source.navigateToThreadsViewNow()

            assertEquals(SlackThreadsNavigationStatus.WRONG_WORKSPACE, result.status)
            assertEquals(cursorBeforeNavigation, Files.readString(cursorFile))
        } finally {
            source.close()
        }
    }

    @Test
    fun `source does not report navigation when exact label click fails to show Threads view`() = runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-threads-navigation-no-view-test")
        val fixture = temporaryDirectory.resolve("no-threads-view.html")
        Files.writeString(fixture, navigationFixtureHtml(showThreadsView = false))
        val selectors = navigationTestSelectors()
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T1234567",
                workspaceId = "T1234567",
                currentUserId = "U1234567",
                profileDirectory = temporaryDirectory.resolve("profile"),
                selectors = selectors,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                mockFixturePath = fixture,
                navigationTimeoutMillis = 250.0,
                headless = true,
            ),
        )
        try {
            source.refreshNow { }

            val result = source.navigateToThreadsViewNow()

            assertEquals(SlackThreadsNavigationStatus.VIEW_NOT_CONFIRMED, result.status)
        } finally {
            source.close()
        }
    }

    private fun navigationTestSelectors() = SlackDomSelectors(
        conversationItems = "[data-sphinx='conversation']",
        conversationIdAttribute = "data-conversation-id",
        conversationKindAttribute = "data-conversation-kind",
        conversationTitle = "[data-sphinx='conversation-title']",
        messageContainers = "[data-sphinx='message']",
        messageIdAttribute = "data-message-id",
        messageConversationIdAttribute = "data-conversation-id",
        messageText = "[data-sphinx='message-text']",
        senderName = "[data-sphinx='message-sender']",
        senderIdSelector = "[data-sphinx='message-sender']",
        senderIdAttribute = "data-user-id",
        timestampSelector = "time[data-ts]",
        timestampAttribute = "data-ts",
        mentionTargetSelector = "[data-member-id]",
        mentionTargetAttribute = "data-member-id",
    )

    private fun navigationFixtureHtml(
        workspaceAfterClick: String? = null,
        showThreadsView: Boolean = true,
    ) = """
        <!doctype html>
        <html>
          <body>
            <nav>
              <button data-sphinx="conversation"
                      data-conversation-id="C1234567"
                      data-conversation-kind="channel"
                      href="#/client/T1234567/C1234567">#general</button>
              <div role="tree" aria-label="Sidebar">
                <div role="treeitem" aria-level="1" aria-label="Threads">Threads</div>
                <div role="treeitem" aria-level="2" aria-label="Threads mentions">Threads mentions</div>
              </div>
            </nav>
            <h2 data-sphinx="conversation-title">#general</h2>
            <div data-sphinx="message"
                 data-message-id="1794935736.924989"
                 data-conversation-id="C1234567">
              <div data-sphinx="message-text">Root message</div>
              <button data-sphinx="message-sender" data-user-id="U1234567">Root author</button>
              <time data-ts="1794935736.924989"></time>
            </div>
            <div id="main"></div>
            <script>
              document.querySelector("[role='treeitem'][aria-label='Threads']").addEventListener("click", function () {
                ${if (showThreadsView) """
                document.querySelector("#main").innerHTML =
                  '<div role="group" aria-label="Threads"><h1>Threads</h1></div>' +
                  '<div role="list"><div role="listitem" data-qa="virtual-list-item">' +
                  '<a href="/archives/C1234567/p1794935736924989">' +
                  '<span data-channel-id="C1234567">#general</span></a></div></div>';
                """ else ""}
                ${workspaceAfterClick?.let { "location.hash='/client/$it';" }.orEmpty()}
              });
            </script>
          </body>
        </html>
    """.trimIndent()

    private fun sourceFixtureHtml() = """
        <!doctype html>
        <html>
          <body>
            <nav>
              <button data-sphinx="conversation"
                      data-conversation-id="C1234567"
                      data-conversation-kind="channel"
                      data-read-state="read"
                      onclick="location.hash='/client/T1234567/C1234567'">#general</button>
            </nav>
            <h2 data-sphinx="conversation-title">#general</h2>
            <div data-sphinx="message"
                 data-message-id="1794935736.924989"
                 data-conversation-id="C1234567">
              <div data-sphinx="message-text">Root message</div>
              <button data-sphinx="message-sender" data-user-id="U1234567">Root author</button>
              <time data-ts="1794935736.924989" datetime="1794935736.924989"></time>
            </div>
            <div role="group" aria-label="Threads"><h1>Threads</h1></div>
            <div role="list" aria-setsize="4">
              <div role="listitem" data-qa="virtual-list-item">
                <a href="/archives/C1234567/p1794935736924989">
                  <span data-channel-id="C1234567">#general</span>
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
                     data-msg-ts="1794936841.942579"
                     data-msg-channel-id="C1234567">
                  <div data-qa="message_content">Latest reply</div>
                  <button data-qa="message_sender_name" data-message-sender="U1234568">Reply author</button>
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
            </div>
          </body>
        </html>
    """.trimIndent()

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

// ==== Regression tests for REQ-SLACK-002: global Threads view on app.slack.com ====

class PlaywrightSlackThreadsViewDomReaderGlobalAppHostTest {
    @Test
    fun `global Threads list on the shared app host with absolute workspace subdomain links succeeds`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    javaClass.getResource("/slack/fixtures/sphinx-lab-global-threads-app-host.html")!!
                        .openStream().bufferedReader().use { it.readText() }
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://app.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                    configuredWorkspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
                )

                assertEquals(SlackThreadsViewReadStatus.AVAILABLE, result.status)
                assertEquals(2, result.validRootIdentityCount)
                assertEquals(9, result.semanticListItemCount)
                assertEquals(9, result.configuredListItemCount)
                assertEquals(
                    mapOf(
                        "ROW_HAS_MESSAGE_CONTAINER" to 4,
                        "ROW_HAS_NO_ARCHIVE_LINK" to 1,
                        "ROW_HAS_REPLY_COMPOSER" to 2,
                        "VALID_ROOT_IDENTITY" to 2,
                    ),
                    result.rootIdentityDiagnostics?.reasonCounts,
                )

                val snapshot = assertNotNull(result.snapshot)
                assertEquals(2, snapshot.entries.size)

                // First root-heading row (row1), followed by two message rows
                // and its matching composer sentinel (row4).
                val first = snapshot.entries[0]
                assertEquals("C0CK3QVB8AC", first.conversationId)
                assertEquals("1794935736.924989", first.rootMessageTs)
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935736924989",
                    first.rootMessagePermalink,
                )
                val firstReply = assertNotNull(first.latestReply)
                assertTrue(!firstReply.messageId.isNullOrBlank())
                assertTrue(!firstReply.senderId.isNullOrBlank())
                assertEquals("", firstReply.text)
                assertEquals(SlackUnreadState.UNREAD, first.unreadState)

                // Second root-heading row (row5), its message rows and composer
                // sentinel (row8) form a separate thread group.
                val second = snapshot.entries[1]
                assertEquals("C0CK3QVB8AC", second.conversationId)
                assertEquals(SlackUnreadState.UNREAD, second.unreadState)
                assertEquals("1794935682.674949", second.rootMessageTs)
                assertEquals(
                    "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
                    second.rootMessagePermalink,
                )
                val secondReply = assertNotNull(second.latestReply)
                assertTrue(!secondReply.messageId.isNullOrBlank())
                assertTrue(!secondReply.senderId.isNullOrBlank())
                assertEquals("", secondReply.text)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `global Threads page is recognized from its visible heading without normalized aria group marker`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                    <nav>
                      <div role="tree">
                        <div role="treeitem" aria-label="Threads">Threads</div>
                      </div>
                    </nav>
                    <main>
                      <header><h1>Threads</h1></header>
                      <div role="list">
                        <div role="listitem" data-qa="virtual-list-item">
                          <a href="https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949">
                            <span data-channel-id="C0CK3QVB8AC">#all-sphinx-lab</span>
                          </a>
                        </div>
                        <div role="listitem" data-qa="virtual-list-item">
                          <div data-qa="message_container"
                               data-msg-ts="1794935683.674949"
                               data-msg-channel-id="C0CK3QVB8AC">
                            <div data-qa="message_content"></div>
                            <button data-qa="message_sender_name" data-message-sender="U0CJD7XMS12"></button>
                            <a data-ts="1794935683.674949"
                               href="https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935683674949"></a>
                          </div>
                        </div>
                        <div role="listitem" data-qa="virtual-list-item">
                          <div data-qa="reply_container">
                            <div data-qa="message_input"
                                 data-channel-id="C0CK3QVB8AC"
                                 data-thread-ts="1794935682.674949"></div>
                          </div>
                        </div>
                      </div>
                    </main>
                    <aside><h2>Thread</h2></aside>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                    selectors = SlackThreadsDomSelectors(),
                    configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
                )

                assertEquals(SlackThreadsViewReadStatus.AVAILABLE, result.status)
                assertEquals(1, result.validRootIdentityCount)
                assertEquals("1794935682.674949", result.snapshot?.entries?.single()?.rootMessageTs)
                assertEquals(1, result.rootIdentityCounts.single().observationCount)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `global Threads list on the shared app host rejects CID mismatch in archive link`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                // Inline HTML with a root-heading row that has a CID mismatch
                page.setContent(
                    """
                        <div role="group" aria-label="Threads"><h1>Threads</h1></div>
                        <div role="list">
                          <div role="listitem" data-qa="virtual-list-item">
                            <a href="/archives/C99999999/p1794935736924989">
                              <span data-channel-id="C1234567">Channel</span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val result = SlackThreadsViewDomReader.inspect(
                    page = page,
                    currentPageUrl = "https://app.slack.com/client/T1234567",
                    selectors = SlackThreadsDomSelectors(),
                )

                assertEquals(SlackThreadsViewReadStatus.THREADS_LIST_NOT_FOUND, result.status)
                assertEquals(0, result.validRootIdentityCount)

                val diagnostics = assertNotNull(result.rootIdentityDiagnostics)
                assertEquals(
                    mapOf("ARCHIVE_LINK_CHANNEL_ID_MISMATCH" to 1),
                    diagnostics.reasonCounts,
                )
            } finally {
                browser.close()
            }
        }
    }
}
