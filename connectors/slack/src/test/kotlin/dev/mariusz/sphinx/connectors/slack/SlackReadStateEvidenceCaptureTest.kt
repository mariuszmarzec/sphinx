package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackReadStateEvidenceCaptureTest {
    @Test
    fun `capture groups visible Slack messages with content metadata while keeping structural identifiers sanitized`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <!-- Dedicated root-heading row: permalink ID matches data-channel-id. -->
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="/archives/C1234567/p1794935736924989"
                               aria-label="Unread cat thread with private title">
                              <span data-channel-id="C1234567">Private cat title</span>
                            </a>
                          </div>
                          <!-- Message content is in its own row, as in the captured Threads DOM. -->
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794935736.924989"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">
                                <span data-qa="message_sender">Private sender name</span>
                                <button data-qa="message_sender_name" data-message-sender="U123">Private sender name</button>
                                <time data-qa="message_timestamp" datetime="2026-12-04T10:00:00Z">Today at 10:00 AM</time>
                                <a data-ts="1794935736.924989" href="/archives/C1234567/p1794935736924989">Today at 10:00 AM</a>
                                <div>
                                  Private message body <a href="https://example.com/issues/WAG-123">WAG-123</a>
                                </div>
                                <div data-qa="file_name">spec.pdf</div>
                                <button aria-label="1 reaction, react with thumbs up emoji">
                                  <span data-qa="emoji">👍</span> 2
                                </button>
                              </div>
                              <div data-qa="PrivateSenderName"
                                   data-testid="ConfidentialProjectAlpha"
                                   class="PrivatePersonName"
                                   role="PrivateRole">Additional private value</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page,
                    "https://sphinx-lab.slack.com/client/T1234567",
                )
                assertEquals(1, capture.threadsMarkerCount)
                assertEquals(1, capture.candidateListCount)
                assertEquals(2, capture.rows.size)

                val rootRow = capture.rows.first().jsonObject
                assertEquals(1, rootRow["visibleIndex"]?.jsonPrimitive?.content?.toInt())
                assertEquals(0, rootRow["messageContainerCount"]?.jsonPrimitive?.content?.toInt())
                assertEquals(1, rootRow["archiveLinkCount"]?.jsonPrimitive?.content?.toInt())
                assertEquals("true", rootRow["threadRootHeading"]?.jsonPrimitive?.content)

                val messageRow = capture.rows.last().jsonObject
                assertEquals(1, messageRow["messageContainerCount"]?.jsonPrimitive?.content?.toInt())
                // The raw row diagnostic still counts the timestamp permalink,
                // even though extractMessage excludes that UI link from message.links.
                assertEquals(1, messageRow["archiveLinkCount"]?.jsonPrimitive?.content?.toInt())
                assertEquals("false", messageRow["threadRootHeading"]?.jsonPrimitive?.content)
                assertEquals(
                    listOf(0),
                    SlackReadStateEvidenceCapture.visibleThreadRootRowIndexes(capture.rows),
                )

                val thread = capture.threads.single().jsonObject
                assertEquals(1, thread["rootVisibleRowIndex"]?.jsonPrimitive?.content?.toInt())
                assertEquals("Private cat title", thread["headingText"]?.jsonPrimitive?.content)
                assertEquals(1, thread["messages"]?.jsonArray?.size)
                val message = thread["messages"]!!.jsonArray.single().jsonObject
                assertEquals("Private sender name", message["sender"]?.jsonPrimitive?.content)
                assertEquals("1794935736.924989", message["timestamp"]?.jsonPrimitive?.content)
                assertEquals("C1234567", message["channelId"]?.jsonPrimitive?.content)
                assertEquals("Today at 10:00 AM", message["timestampText"]?.jsonPrimitive?.content)
                assertEquals("Private message body WAG-123", message["text"]?.jsonPrimitive?.content)
                val messageBody = message["text"]?.jsonPrimitive?.content.orEmpty()
                assertFalse(messageBody.contains("Private sender name"))
                assertFalse(messageBody.contains("Today at 10:00 AM"))
                assertFalse(messageBody.contains("spec.pdf"))
                assertFalse(messageBody.contains("👍"))
                assertEquals(
                    "https://example.com/issues/WAG-123",
                    message["links"]?.jsonArray?.single()?.jsonObject?.get("url")?.jsonPrimitive?.content,
                )
                assertEquals(
                    "spec.pdf",
                    message["attachmentNames"]?.jsonArray?.single()?.jsonPrimitive?.content,
                )
                assertEquals(
                    "👍 2",
                    message["reactions"]?.jsonArray?.single()?.jsonObject?.get("text")?.jsonPrimitive?.content,
                )
                assertEquals(
                    1,
                    capture.diagnostics["visibleMessageCount"]?.toString()?.toInt(),
                )

                // Content is intentionally exported in the thread payload, while arbitrary
                // raw DOM attributes/classes/roles remain excluded from structural evidence.
                val serializedRows = capture.rows.toString()
                assertTrue(serializedRows.contains("contains-unread"))
                assertFalse(serializedRows.contains("Private cat title"))
                assertFalse(serializedRows.contains("Private message body"))
                assertFalse(serializedRows.contains("Private sender name"))
                assertFalse(serializedRows.contains("PrivateSenderName"))
                assertFalse(serializedRows.contains("ConfidentialProjectAlpha"))
                assertFalse(serializedRows.contains("PrivatePersonName"))
                assertFalse(serializedRows.contains("PrivateRole"))
                assertFalse(serializedRows.contains("Additional private value"))
                assertFalse(serializedRows.contains("C1234567"))
                assertFalse(serializedRows.contains("1794935736.924989"))
                assertFalse(serializedRows.contains("/archives/"))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture keeps messages grouped under the correct visible thread heading`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">First thread</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794935736.924989">
                              <button data-qa="message_sender_name">Alice</button>
                              <time data-qa="message_timestamp">Nov 17th at 6:15 PM</time>
                              <div data-qa="message_content">First thread message</div>
                              <div data-qa="file_name">obraz.png</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794936840.000001">
                              <button data-qa="message_sender_name">Sphinx Tester</button>
                              <time data-qa="message_timestamp">Nov 17th at 6:34 PM</time>
                              <div data-qa="message_content">First thread reply</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="/archives/C7654321/p1794936841942579">
                              <span data-channel-id="C7654321">Second thread</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794936841.942579">
                              <button data-qa="message_sender_name">Bob</button>
                              <time data-qa="message_timestamp">Nov 17th at 6:14 PM</time>
                              <div data-qa="message_content">Second thread message</div>
                            </div>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794936842.000001">
                              <button data-qa="message_sender_name">Sphinx Tester</button>
                              <time data-qa="message_timestamp">Nov 17th at 6:14 PM</time>
                              <div data-qa="message_content">Second thread reply</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page,
                    "https://sphinx-lab.slack.com/client/T1234567",
                )

                assertEquals(2, capture.threads.size)
                val first = capture.threads[0].jsonObject
                val second = capture.threads[1].jsonObject
                assertEquals("First thread", first["headingText"]?.jsonPrimitive?.content)
                assertEquals("Second thread", second["headingText"]?.jsonPrimitive?.content)
                assertEquals(
                    "First thread\n  Alice · Nov 17th at 6:15 PM: First thread message [obraz.png]\n  Sphinx Tester · Nov 17th at 6:34 PM: First thread reply",
                    SlackReadStateEvidenceCapture.threadPromptContext(first),
                )
                assertEquals(
                    "Second thread\n  Bob · Nov 17th at 6:14 PM: Second thread message\n  Sphinx Tester · Nov 17th at 6:14 PM: Second thread reply",
                    SlackReadStateEvidenceCapture.threadPromptContext(second),
                )
                assertEquals(
                    "First thread message",
                    first["messages"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("text")?.jsonPrimitive?.content,
                )
                assertEquals(
                    "Second thread message",
                    second["messages"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("text")?.jsonPrimitive?.content,
                )
                assertEquals(
                    "Alice",
                    first["messages"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("sender")?.jsonPrimitive?.content,
                )
                assertEquals(
                    "Bob",
                    second["messages"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("sender")?.jsonPrimitive?.content,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture recognizes absolute canonical Slack archive links and rejects foreign workspace hosts`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="https://app.slack.com/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <div data-qa="message_container" data-msg-ts="1794935736.924989">
                              <div data-qa="message_content">Private message body</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page,
                    "https://sphinx-lab.slack.com/client/T1234567",
                )
                assertEquals(1, capture.candidateListCount)
                assertEquals(2, capture.rows.size)
                assertEquals(
                    1,
                    capture.diagnostics["rootHeadingCandidateCount"]?.toString()?.toInt(),
                )
                assertEquals(
                    1,
                    capture.diagnostics["visibleListCount"]?.toString()?.toInt(),
                )

                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="https://another-workspace.slack.com/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                val error = assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(
                        page,
                        "https://sphinx-lab.slack.com/client/T1234567",
                    )
                }
                assertTrue(error.message.orEmpty().contains("rootHeadingRows=0"))

                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:40px">
                            <a href="https://sphinx-lab.slack.com/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                val vanityHostCapture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page = page,
                    workspacePageUrl = "https://app.slack.com/client/T1234567",
                    configuredWorkspaceUrl = "https://sphinx-lab.slack.com",
                )
                assertEquals(1, vanityHostCapture.candidateListCount)
                assertEquals(1, vanityHostCapture.rows.size)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture identifies a rendered Threads list when its root heading is outside the viewport`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setViewportSize(1280, 800)
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="position:relative;width:500px;height:60px">
                          <div role="listitem" data-qa="virtual-list-item"
                               style="position:absolute;top:1200px;left:0;width:400px;height:40px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item"
                               style="position:absolute;top:0;left:0;width:400px;height:40px">
                            <div data-qa="message_container" data-msg-ts="1794935736.924989"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Private message</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page = page,
                    workspacePageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                )

                assertEquals(1, capture.candidateListCount)
                assertEquals(1, capture.rows.size)
                assertEquals(
                    1,
                    capture.diagnostics["rootHeadingCandidateCount"]?.toString()?.toInt(),
                )
                assertEquals(
                    0,
                    capture.diagnostics["visibleRootHeadingCandidateCount"]?.toString()?.toInt(),
                )
                assertEquals(
                    2,
                    capture.diagnostics["renderedListItemCount"]?.toString()?.toInt(),
                )
                assertEquals(
                    1,
                    capture.diagnostics["visibleListItemCount"]?.toString()?.toInt(),
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture exports explicit unread marker matches as booleans and ignores sidebar badges`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <nav>
                          <span class="p-unread-badge"
                                style="display:inline-block;width:20px;height:20px">Unread</span>
                        </nav>
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="width:500px;height:150px">
                          <div role="listitem" data-qa="virtual-list-item"
                               style="width:400px;height:40px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                          <hr class="c-threads__unread-divider"
                              style="width:400px;height:2px"/>
                          <div role="listitem" data-qa="virtual-list-item"
                               style="width:400px;height:40px">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Private message text</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page = page,
                    workspacePageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                )

                assertEquals(
                    true,
                    capture.diagnostics["explicitUnreadMarkerInSelectedList"]?.toString()?.toBoolean(),
                )
                assertEquals(
                    1,
                    capture.diagnostics["unreadMarkerRowCount"]?.toString()?.toInt(),
                )
                assertEquals(
                    "false",
                    capture.rows[0].jsonObject["unreadMarkerDetected"]?.toString(),
                )
                assertEquals(
                    "true",
                    capture.rows[1].jsonObject["unreadMarkerDetected"]?.toString(),
                )

                val serialized = capture.rows.toString() + capture.diagnostics.toString()
                assertFalse(serialized.contains("c-threads__unread-divider"))
                assertFalse(serialized.contains("p-unread-badge"))
                assertFalse(serialized.contains("Private thread title"))
                assertFalse(serialized.contains("Private message text"))

                page.setContent(
                    """
                        <nav>
                          <span class="p-unread-badge"
                                style="display:inline-block;width:20px;height:20px">Unread</span>
                        </nav>
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="width:500px;height:150px">
                          <div role="listitem" data-qa="virtual-list-item"
                               style="width:400px;height:40px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567">Private thread title</span>
                            </a>
                          </div>
                          <div role="listitem" data-qa="virtual-list-item"
                               style="width:400px;height:40px">
                            <div data-qa="message_container"
                                 data-msg-ts="1794936841.942579"
                                 data-msg-channel-id="C1234567">
                              <div data-qa="message_content">Private message text</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                val sidebarOnly = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page = page,
                    workspacePageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                )
                assertEquals(
                    "false",
                    sidebarOnly.diagnostics["explicitUnreadMarkerInSelectedList"]?.toString(),
                )
                assertTrue(sidebarOnly.rows.none {
                    it.jsonObject["unreadMarkerDetected"]?.toString() == "true"
                })
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture waits for the Threads list to finish rendering after operator confirmation`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <script>
                          setTimeout(() => {
                            const list = document.createElement('div');
                            list.setAttribute('role', 'list');
                            list.innerHTML =
                              '<div role="listitem" data-qa="virtual-list-item" style="min-height:40px">' +
                              '<a href="https://app.slack.com/archives/C1234567/p1794935736924989">' +
                              '<span data-channel-id="C1234567">Thread title</span></a></div>';
                            document.body.appendChild(list);
                          }, 200);
                        </script>
                    """.trimIndent(),
                )

                val capture = SlackReadStateEvidenceCapture.captureVisibleThreads(
                    page = page,
                    workspacePageUrl = "https://sphinx-lab.slack.com/client/T1234567",
                    waitTimeoutMillis = 2_000,
                )

                assertEquals(1, capture.candidateListCount)
                assertEquals(1, capture.rows.size)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture fails closed when the global Threads marker is missing or ambiguous`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="display:none"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <div data-qa="message_container">
                              <a href="/archives/C1234567/p1794935736924989"
                                 data-msg-channel-id="C1234567">ordinary channel message</a>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page, "https://sphinx-lab.slack.com/client/T1234567")
                }

                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567"></span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )
                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page, "https://sphinx-lab.slack.com/client/T1234567")
                }
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture rejects an ordinary channel message list when the shell Threads marker is present`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <!-- The global shell marker alone does not prove that the selected view is Threads. -->
                        <div role="group" aria-label="Threads" style="min-height:1px">
                          <div role="toolbar" data-qa="view_header"></div>
                        </div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <div data-qa="message_container" data-msg-channel-id="C1234567">
                              <a href="/archives/C1234567/p1794935736924989">ordinary message permalink</a>
                              <div data-qa="message_content">Private channel message</div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page, "https://sphinx-lab.slack.com/client/T1234567")
                }
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture rejects a root permalink whose channel identity does not match`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="D7654321"></span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page, "https://sphinx-lab.slack.com/client/T1234567")
                }
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `capture fails closed when multiple candidate Threads lists are visible`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="group" aria-label="Threads" style="min-height:1px"></div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/C1234567/p1794935736924989">
                              <span data-channel-id="C1234567"></span>
                            </a>
                          </div>
                        </div>
                        <div role="list" style="min-height:1px">
                          <div role="listitem" data-qa="virtual-list-item" style="min-height:20px">
                            <a href="/archives/D7654321/p1794935736924990">
                              <span data-channel-id="D7654321"></span>
                            </a>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                assertFailsWith<IllegalArgumentException> {
                    SlackReadStateEvidenceCapture.captureVisibleThreads(page, "https://sphinx-lab.slack.com/client/T1234567")
                }
            } finally {
                browser.close()
            }
        }
    }
}
