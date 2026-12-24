package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import java.time.Instant

class SlackUiInventoryCaptureTest {
    private val workspaceId = "T0CJ373PAR1"


    @Test
    fun `thread pane validation accepts exact visible root and empty composer`() {
        val channel = "C0CK3QVB8AC"
        val root = "1794935682.674949"
        val evidence = validateSlackThreadPaneCapture(
            availableThreadsRead(channel, root), channel, root,
            composerEvidence(channel, root, false), false,
        )
        assertEquals(channel, evidence.conversationId)
        assertEquals(root, evidence.rootMessageTs)
        assertEquals(1, evidence.rootObservationCount)
        assertEquals(1, evidence.composerRenderingCount)
        assertFalse(evidence.draftPresent)
    }

    @Test
    fun `thread pane validation accepts reader heading fallback with matched list`() {
        val channel = "C0CK3QVB8AC"
        val root = "1794935682.674949"
        val read = availableThreadsRead(channel, root).copy(
            visibleViewMarkerCount = 0,
            visibleContentViewMarkerCount = 0,
        )
        val evidence = validateSlackThreadPaneCapture(
            read, channel, root, composerEvidence(channel, root, false), false,
        )
        assertEquals(0, evidence.visibleViewMarkerCount)
        assertEquals(1, evidence.matchingListCount)
    }

    @Test
    fun `thread pane validation rejects workspace shell without Threads content`() {
        assertFailsWith<IllegalArgumentException> {
            validateSlackThreadPaneCapture(
                SlackThreadsViewReadResult(SlackThreadsViewReadStatus.VIEW_MARKER_NOT_FOUND),
                "C0CK3QVB8AC", "1794935682.674949",
                composerEvidence("C0CK3QVB8AC", "1794935682.674949", false), false,
            )
        }
    }

    @Test
    fun `thread pane validation rejects missing and ambiguous target roots`() {
        val channel = "C0CK3QVB8AC"
        val root = "1794935682.674949"
        val base = availableThreadsRead(channel, root)
        assertFailsWith<IllegalArgumentException> {
            validateSlackThreadPaneCapture(base.copy(rootIdentityCounts = emptyList()), channel, root,
                composerEvidence(channel, root, false), false)
        }
        assertFailsWith<IllegalArgumentException> {
            validateSlackThreadPaneCapture(
                base.copy(rootIdentityCounts = listOf(SlackThreadsRootIdentityCount(channel, root, 2))),
                channel, root, composerEvidence(channel, root, false), false,
            )
        }
    }

    @Test
    fun `thread pane validation rejects non-empty or mismatched composer`() {
        val channel = "C0CK3QVB8AC"
        val root = "1794935682.674949"
        assertFailsWith<IllegalArgumentException> {
            validateSlackThreadPaneCapture(availableThreadsRead(channel, root), channel, root,
                composerEvidence(channel, root, true), false)
        }
        assertFailsWith<IllegalArgumentException> {
            validateSlackThreadPaneCapture(availableThreadsRead(channel, root), channel, root,
                composerEvidence("COTHER12345", root, false), false)
        }
    }

