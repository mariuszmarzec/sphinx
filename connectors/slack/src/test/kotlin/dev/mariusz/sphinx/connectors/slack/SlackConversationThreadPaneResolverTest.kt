package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SlackConversationThreadPaneResolverTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T0CJ373PAR1"),
        displayName = "Sphinx Lab",
    )
    private val currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
    private val configuredWorkspaceUrl = "https://sphinx-lab.slack.com"
    private val rootTimestamp = "1794935682.674949"

    @Test
    fun `opens an exact root message in a channel and resolves its reply composer`() {
        assertOpensThread(
            conversationId = "C0CK3QVB8AC",
            kind = ConversationKind.PUBLIC_CHANNEL,
            sidebarKind = "channel",
        )
    }

    @Test
    fun `opens an exact root message in a one to one DM and resolves its reply composer`() {
        assertOpensThread(
            conversationId = "D0CJD7Y6YKW",
            kind = ConversationKind.DIRECT_MESSAGE,
            sidebarKind = "im",
        )
    }

    @Test
    fun `opens an exact root message in a group DM and resolves its reply composer`() {
        assertOpensThread(
            conversationId = "G0CJD7Y6YKW",
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
            sidebarKind = "mpim",
        )
    }

    @Test
    fun `does not open a thread when the exact root message is ambiguous`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val duplicate = rootMessage("D0CJD7Y6YKW", "im") +
                    rootMessage("D0CJD7Y6YKW", "im")
                page.setContent(workspaceHtml("D0CJD7Y6YKW", "im", duplicate))

                val result = resolve(page, thread("D0CJD7Y6YKW", ConversationKind.DIRECT_MESSAGE), "D0CJD7Y6YKW")

                assertEquals(SlackConversationThreadPaneStatus.ROOT_AMBIGUOUS, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `does not click a thread action when the exact message has no such control`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val root = rootMessage("D0CJD7Y6YKW", "im").replace(
                    """<button type="button" aria-label="Reply in thread">Reply in thread</button>""",
                    "",
                )
                page.setContent(workspaceHtml("D0CJD7Y6YKW", "im", root))

                val result = resolve(page, thread("D0CJD7Y6YKW", ConversationKind.DIRECT_MESSAGE), "D0CJD7Y6YKW")

                assertEquals(SlackConversationThreadPaneStatus.OPEN_BUTTON_NOT_FOUND, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    private fun assertOpensThread(
        conversationId: String,
        kind: ConversationKind,
        sidebarKind: String,
    ) {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(workspaceHtml(conversationId, sidebarKind, rootMessage(conversationId, sidebarKind)))

                val result = resolve(page, thread(conversationId, kind), conversationId)

                assertEquals(SlackConversationThreadPaneStatus.AVAILABLE, result.status)
                val resolution = assertNotNull(result.composer)
                assertEquals(SlackThreadReplyComposerResolutionStatus.RESOLVED, resolution.status)
                assertEquals(conversationId, resolution.composer?.getAttribute("data-channel-id"))
                assertEquals(rootTimestamp, resolution.composer?.getAttribute("data-thread-ts"))
                assertEquals(1, resolution.renderings.size)
                assertEquals(1, resolution.editor?.count())
                assertEquals(1, result.rootObservationCount)
                val snapshot = assertNotNull(result.snapshot)
                assertEquals(conversationId, snapshot.entries.single().conversationId)
                assertEquals(rootTimestamp, snapshot.entries.single().rootMessageTs)
                assertEquals(0, snapshot.entries.single().replyCount)
            } finally {
                browser.close()
            }
        }
    }

    private fun resolve(
        page: com.microsoft.playwright.Page,
        thread: ThreadReference,
        conversationId: String,
    ) = SlackConversationThreadPaneResolver.openOrRead(
        page = page,
        thread = thread,
        expectedWorkspace = workspace,
        currentPageUrl = currentPageUrl,
        configuredWorkspaceUrl = configuredWorkspaceUrl,
        conversationMessageContainerSelector = "[data-qa='message_container']",
        conversationMessageIdAttribute = "data-msg-ts",
        conversationMessageConversationIdAttribute = "data-msg-channel-id",
        selectors = SlackThreadsDomSelectors(),
        openIfMissing = true,
        timeoutMillis = 1_000,
    )

    private fun thread(
        conversationId: String,
        kind: ConversationKind,
    ) = ThreadReference(
        rootMessage = MessageReference(
            conversation = ScopedConversationReference(
                workspace = workspace,
                id = ConversationId(conversationId),
                kind = kind,
                displayName = "Thread test",
            ),
            id = MessageId(rootTimestamp),
        ),
    )

    private fun rootMessage(conversationId: String, kind: String) = """
        <div role="presentation" data-qa="message_container"
             data-msg-ts="$rootTimestamp" data-msg-channel-id="$conversationId">
          <button data-qa="message_sender_name" data-message-sender="U0CJD7XMS12">Peer</button>
          <div data-qa="message_content">Root message</div>
          <time data-ts="$rootTimestamp"></time>
          <a data-ts="$rootTimestamp" href="/archives/$conversationId/p1794935682674949">Timestamp</a>
          <button type="button" aria-label="Reply in thread">Reply in thread</button>
        </div>
    """.trimIndent()

    private fun workspaceHtml(conversationId: String, kind: String, root: String) = """
        <!doctype html>
        <html>
          <head><meta charset="utf-8"></head>
          <body>
            <nav aria-label="Workspace conversations">
              <a data-qa="channel-sidebar-channel"
                 data-qa-channel-sidebar-channel-id="$conversationId"
                 data-qa-channel-sidebar-channel-type="$kind"
                 data-read-state="read">Conversation</a>
            </nav>
            <h2 data-sphinx="conversation-title">Conversation</h2>
            <section data-qa="messages">$root</section>
            <aside aria-label="Thread in Conversation" hidden>
              $root
              <div data-qa="reply_container">
                <div data-qa="message_input" data-channel-id="$conversationId" data-thread-ts="$rootTimestamp">
                  <div role="textbox" contenteditable="true"></div>
                </div>
                <button type="button" data-qa="texty_send_button" aria-label="Send message"
                        aria-disabled="true">Send</button>
              </div>
            </aside>
            <script>
              document.querySelectorAll('button[aria-label="Reply in thread"]').forEach(button => {
                button.addEventListener('click', () => {
                  document.querySelector('[aria-label^="Thread in"]').removeAttribute('hidden');
                });
              });
              document.querySelectorAll('[role="list"], [role="listitem"], [data-qa="reply_container"],
                [data-qa="message_input"], [data-qa="message_container"], [data-qa="message_content"],
                [data-qa="message_sender_name"], button').forEach(element => {
                  element.style.display = 'block';
                  element.style.minHeight = '2px';
                  element.style.minWidth = '2px';
                });
            </script>
          </body>
        </html>
    """.trimIndent()
}
