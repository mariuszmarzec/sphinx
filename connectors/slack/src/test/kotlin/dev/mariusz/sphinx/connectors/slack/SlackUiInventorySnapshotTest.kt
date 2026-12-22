package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackUiInventorySnapshotTest {
    @Test
    fun `snapshot preserves structure and safe controls but excludes private content`() {
        val privateMessage = "PRIVATE_MESSAGE_BODY_7fdc"
        val privateUser = "Private Person Name"
        val privateEmail = "person@example.invalid"
        val privateFormValue = "FORM_SECRET_91ac"
        val sessionSecret = "SESSION_SECRET_12ab"

        val html = """
            <!doctype html>
            <html>
              <body>
                <nav aria-label="Channels">
                  <a href="https://app.slack.com/client/T0CJ373PAR1/C0CHU374G8P?query=$privateMessage"
                     data-qa="channel_link" aria-current="page">
                    <span>private channel name</span>
                  </a>
                  <a href="https://app.slack.com/client/T0CJ373PAR1/D1234567890"
                     aria-label="Unread conversation with $privateUser">
                    <span>$privateUser</span>
                  </a>
                </nav>
                <main role="main">
                  <article data-qa="message_container">
                    <button aria-label="More actions for $privateUser">⋯</button>
                    <div>$privateMessage</div>
                    <span>$privateEmail</span>
                  </article>
                  <input type="text" aria-label="Search" value="$privateFormValue" />
                </main>
                <div title="$sessionSecret">decorative</div>
              </body>
            </html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                val serialized = snapshot.toString()

                assertContains(serialized, "\"role\":\"main\"")
                assertContains(serialized, "\"dataQa\":\"message_container\"")
                assertContains(serialized, "\"ariaLabelKind\":\"search\"")
                assertContains(serialized, "\"ariaLabelKind\":\"more-actions\"")
                assertContains(serialized, "\"unreadDetected\":true")
                assertContains(serialized, "/client/T0CJ373PAR1/C0CHU374G8P")

                assertFalse(serialized.contains(privateMessage))
                assertFalse(serialized.contains(privateUser))
                assertFalse(serialized.contains(privateEmail))
                assertFalse(serialized.contains(privateFormValue))
                assertFalse(serialized.contains(sessionSecret))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `snapshot strips query and only keeps links inside the selected workspace`() {
        val html = """
            <html><body>
              <a href="https://app.slack.com/client/T0CJ373PAR1/C0CHU374G8P/p1795000000?search=secret">channel</a>
              <a href="https://app.slack.com/client/TOTHER99/C1234567890">other workspace</a>
              <a href="https://evil.invalid/client/T0CJ373PAR1/C1234567890">external</a>
              <main role="main">
                <div style="height: 80px; width: 180px; overflow-y: auto">
                  <div style="height: 480px; width: 100px">synthetic history</div>
                </div>
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                val serialized = snapshot.toString()

                assertContains(serialized, "/client/T0CJ373PAR1/C0CHU374G8P")
                assertContains(serialized, "\"routePath\":\"/client/T0CJ373PAR1\"")
                assertFalse(serialized.contains("search=secret"))
                assertFalse(serialized.contains("TOTHER99"))
                assertFalse(serialized.contains("p1795000000"))
                assertFalse(serialized.contains("evil.invalid"))
                assertContains(serialized, "\"scrollTop\":0")
                assertContains(serialized, "\"scrollTopMax\":400")
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `snapshot captures only allowlisted identity attributes`() {
        val messageTs = "1795000000.000100"
        val senderId = "U0CJ98TCXPC"
        val mentionId = "U0CJD7XMS12"
        val sentAt = "2026-11-17T17:00:00Z"
        val privateMessage = "PRIVATE_BODY_9182"
        val privateToken = "AUTH_TOKEN_SHOULD_NOT_LEAK_1a2b"

        val html = """
            <html><body><main>
              <div data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="C0CHU374G8P"
                   data-qa-channel-sidebar-channel-type="channel"
                   data-qa-channel-sidebar-is-starred="true" style="width:16px;height:16px"></div>
              <div data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="C0CJ46HL6E9"
                   data-qa-channel-sidebar-channel-type="channel"
                   data-qa-channel-sidebar-is-starred="false" style="width:16px;height:16px"></div>
              <div data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="C0CJD6AQ5RA"
                   data-qa-channel-sidebar-channel-type="channel"
                   data-qa-channel-sidebar-is-starred="maybe" style="width:16px;height:16px"></div>
              <article data-qa="message_container"
                       data-message-id="$messageTs"
                       data-user-id="$senderId"
                       data-mention-id="$mentionId"
                       data-message-sender="$senderId"
                       data-qa-channel-sidebar-channel-type="im"
                       data-file-id="F0123456789"
                       data-reaction-count="3"
                       data-secret="$privateToken">
                <time datetime="$sentAt">Timestamp</time>
                <span data-qa="message_sender_name" data-stringify-type="user"
                      data-member-id="$senderId">member</span>
                <a data-qa="message_permalink"
                   href="https://app.slack.com/archives/C0CHU374G8P/p1795000000000100?token=$privateToken">
                  message link
                </a>
                <div data-qa="message_content">$privateMessage</div>
              </article>
            </main></body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val serialized = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1").toString()

                assertContains(serialized, "\"schemaVersion\":7")
                assertContains(serialized, "\"data-message-id\":\"$messageTs\"")
                assertContains(serialized, "\"data-user-id\":\"$senderId\"")
                assertContains(serialized, "\"data-mention-id\":\"$mentionId\"")
                assertContains(serialized, "\"data-message-sender\":\"$senderId\"")
                assertContains(serialized, "\"data-qa-channel-sidebar-channel-type\":\"im\"")
                assertContains(serialized, "\"data-qa-channel-sidebar-is-starred\":\"true\"")
                assertContains(serialized, "\"data-qa-channel-sidebar-is-starred\":\"false\"")
                assertFalse(serialized.contains("\"data-qa-channel-sidebar-is-starred\":\"maybe\""))
                assertContains(serialized, "\"data-stringify-type\":\"user\"")
                assertContains(serialized, "\"data-file-id\":\"F0123456789\"")
                assertContains(serialized, "\"data-reaction-count\":\"3\"")
                assertContains(serialized, "\"datetime\":\"$sentAt\"")
                assertContains(serialized, "/archives/C0CHU374G8P/p1795000000000100")
                assertContains(serialized, "data-secret") // attribute name is useful for selector research
                assertContains(serialized, "\"dataQa\":\"message_sender_name\"")
                assertFalse(serialized.contains(privateMessage))
                assertFalse(serialized.contains(privateToken))
                assertFalse(serialized.contains("token="))
            } finally {
                browser.close()
            }
        }
    }



    @Test
    fun `snapshot classifies navigation label sources without exporting their text`() {
        val privateChannelName = "Private Channel Alpha"
        val privateNavigationTitle = "Threads for $privateChannelName"
        val privateAriaLabel = "Open Threads for $privateChannelName"
        val html = """
            <html><body>
              <div role="tablist" aria-label="Primary navigation">
                <button role="tab" aria-label="$privateAriaLabel" title="$privateNavigationTitle">
                  Threads 4
                </button>
              </div>
              <div role="tree">
                <div role="treeitem" aria-level="1" title="Threads">
                  $privateChannelName
                </div>
              </div>
              <main>
                <article aria-label="Threads in a private message">
                  private body
                </article>
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val nodes = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                    .getValue("nodes").toString()
                val serialized = nodes

                assertContains(serialized, "\"navigationAriaLabelKind\":\"threads-candidate\"")
                assertContains(serialized, "\"navigationTitleKind\":\"threads-candidate\"")
                assertContains(serialized, "\"navigationTextKind\":\"threads\"")
                assertFalse(serialized.contains(privateChannelName))
                assertFalse(serialized.contains(privateAriaLabel))
                assertFalse(serialized.contains(privateNavigationTitle))
                assertFalse(serialized.contains("private body"))
                assertFalse(serialized.contains("\"navigationTextKind\":\"threads-candidate\""))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `snapshot captures sanitized Threads label and visual emphasis without text`() {
        val privateEntryLabel = "Unread thread from Private Person"
        val html = """
            <html><body>
              <nav aria-label="Sidebar">
                <button aria-label="Threads"
                        style="font-weight:700;color:rgb(255, 255, 255);background-color:rgb(24, 24, 24)">
                  <span>Threads</span>
                </button>
                <div role="treeitem" aria-label="$privateEntryLabel"
                     style="font-weight:700;color:rgb(255, 255, 255)">
                  private preview text
                </div>
                <div role="treeitem" aria-label="Read thread"
                     style="font-weight:400;color:rgb(210, 210, 210)">
                  another private preview
                </div>
              </nav>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val serialized = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1").toString()

                assertContains(serialized, "\"schemaVersion\":7")
                assertContains(serialized, "\"ariaLabelKind\":\"threads\"")
                assertContains(serialized, "\"fontWeight\":700")
                assertContains(serialized, "\"fontWeight\":400")
                assertContains(serialized, "\"unreadMarkerDetected\":true")
                assertContains(serialized, "\"unreadMarkerDetected\":false")
                assertContains(serialized, "\"color\":\"rgb(255, 255, 255)\"")
                assertContains(serialized, "\"backgroundColor\":\"rgb(24, 24, 24)\"")
                assertFalse(serialized.contains(privateEntryLabel))
                assertFalse(serialized.contains("private preview text"))
                assertFalse(serialized.contains("another private preview"))
            } finally {
                browser.close()
            }
        }
    }



    @Test
    fun `snapshot classifies send controls without exporting label or draft contents`() {
        val privateDraft = "PRIVATE_DRAFT_BODY_74ac"
        val privateTooltip = "Send this private draft now"
        val privateInputValue = "FORM_VALUE_MUST_NOT_LEAK_58d1"
        val html = """
            <html><body>
              <main>
                <div role="textbox" data-qa="message_input" contenteditable="true" aria-label="Message composer">
                  $privateDraft
                </div>
                <button data-qa="message_send_button" aria-label="Send message" title="$privateTooltip">
                  Send
                </button>
                <input type="text" aria-label="Message composer" value="$privateInputValue" />
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val serialized = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1").toString()

                assertContains(serialized, "\"schemaVersion\":7")
                assertContains(serialized, "\"dataQa\":\"message_input\"")
                assertContains(serialized, "\"dataQa\":\"message_send_button\"")
                assertContains(serialized, "\"ariaLabelKind\":\"message-composer\"")
                assertContains(serialized, "\"ariaLabelKind\":\"send-message\"")
                assertFalse(serialized.contains(privateDraft))
                assertFalse(serialized.contains(privateTooltip))
                assertFalse(serialized.contains(privateInputValue))
                assertFalse(serialized.contains("Send message"))
            } finally {
                browser.close()
            }
        }
    }


    @Test
    fun `snapshot preserves thread Send selector ownership and disabled state without content`() {
        val privateDraft = "PRIVATE_THREAD_DRAFT_4f19"
        val privateTooltip = "Send the private thread draft now"
        val conversationId = "C0CHU374G8P"
        val rootTimestamp = "1795000000.000100"
        val html = """
            <html><body>
              <main style="display:block;width:500px;height:400px">
                <div role="listitem" data-qa="virtual-list-item" style="display:block;width:480px;height:260px">
                  <div data-qa="reply_container" style="display:block;width:460px;height:220px">
                    <div data-qa="message_input"
                         data-channel-id="$conversationId"
                         data-thread-ts="$rootTimestamp"
                         style="display:block;width:420px;height:100px">
                      <div role="textbox" contenteditable="true" aria-label="Message composer"
                           style="display:block;width:400px;height:80px">$privateDraft</div>
                    </div>
                    <div data-qa="texty_composer_toolbar" style="display:block;width:420px;height:40px">
                      <button type="button" data-qa="texty_send_button"
                              aria-label="Send message" title="$privateTooltip" aria-disabled="true"
                              style="display:block;width:40px;height:20px">Send</button>
                      <button type="button" data-qa="texty_send_options_button"
                              aria-label="Send options" aria-disabled="true"
                              style="display:block;width:40px;height:20px">Options</button>
                    </div>
                  </div>
                </div>
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1")
                val serialized = snapshot.toString()
                val nodes = snapshot.getValue("nodes").jsonArray
                val sendButton = nodes.single { node ->
                    node.jsonObject["dataQa"]?.jsonPrimitive?.contentOrNull == "texty_send_button"
                }.jsonObject

                assertContains(serialized, "\"dataQa\":\"texty_send_button\"")
                assertContains(serialized, "\"dataQa\":\"texty_send_options_button\"")
                assertContains(serialized, "\"ariaLabelKind\":\"send-message\"")
                assertContains(serialized, "\"ariaDisabled\":\"true\"")
                assertContains(serialized, "\"data-channel-id\":\"$conversationId\"")
                assertContains(serialized, "\"data-thread-ts\":\"$rootTimestamp\"")
                assertFalse(serialized.contains(privateDraft))
                assertFalse(serialized.contains(privateTooltip))
                assertFalse(serialized.contains("Send message"))

                var parentIndex = sendButton["parentIndex"]?.jsonPrimitive?.intOrNull
                var insideReplyContainer = false
                while (parentIndex != null) {
                    val parent = nodes[parentIndex].jsonObject
                    if (parent["dataQa"]?.jsonPrimitive?.contentOrNull == "reply_container") {
                        insideReplyContainer = true
                        break
                    }
                    parentIndex = parent["parentIndex"]?.jsonPrimitive?.intOrNull
                }
                assertTrue(insideReplyContainer, "The Send control must be structurally owned by the reply container.")
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `snapshot retains group DM route member IDs and composer ownership without participant content`() {
        val workspaceId = "T0CJ373PAR1"
        val groupConversationId = "G0CJ46HL6E9"
        val firstMemberId = "U0CJ98TCXPC"
        val secondMemberId = "U0CJD7XMS12"
        val privateFirstMember = "PRIVATE_GROUP_MEMBER_ONE"
        val privateSecondMember = "PRIVATE_GROUP_MEMBER_TWO"
        val privateDraft = "PRIVATE_GROUP_DRAFT_4f19"
        val html = """
            <html><body>
              <main style="display:block;width:700px;height:500px">
                <a href="https://app.slack.com/client/$workspaceId/$groupConversationId"
                   style="display:block;width:320px;height:36px">
                  <div data-qa="channel-sidebar-channel"
                       data-qa-channel-sidebar-channel-id="$groupConversationId"
                       data-qa-channel-sidebar-channel-type="mpim"
                       style="display:block;width:300px;height:28px">Private group title</div>
                </a>
                <div data-qa="group-participant-list" style="display:block;width:300px;height:80px">
                  <div data-qa="participant" data-member-id="$firstMemberId"
                       style="display:block;width:280px;height:30px">$privateFirstMember</div>
                  <div data-qa="participant" data-member-id="$secondMemberId"
                       style="display:block;width:280px;height:30px">$privateSecondMember</div>
                </div>
                <div data-qa="message_input_container" style="display:block;width:600px;height:140px">
                  <div data-qa="message_input" data-channel-id="$groupConversationId"
                       style="display:block;width:560px;height:80px">
                    <div role="textbox" contenteditable="true" aria-label="Message composer"
                         style="display:block;width:540px;height:60px">$privateDraft</div>
                  </div>
                  <div data-qa="texty_composer_toolbar" style="display:block;width:560px;height:40px">
                    <button type="button" data-qa="texty_send_button"
                            aria-label="Send message" aria-disabled="false"
                            style="display:block;width:80px;height:28px">Send</button>
                  </div>
                </div>
              </main>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val snapshot = SlackUiInventorySnapshot.capture(page, workspaceId)
                val serialized = snapshot.toString()
                val nodes = snapshot.getValue("nodes").jsonArray
                val sendButton = nodes.single { node ->
                    node.jsonObject["dataQa"]?.jsonPrimitive?.contentOrNull == "texty_send_button"
                }.jsonObject

                // These are synthetic generic attributes: this verifies what the passive
                // inventory preserves, not a production Slack participant/composer selector.
                assertContains(serialized, "/client/$workspaceId/$groupConversationId")
                assertContains(serialized, "\"data-qa-channel-sidebar-channel-type\":\"mpim\"")
                assertContains(serialized, "\"data-qa-channel-sidebar-channel-id\":\"$groupConversationId\"")
                assertContains(serialized, "\"data-member-id\":\"$firstMemberId\"")
                assertContains(serialized, "\"data-member-id\":\"$secondMemberId\"")
                assertContains(serialized, "\"data-channel-id\":\"$groupConversationId\"")
                assertContains(serialized, "\"ariaDisabled\":\"false\"")
                assertContains(serialized, "\"disabled\":false")
                assertFalse(serialized.contains(privateFirstMember))
                assertFalse(serialized.contains(privateSecondMember))
                assertFalse(serialized.contains(privateDraft))

                var parentIndex = sendButton["parentIndex"]?.jsonPrimitive?.intOrNull
                var insideGroupComposer = false
                while (parentIndex != null) {
                    val parent = nodes[parentIndex].jsonObject
                    if (parent["dataQa"]?.jsonPrimitive?.contentOrNull == "message_input_container") {
                        insideGroupComposer = true
                        break
                    }
                    parentIndex = parent["parentIndex"]?.jsonPrimitive?.intOrNull
                }
                assertTrue(
                    insideGroupComposer,
                    "The Send control must be structurally owned by the exact group composer container.",
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun snapshotExportsEmojiAliasesOnlyForReactionChipsAndPickerEntries() {
        val privateMessageEmoji = "message_body_private_emoji"
        val privateGenericName = "generic_private_name"
        val html = """
            <html><body>
              <article data-qa="message_container">
                <div role="group">
                  <button type="button" aria-pressed="false" aria-label="2 reactions">
                    <img data-qa="emoji"
                         data-stringify-type="emoji"
                         data-stringify-emoji=":thumbsup:"
                         width="16" height="16" />
                  </button>
                </div>
                <div data-qa="message_content">
                  <img data-qa="emoji"
                       data-stringify-type="emoji"
                       data-stringify-emoji="$privateMessageEmoji"
                       width="16" height="16" />
                </div>
              </article>
              <div role="dialog">
                <button type="button" role="gridcell" data-qa="emoji_list_item"
                        data-name="sparkles"></button>
                <button type="button" role="gridcell" data-qa="other_item"
                        data-name="$privateGenericName"></button>
              </div>
              <div data-name="unrelated_value">unrelated</div>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                val serialized = SlackUiInventorySnapshot.capture(page, "T0CJ373PAR1").toString()

                assertContains(serialized, "\"data-stringify-emoji\":\"thumbsup\"")
                assertContains(serialized, "\"data-name\":\"sparkles\"")
                assertContains(serialized, "\"ariaPressed\":\"false\"")
                assertFalse(serialized.contains(privateMessageEmoji))
                assertFalse(serialized.contains(privateGenericName))
                assertFalse(serialized.contains("\"data-name\":\"unrelated_value\""))
            } finally {
                browser.close()
            }
        }
    }

}