    private fun availableThreadsRead(channel: String, root: String) = SlackThreadsViewReadResult(
        status = SlackThreadsViewReadStatus.AVAILABLE,
        snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.EPOCH,
            entries = listOf(SlackThreadListEntrySnapshot(channel, null, root)),
        ),
        visibleViewMarkerCount = 1, visibleContentViewMarkerCount = 1,
        visibleListCount = 1, matchingListCount = 1, visibleThreadRowCount = 1,
        rootIdentityCounts = listOf(SlackThreadsRootIdentityCount(channel, root, 1)),
    )

    private fun composerEvidence(channel: String, root: String, draft: Boolean) =
        SlackThreadReplyDraftStateEvidence(
            channel, root, draft, if (draft) "false" else "true",
            nativeDisabled = !draft, playwrightEnabled = draft, composerRenderingCount = 1,
        )

    @Test
    fun `channel conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `direct message conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/D1234567890",
                workspaceId,
            ),
        )
    }

    @Test
    fun `group direct message route is accepted with trailing route segment`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/G1234567890/thread",
                workspaceId,
            ),
        )
    }

    @Test
    fun `workspace root is not a conversation route`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId",
                workspaceId,
            ),
        )
    }

    @Test
    fun `other workspace conversation route is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/TOTHER99/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `non Slack conversation route is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://example.invalid/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `workspace root without trailing slash is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId",
                workspaceId,
            ),
        )
    }

    @Test
    fun `workspace root with trailing slash is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId/",
                workspaceId,
            ),
        )
    }

    @Test
    fun `conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `other workspace is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/TOTHER99/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `lookalike workspace path is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/${workspaceId}OTHER",
                workspaceId,
            ),
        )
    }

    @Test
    fun `non Slack host is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://example.invalid/client/$workspaceId",
                workspaceId,
            ),
        )
    }

    @Test
    fun `inspects only draft presence and exact thread Send state without retaining text`() {
        val privateDraft = "PRIVATE_DRAFT_MUST_NOT_BE_RETAINED"
        val conversationId = "C0CK3QVB8AC"
        val rootTimestamp = "1794935682.674949"
        val html = """
            <html><body>
              <div data-qa="reply_container" style="display:block;width:500px;height:200px">
                <div data-qa="message_input"
                     data-channel-id="$conversationId"
                     data-thread-ts="$rootTimestamp"
                     style="display:block;width:400px;height:100px">
                  <div role="textbox" contenteditable="true"
                       style="display:block;width:380px;height:80px">$privateDraft</div>
                </div>
                <div data-qa="texty_composer_toolbar" style="display:block;width:400px;height:40px">
                  <button type="button" data-qa="texty_send_button"
                          aria-disabled="false"
                          style="display:block;width:40px;height:20px">Send</button>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)

                val evidence = SlackUiInventoryCapture.inspectThreadReplyDraftState(
                    page = page,
                    conversationId = conversationId,
                    rootMessageTs = rootTimestamp,
                    expectedDraftPresent = true,
                )

                assertEquals(conversationId, evidence.conversationId)
                assertEquals(rootTimestamp, evidence.rootMessageTs)
                assertTrue(evidence.draftPresent)
                assertEquals("false", evidence.ariaDisabled)
                assertFalse(evidence.nativeDisabled)
                assertTrue(evidence.playwrightEnabled)
                assertFalse(evidence.toJson().toString().contains(privateDraft))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `reads draft from editable surface when role textbox is only a wrapper`() {
        val privateDraft = "NESTED_EDITOR_DRAFT_MUST_NOT_BE_RETAINED"
        val conversationId = "C0CK3QVB8AC"
        val rootTimestamp = "1794935682.674949"
        val html = """
            <html><body>
              <div data-qa="reply_container" style="display:block;width:500px;height:200px">
                <div data-qa="message_input"
                     data-channel-id="$conversationId"
                     data-thread-ts="$rootTimestamp"
                     style="display:block;width:400px;height:100px">
                  <div role="textbox" aria-label="Reply" style="display:block;width:380px;height:30px"></div>
                  <div data-qa="editor-shell" style="display:block;width:380px;height:60px">
                    <div contenteditable="true" data-lexical-editor="true"
                         style="display:block;width:370px;height:50px">$privateDraft</div>
                  </div>
                </div>
                <div data-qa="texty_composer_toolbar" style="display:block;width:400px;height:40px">
                  <button type="button" data-qa="texty_send_button"
                          aria-disabled="false"
                          style="display:block;width:40px;height:20px">Send</button>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)

                val evidence = SlackUiInventoryCapture.inspectThreadReplyDraftState(
                    page = page,
                    conversationId = conversationId,
                    rootMessageTs = rootTimestamp,
                    expectedDraftPresent = true,
                )

                assertTrue(evidence.draftPresent)
                assertFalse(evidence.toJson().toString().contains(privateDraft))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `accepts synchronized renderings of the same exact target thread composer`() {
        val privateDraft = "LIST_CARD_DRAFT_ONLY"
        val conversationId = "C0CK3QVB8AC"
        val rootTimestamp = "1794935682.674949"
        fun composer(draft: String) = """
            <div data-qa="reply_container" style="display:block;width:500px;height:100px">
              <div data-qa="message_input" data-channel-id="$conversationId"
                   data-thread-ts="$rootTimestamp" style="display:block;width:400px;height:60px">
                <div contenteditable="true" style="display:block;width:380px;height:40px">$draft</div>
              </div>
              <button type="button" data-qa="texty_send_button" aria-disabled="false"
                      style="display:block;width:40px;height:20px"></button>
            </div>
        """.trimIndent()

        val html = """
            <html><body>
              <div role="list">
                <div role="listitem" data-qa="virtual-list-item">${composer(privateDraft)}</div>
              </div>
              <aside>${composer(privateDraft)}</aside>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)

                val evidence = SlackUiInventoryCapture.inspectThreadReplyDraftState(
                    page = page,
                    conversationId = conversationId,
                    rootMessageTs = rootTimestamp,
                    expectedDraftPresent = true,
                )

                assertTrue(evidence.draftPresent)
                assertEquals(2, evidence.composerRenderingCount)
                assertEquals(2, evidence.toJson()["composerRenderingCount"]?.toString()?.toInt())
                assertFalse(evidence.toJson().toString().contains(privateDraft))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects duplicate target composer renderings with divergent draft state`() {
        val conversationId = "C0CK3QVB8AC"
        val rootTimestamp = "1794935682.674949"
        val composer = """
            <div data-qa="reply_container" style="display:block;width:500px;height:100px">
              <div data-qa="message_input" data-channel-id="$conversationId"
                   data-thread-ts="$rootTimestamp" style="display:block;width:400px;height:60px">
                <div role="textbox" contenteditable="true"
                     style="display:block;width:380px;height:40px">draft</div>
              </div>
              <button type="button" data-qa="texty_send_button"
                      style="display:block;width:40px;height:20px"></button>
            </div>
        """.trimIndent()
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val divergent = composer.replace(">draft</div>", "></div>")
                page.setContent("<html><body>$composer$divergent</body></html>")

                val failure = runCatching {
                    SlackUiInventoryCapture.inspectThreadReplyDraftState(
                        page = page,
                        conversationId = conversationId,
                        rootMessageTs = rootTimestamp,
                        expectedDraftPresent = true,
                    )
                }.exceptionOrNull()

                assertTrue(failure is IllegalStateException)
                assertTrue(failure?.message.orEmpty().contains("draft-presence mismatch"))
            } finally {
                browser.close()
            }
        }
    }
}
