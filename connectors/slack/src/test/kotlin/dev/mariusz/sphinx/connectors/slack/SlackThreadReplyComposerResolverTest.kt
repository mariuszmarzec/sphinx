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
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackThreadReplyComposerResolverTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T0CJ373PAR1"),
        displayName = "Sphinx Lab",
    )
    private val conversationId = "C0CK3QVB8AC"
    private val firstRootTimestamp = "1794935736.924989"
    private val secondRootTimestamp = "1794935682.674949"
    private val currentPageUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
    private val configuredWorkspaceUrl = "https://sphinx-lab.slack.com"

    @Test
    fun `resolves the exact composer for either thread when multiple threads share a channel`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val first = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(firstRootTimestamp),
                    expectedWorkspace = workspace,
                    expectedConversationId = conversationId,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )
                assertEquals(SlackThreadReplyComposerResolutionStatus.RESOLVED, first.status)
                assertEquals(firstRootTimestamp, first.root?.rootMessageTs)
                assertEquals(conversationId, first.composer?.getAttribute("data-channel-id"))
                assertEquals(firstRootTimestamp, first.composer?.getAttribute("data-thread-ts"))
                assertEquals(1, first.editor?.count())

                val second = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(secondRootTimestamp),
                    expectedWorkspace = workspace,
                    expectedConversationId = conversationId,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )
                assertEquals(SlackThreadReplyComposerResolutionStatus.RESOLVED, second.status)
                assertEquals(secondRootTimestamp, second.root?.rootMessageTs)
                assertEquals(secondRootTimestamp, second.composer?.getAttribute("data-thread-ts"))
                assertEquals(1, second.editor?.count())
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `resolves the canonical Threads card and its mirrored detail composer separately`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val base = fixtureHtml()
                val mainComposerWithSend = """
                    <div data-qa="reply_container">
                      <div data-qa="message_input" data-channel-id="$conversationId"
                           data-thread-ts="$secondRootTimestamp">
                        <div role="textbox" data-team-id="T0CJ373PAR1"></div>
                      </div>
                      <button data-qa="texty_send_button" aria-disabled="true"
                              style="display:block;min-height:2px;min-width:2px"></button>
                    </div>
                """.trimIndent()
                val updatedBase = base.replace(
                    Regex("""<div data-qa="reply_container">\s*<div data-qa="message_input" data-channel-id="$conversationId" data-thread-ts="$secondRootTimestamp">\s*<div role="textbox" data-team-id="T0CJ373PAR1"></div>\s*</div>\s*</div>"""),
                    mainComposerWithSend,
                )
                assertTrue(updatedBase != base, "The fixture target composer must be replaced.")
                val detailMirror = """
                    <div role="list" style="min-height:2px">
                      <div role="listitem" style="min-height:2px">
                        <div data-qa="reply_container">
                          <div data-qa="message_input" data-channel-id="$conversationId"
                               data-thread-ts="$secondRootTimestamp">
                            <div role="textbox" data-team-id="T0CJ373PAR1"></div>
                          </div>
                          <button data-qa="texty_send_button" aria-disabled="true"
                                  style="display:block;min-height:2px;min-width:2px"></button>
                        </div>
                      </div>
                    </div>
                """.trimIndent()
                page.setContent(
                    updatedBase.replace("</body>", "$detailMirror</body>"),
                )

                val result = resolve(page, secondRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.RESOLVED, result.status)
                assertEquals(2, result.renderings.size)
                assertEquals(1, result.renderings.count { it.canonicalThreadsListRendering })
                assertEquals(1, result.renderings.count { !it.canonicalThreadsListRendering })
                assertTrue(result.sendButton != null)
                assertEquals(
                    listOf(2, 1),
                    result.renderings.map { it.listComposerRootCount },
                )
                assertEquals(
                    listOf(true, false),
                    result.renderings.map { it.canonicalThreadsListRendering },
                )
                assertTrue(result.renderings.all { it.sendButton?.getAttribute("data-qa") == "texty_send_button" })
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `fails closed when the global Threads list is not uniquely distinguishable from the detail list`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val base = fixtureHtml()
                val detailWithTwoThreadComposers = """
                    <div role="list" style="min-height:2px">
                      <div role="listitem" style="min-height:2px">
                        <div data-qa="reply_container">
                          <div data-qa="message_input" data-channel-id="$conversationId"
                               data-thread-ts="$secondRootTimestamp">
                            <div role="textbox" data-team-id="T0CJ373PAR1"></div>
                          </div>
                          <button data-qa="texty_send_button" aria-disabled="true"
                                  style="display:block;min-height:2px;min-width:2px"></button>
                        </div>
                      </div>
                      <div role="listitem" style="min-height:2px">
                        <div data-qa="reply_container">
                          <div data-qa="message_input" data-channel-id="$conversationId"
                               data-thread-ts="1794935651.840789">
                            <div role="textbox" data-team-id="T0CJ373PAR1"></div>
                          </div>
                        </div>
                      </div>
                    </div>
                """.trimIndent()
                page.setContent(
                    base.replace("</body>", "$detailWithTwoThreadComposers</body>"),
                )

                val result = resolve(page, secondRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.REPLY_LIST_AMBIGUOUS, result.status)
                assertNull(result.sendButton)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects duplicate observations of the exact root as ambiguous`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val duplicateRoot = """
                    <div role="listitem" data-qa="virtual-list-item"
                         style="display:block;min-height:2px;min-width:2px">
                      <a href="/archives/$conversationId/p1794935736924989"
                         style="display:block;min-height:2px;min-width:2px">
                        <span data-channel-id="$conversationId"
                              style="display:block;min-height:2px;min-width:2px"></span>
                      </a>
                    </div>
                """.trimIndent()
                val originalHtml = fixtureHtml()
                val insertionMarker = "<!-- Row 2: Message row -->"
                assertTrue(originalHtml.contains(insertionMarker))
                val html = originalHtml.replaceFirst(
                    insertionMarker,
                    "$duplicateRoot\n    $insertionMarker",
                )
                assertTrue(html != originalHtml, "The fixture must contain the duplicate root row.")
                page.setContent(html)

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.ROOT_AMBIGUOUS, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a root that is not present in the current Threads view`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val result = resolve(page, "1794999999.000001")

                assertEquals(SlackThreadReplyComposerResolutionStatus.ROOT_NOT_FOUND, result.status)
                assertNull(result.composer)
                assertNull(result.editor)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a thread when the explicit conversation does not match the destination conversation`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val result = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(firstRootTimestamp),
                    expectedWorkspace = workspace,
                    expectedConversationId = "COTHER1234",
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )

                assertEquals(SlackThreadReplyComposerResolutionStatus.CONVERSATION_MISMATCH, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `accepts matching provider and workspace ids when display metadata differs`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())
                val sameIdentityDifferentDisplayName = workspace.copy(
                    provider = workspace.provider.copy(displayName = null),
                    displayName = null,
                )

                val result = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(firstRootTimestamp, sameIdentityDifferentDisplayName),
                    expectedWorkspace = workspace,
                    expectedConversationId = conversationId,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )

                assertEquals(SlackThreadReplyComposerResolutionStatus.RESOLVED, result.status)
                assertEquals(firstRootTimestamp, result.root?.rootMessageTs)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects an active Threads page whose URL belongs to another workspace`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val result = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(firstRootTimestamp),
                    expectedWorkspace = workspace,
                    expectedConversationId = conversationId,
                    currentPageUrl = "https://sphinx-lab.slack.com/client/TOTHER12345",
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )

                assertEquals(SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a thread reference from another workspace`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())
                val foreignWorkspace = workspace.copy(id = WorkspaceId("TOTHER12345"))

                val result = SlackThreadReplyComposerResolver.resolve(
                    page = page,
                    thread = thread(firstRootTimestamp, foreignWorkspace),
                    expectedWorkspace = workspace,
                    expectedConversationId = conversationId,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                )

                assertEquals(SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a thread reference whose conversation kind disagrees with its Slack id`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixtureHtml())

                val result = resolve(
                    page = page,
                    rootTimestamp = firstRootTimestamp,
                    kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                )

                assertEquals(SlackThreadReplyComposerResolutionStatus.INVALID_THREAD_REFERENCE, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a reply composer scoped to another conversation even when the root is present`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val wrongConversationComposer = fixtureHtml().replaceFirst(
                    """data-channel-id="$conversationId" data-thread-ts="$firstRootTimestamp"""",
                    """data-channel-id="COTHER1234" data-thread-ts="$firstRootTimestamp"""",
                )
                page.setContent(wrongConversationComposer)

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.COMPOSER_NOT_FOUND, result.status)
                assertNotNull(result.root)
                assertNull(result.composer)
                assertNull(result.editor)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a root when its exact reply composer is absent`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val htmlWithoutFirstComposer = fixtureHtml().replace(
                    """data-thread-ts="$firstRootTimestamp"""",
                    """data-thread-ts="1794999999.000001"""",
                )
                page.setContent(htmlWithoutFirstComposer)

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.COMPOSER_NOT_FOUND, result.status)
                assertNotNull(result.root)
                assertNull(result.composer)
                assertNull(result.editor)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects duplicate reply composers for the same exact root`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val duplicateComposer = """
                    <div role="listitem" data-qa="virtual-list-item">
                      <div data-qa="reply_container">
                        <div data-qa="message_input"
                             data-channel-id="$conversationId"
                             data-thread-ts="$firstRootTimestamp">
                          <div role="textbox" data-team-id="T0CJ373PAR1"></div>
                        </div>
                      </div>
                    </div>
                """.trimIndent()
                page.setContent(fixtureHtml().replace("</body>", "$duplicateComposer</body>"))

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS, result.status)
                assertNotNull(result.root)
                assertNull(result.composer)
                assertNull(result.editor)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `rejects a composer without exactly one visible editor`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val editor = """<div role="textbox" data-team-id="T0CJ373PAR1"></div>"""
                page.setContent(fixtureHtml().replaceFirst(editor, "$editor$editor"))

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.EDITOR_AMBIGUOUS, result.status)
                assertNotNull(result.root)
                assertNotNull(result.composer)
                assertNull(result.editor)
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `refuses to resolve when the active global Threads view is not confirmed`() {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(
                    """
                        <div role="list">
                          <div role="listitem"><a href="/archives/$conversationId/p1794935736924989">
                            <span data-channel-id="$conversationId"></span>
                          </a></div>
                          <div data-qa="reply_container">
                            <div data-qa="message_input" data-channel-id="$conversationId"
                                 data-thread-ts="$firstRootTimestamp">
                              <div role="textbox"></div>
                            </div>
                          </div>
                        </div>
                    """.trimIndent(),
                )

                val result = resolve(page, firstRootTimestamp)

                assertEquals(SlackThreadReplyComposerResolutionStatus.THREADS_VIEW_NOT_CONFIRMED, result.status)
                assertNull(result.composer)
            } finally {
                browser.close()
            }
        }
    }

    private fun resolve(
        page: com.microsoft.playwright.Page,
        rootTimestamp: String,
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
    ) = SlackThreadReplyComposerResolver.resolve(
            page = page,
            thread = thread(rootTimestamp, kind = kind),
            expectedWorkspace = workspace,
            expectedConversationId = conversationId,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
        )

    private fun thread(
        rootTimestamp: String,
        rootWorkspace: WorkspaceReference = workspace,
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
    ): ThreadReference = ThreadReference(
        rootMessage = MessageReference(
            conversation = ScopedConversationReference(
                workspace = rootWorkspace,
                id = ConversationId(conversationId),
                kind = kind,
            ),
            id = MessageId(rootTimestamp),
        ),
    )

    private fun fixtureHtml(): String {
        val html = Files.readString(
            Path.of(
                requireNotNull(
                    javaClass.getResource("/slack/fixtures/sphinx-lab-global-threads-app-host.html"),
                ).toURI(),
            ),
        ).replace("\r\n", "\n")
        // The sanitized archive strips styling and text; give empty captured controls
        // a minimal box so Playwright can exercise the production visibility gate.
        val visibilityStyle = """
            <style>
              [data-qa='reply_container'],
              [data-qa='message_input'],
              [data-qa='message_input'] [role='textbox'] {
                display: block;
                min-height: 2px;
                min-width: 2px;
              }
            </style>
        """.trimIndent()
        return html.replace("<body>", "<body>$visibilityStyle")
    }
}
