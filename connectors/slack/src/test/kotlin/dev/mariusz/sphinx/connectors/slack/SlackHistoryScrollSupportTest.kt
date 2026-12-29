package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackHistoryScrollSupportTest {
    @Test
    fun `resolves the captured message pane without relying on overflow auto styling`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                    <div data-qa="message_pane" style="height:120px;width:320px;overflow-y:hidden">
                      <div style="height:900px"></div>
                    </div>
                    """.trimIndent(),
                )

                val resolution = SlackHistoryScrollSupport.resolveRoot(page)
                val root = assertNotNull(resolution.root)
                assertNull(resolution.failureCode)
                val dimensions = root.evaluate(
                    "(pane) => JSON.stringify({height:pane.clientHeight,scrollHeight:pane.scrollHeight})",
                ) as String
                assertTrue(dimensions.contains("\"height\":120"))
                assertTrue(dimensions.contains("\"scrollHeight\":900"))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `missing or ambiguous visible message panes fail closed`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent("<html><body></body></html>")
                assertEquals(
                    "HISTORY_SCROLL_CONTAINER_NOT_FOUND",
                    SlackHistoryScrollSupport.resolveRoot(page).failureCode,
                )

                page.setContent(
                    """
                    <div data-qa="message_pane" style="height:100px;width:200px"></div>
                    <div data-qa="message_pane" style="height:100px;width:200px"></div>
                    """.trimIndent(),
                )
                assertEquals(
                    "HISTORY_SCROLL_CONTAINER_AMBIGUOUS",
                    SlackHistoryScrollSupport.resolveRoot(page).failureCode,
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `restores the initial viewport after older messages are prepended`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                    <div data-qa="message_pane"
                         style="height:120px;width:320px;overflow-y:hidden;white-space:normal">
                      <div style="height:400px"></div>
                      <div data-qa="message_container"
                           data-msg-ts="1798313796.826799"
                           data-msg-channel-id="C0D14PH3BG8"
                           style="height:100px">target message</div>
                      <div style="height:1200px"></div>
                    </div>
                    """.trimIndent(),
                )
                val root = assertNotNull(SlackHistoryScrollSupport.resolveRoot(page).root)
                root.evaluate("(pane) => { pane.scrollTop = 400; }")
                val initialTop = (root.evaluate("(pane) => pane.scrollTop") as Number).toDouble()
                val initialHeight = (root.evaluate("(pane) => pane.scrollHeight") as Number).toDouble()
                assertEquals(400.0, initialTop)
                val anchorBefore = (root.locator("[data-msg-ts='1798313796.826799']")
                    .evaluate("(message) => message.getBoundingClientRect().top") as Number).toDouble()

                // Simulate older history being prepended while the backfill scrolls upward.
                root.evaluate(
                    """
                    (pane) => {
                      pane.scrollTop = 0;
                      const older = document.createElement("div");
                      older.style.height = "300px";
                      pane.prepend(older);
                    }
                    """.trimIndent(),
                )

                assertTrue(
                    SlackHistoryScrollSupport.restoreViewport(
                        page = page,
                        root = root,
                        initialScrollTop = initialTop,
                        initialScrollHeight = initialHeight,
                        conversationId = "C0D14PH3BG8",
                        messageContainersSelector = "[data-qa='message_container']",
                        messageConversationIdAttribute = "data-msg-channel-id",
                        messageIdAttribute = "data-msg-ts",
                        initialVisibleMessageIds = listOf("1798313796.826799"),
                    ),
                )
                val finalTop = (root.evaluate("(pane) => pane.scrollTop") as Number).toDouble()
                val anchorAfter = (root.locator("[data-msg-ts='1798313796.826799']")
                    .evaluate("(message) => message.getBoundingClientRect().top") as Number).toDouble()
                assertEquals(700.0, finalTop)
                assertTrue(abs(anchorAfter - anchorBefore) < 1.0)
            } finally {
                browser.close()
            }
        }
    }
}
