package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class PlaywrightSlackUiMessageSenderTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("TMOCK123"),
        displayName = "Sphinx Mock",
    )

    @Test
    fun `sends exact approved body once in the already open matching DM`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val body = "Approved text — preserve punctuation & exact bytes."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-test-1",
                ),
            ) { null }

            val success = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, success.value.message.body)
            assertEquals("1795560000.123456", success.value.message.reference.id.value)
            assertEquals("DMOCK123", success.value.message.reference.conversation.id.value)
            assertEquals("UMARIUSZ", success.value.message.author.id.value)
            assertEquals(
                "https://sphinx-lab.slack.com/archives/DMOCK123/p1795560000123456",
                success.value.message.permalink,
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends to a group DM only when the complete roster and G-scoped composer match`() = runBlocking {
        val members = listOf("UMARIUSZ", "UPEER001", "UPEER002")
        val session = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Approved group message — exact identity and body."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.GroupDirectMessage(
                        workspace = workspace,
                        conversationId = ConversationId("GMOCK123"),
                        memberIds = members.map(::UserId).toSet(),
                    ),
                    body = body,
                    requestId = "group-dm-send-test-1",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("GMOCK123", sent.value.message.reference.conversation.id.value)
            assertEquals(ConversationKind.GROUP_DIRECT_MESSAGE, sent.value.message.reference.conversation.kind)
            assertEquals("UMARIUSZ", sent.value.message.author.id.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM name selector is bound to the exact active G heading`() = runBlocking {
        val members = listOf("UMARIUSZ", "UPEER001", "UPEER002")
        val accepted = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
            groupTitle = "Sphinx Engineering",
        )
        try {
            accepted.source.readSnapshotsNow()
            val sent = accepted.source.sendFromActiveConversation(groupCommand(members, "Sphinx Engineering")) { null }
            assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(sent)
        } finally {
            accepted.close()
        }

        val mismatched = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
            groupTitle = "Different Group",
        )
        try {
            mismatched.source.readSnapshotsNow()
            val result = mismatched.source.sendFromActiveConversation(groupCommand(members, "Sphinx Engineering")) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            mismatched.close()
        }
    }
    @Test
    fun `group DM fails closed when roster count is incomplete or member set changes`() = runBlocking {
        val members = listOf("UMARIUSZ", "UPEER001", "UPEER002")
        val incomplete = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
            groupMemberCount = 4,
        )
        try {
            incomplete.source.readSnapshotsNow()
            val command = groupCommand(members)
            val result = incomplete.source.sendFromActiveConversation(command) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            incomplete.close()
        }

        val changing = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
            changeGroupMemberOnFill = true,
        )
        try {
            changing.source.readSnapshotsNow()
            val result = changing.source.sendFromActiveConversation(groupCommand(members)) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            changing.close()
        }
    }

    @Test
    fun `group DM fails closed when the composer is owned by a different G conversation`() = runBlocking {
        val members = listOf("UMARIUSZ", "UPEER001", "UPEER002")
        val session = session(
            conversationId = "GMOCK123",
            conversationKind = "mpim",
            groupMembers = members,
            groupComposerConversationId = "GOTHER123",
        )
        try {
            session.source.readSnapshotsNow()
            val result = session.source.sendFromActiveConversation(groupCommand(members)) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            session.close()
        }
    }

    private fun groupCommand(members: List<String>, groupName: String? = null) = SendMessageCommand(
        destination = MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId("GMOCK123"),
            memberIds = members.map(::UserId).toSet(),
            displayName = groupName,
            groupName = groupName,
        ),
        body = "Approved test group message",
        requestId = "group-dm-send-test",
    )
    @Test
    fun `sends a thread reply through the canonical Threads card and verifies it under the exact root`() = runBlocking {
        val session = threadSession()
        try {
            // Boot the dedicated fixture-backed browser, then prove the baseline root is readable.
            session.source.readSnapshotsNow()
            val rootTimestamp = "1794935682.674949"
            val baseline = session.source.readThreadsViewNow()
            assertEquals(
                rootTimestamp,
                baseline?.entries?.single { it.conversationId == "C0CK3QVB8AC" && it.rootMessageTs == rootTimestamp }
                    ?.rootMessageTs,
            )

            val body = "Verified thread reply — exact text & punctuation."
            val command = threadCommand(body, "thread-reply-playwright-1")
            var authorizationChecks = 0
            var confirmedCallbacks = 0

            val result = session.source.sendFromActiveConversation(
                command = command,
                authorizeImmediatelyBeforeClick = {
                    authorizationChecks++
                    null
                },
                onMessageConfirmed = {
                    confirmedCallbacks++
                },
            )

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("1794935800.123456", sent.value.message.reference.id.value)
            assertEquals("C0CK3QVB8AC", sent.value.message.reference.conversation.id.value)
            assertEquals("UMARIUSZ", sent.value.message.author.id.value)
            assertEquals(1, authorizationChecks)
            assertEquals(1, confirmedCallbacks)

            val after = session.source.readThreadsViewNow()
            val afterRoot = after?.entries?.single {
                it.conversationId == "C0CK3QVB8AC" && it.rootMessageTs == rootTimestamp
            }
            assertEquals("1794935800.123456", afterRoot?.latestReply?.messageId)
            assertEquals("UMARIUSZ", afterRoot?.latestReply?.senderId)
            assertEquals(body, afterRoot?.latestReply?.text)
        } finally {
            session.close()
        }
    }

    @Test
    fun `runs the confirmed-message callback once with the provider message identity`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()
            var confirmed: dev.mariusz.sphinx.domain.SentMessage? = null

            val result = session.source.sendFromActiveConversation(
                command(),
                authorizeImmediatelyBeforeClick = { null },
                onMessageConfirmed = { sent -> confirmed = sent },
            )

            val success = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(success.value.message.reference.id, confirmed?.message?.reference?.id)
            assertEquals(success.value.message.author.id, confirmed?.message?.author?.id)
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends from the already open channel only when the route and composer match`() = runBlocking {
        val session = session(conversationId = "CMOCK123", conversationKind = "channel")
        try {
            session.source.readSnapshotsNow()

            val body = "Channel message approved by the operator"
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.Channel(workspace, ConversationId("CMOCK123"), "#sphinx-playground"),
                    body = body,
                    requestId = "manual-channel-send-test",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("CMOCK123", sent.value.message.reference.conversation.id.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not click when aria-disabled is true even if the native button is enabled`() = runBlocking {
        val session = session(ariaDisabled = "true")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_SEND_CONTROL_DISABLED", error.code)
            assertEquals(false, error.retryable)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not click when aria-disabled is missing or unknown`() = runBlocking {
        val session = session(ariaDisabled = null)
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_SEND_CONTROL_DISABLED", error.code)
            assertEquals(false, error.retryable)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not click when an ancestor disables the send toolbar`() = runBlocking {
        val session = session(parentAriaDisabled = "true")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_SEND_CONTROL_DISABLED", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun `a final outbound denial prevents the only send click`() = runBlocking {
        val session = session()
        var authorizationChecks = 0
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) {
                authorizationChecks++
                ConnectorError.OutboundDenied(
                    canonicalAddress = "slack://TMOCK123/user/UTESTER01",
                    reason = "NO_MATCH",
                    policyVersion = 2,
                )
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)
            assertEquals("NO_MATCH", denied.reason)
            assertEquals(1, authorizationChecks)

            val snapshotsAfterDeniedSend = session.source.readSnapshotsNow()
            assertFalse(
                snapshotsAfterDeniedSend.any { it.text == command().body },
                "A final outbound denial must not create a Slack message",
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a direct message whose captured peer does not match the approved destination`() = runBlocking {
        val session = session(peerId = "UOTHER01")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NOT_CONFIRMED", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a matching but hidden DM peer identity`() = runBlocking {
        val session = session(peerVisible = false)
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NOT_CONFIRMED", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not overwrite a pre existing composer draft`() = runBlocking {
        val session = session(initialDraft = "operator's existing draft")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_COMPOSER_NOT_EMPTY", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not retry when one click produces an ambiguous UI result`() = runBlocking {
        val session = session(duplicateSendResults = true)
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SEND_OUTCOME_AMBIGUOUS", error.code)
            assertEquals(false, error.retryable)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses ambiguous duplicate composer groups`() = runBlocking {
        val session = session(duplicateComposer = true)
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_COMPOSER_NOT_UNIQUE", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun `final outbound denial prevents a thread reply click and leaves no new reply`() = runBlocking {
        val session = threadSession()
        try {
            session.source.readSnapshotsNow()
            val rootTimestamp = "1794935682.674949"
            val baseline = session.source.readThreadsViewNow()
            val baselineReplyId = baseline?.entries?.single {
                it.conversationId == "C0CK3QVB8AC" && it.rootMessageTs == rootTimestamp
            }?.latestReply?.messageId
            assertEquals("1794935694.518399", baselineReplyId)

            var authorizationChecks = 0
            var confirmedCallbacks = 0
            val result = session.source.sendFromActiveConversation(
                command = threadCommand("This must not be sent", "thread-reply-denied-1"),
                authorizeImmediatelyBeforeClick = {
                    authorizationChecks++
                    ConnectorError.OutboundDenied(
                        canonicalAddress = "slack://T0CJ373PAR1/channel/C0CK3QVB8AC",
                        reason = "NO_MATCH",
                        policyVersion = 2,
                    )
                },
                onMessageConfirmed = { confirmedCallbacks++ },
            )

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertIs<ConnectorError.OutboundDenied>(failure.error)
            assertEquals(1, authorizationChecks)
            assertEquals(0, confirmedCallbacks)

            val after = session.source.readThreadsViewNow()
            val afterReplyId = after?.entries?.single {
                it.conversationId == "C0CK3QVB8AC" && it.rootMessageTs == rootTimestamp
            }?.latestReply?.messageId
            assertEquals(baselineReplyId, afterReplyId, "A final authorization denial must not create a thread reply.")
        } finally {
            session.close()
        }
    }

    private val threadWorkspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T0CJ373PAR1"),
        displayName = "Sphinx Lab",
    )

    private fun threadCommand(
        body: String,
        requestId: String,
    ): SendMessageCommand {
        val rootTimestamp = "1794935682.674949"
        val conversation = ScopedConversationReference(
            workspace = threadWorkspace,
            id = ConversationId("C0CK3QVB8AC"),
            kind = ConversationKind.PUBLIC_CHANNEL,
            displayName = "#ventures-engineering",
        )
        return SendMessageCommand(
            destination = MessagingDestination.Channel(
                workspace = threadWorkspace,
                conversationId = ConversationId("C0CK3QVB8AC"),
                displayName = "#ventures-engineering",
            ),
            body = body,
            thread = ThreadReference(
                rootMessage = MessageReference(
                    conversation = conversation,
                    id = MessageId(rootTimestamp),
                ),
            ),
            requestId = requestId,
        )
    }

    private fun threadSession(): Session {
        val directory = Files.createTempDirectory("sphinx-slack-thread-send-test")
        val fixture = directory.resolve("threads.html")
        var html = Files.readString(
            Path.of(
                requireNotNull(
                    javaClass.getResource("/slack/fixtures/sphinx-lab-global-threads-app-host.html"),
                ).toURI(),
            ),
        ).replace("\r\n", "\n")

        // The global Threads capture intentionally has no workspace sidebar. The
        // source's shared browser bootstrap performs an ordinary observation scan,
        // so add one inert, read-state-confirmed channel row outside every Threads
        // role=list. This boots the fixture without changing the Threads DOM evidence
        // used by the reply resolver.
        html = html.replace(
            "<body>",
            """<body>
              <nav aria-label="Workspace conversations">
                <a data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="C0CK3QVB8AC"
                   data-qa-channel-sidebar-channel-type="channel"
                   data-read-state="read"
                   href="/client/T0CJ373PAR1/C0CK3QVB8AC">#ventures-engineering</a>
              </nav>""",
        )

        // The live capture has the composer/editor but the passive source fixture omits the Send control.
        // Add the exact observed control to each reply_container and make the editable surface explicit.
        html = html.replace(
            """<div role="textbox" data-team-id="T0CJ373PAR1"></div>""",
            """<div role="textbox" contenteditable="true" data-team-id="T0CJ373PAR1"></div>""",
        )
        val composerEnd = """      </div>
    </div>
  </div>"""
        val composerEndWithSend = """      </div>
      <button type="button" data-qa="texty_send_button" aria-label="Send message"
              aria-disabled="true">Send</button>
    </div>
  </div>"""
        html = html.replace(composerEnd, composerEndWithSend)

        // Slack mirrors the selected composer in a separate, one-thread detail list.
        val detailPane = """
            <aside id="thread-detail-pane">
              <div role="list" style="min-height:2px">
                <div role="listitem" data-qa="virtual-list-item" style="min-height:2px">
                  <div data-qa="reply_container">
                    <div data-qa="message_input" data-channel-id="C0CK3QVB8AC"
                         data-thread-ts="1794935682.674949">
                      <div role="textbox" contenteditable="true" data-team-id="T0CJ373PAR1"></div>
                    </div>
                    <button type="button" data-qa="texty_send_button" aria-label="Send message"
                            aria-disabled="true">Send</button>
                  </div>
                </div>
              </div>
            </aside>
        """.trimIndent()
        val styleAndBehavior = """
            <style>
              [role='list'], [role='listitem'], [data-qa='reply_container'],
              [data-qa='message_input'], [data-qa='message_input'] [contenteditable='true'],
              button[data-qa='texty_send_button'] {
                display: block;
                min-height: 2px;
                min-width: 2px;
              }
            </style>
            <script>
              const inputs = Array.from(document.querySelectorAll("[data-qa='message_input']"));
              for (const input of inputs) {
                const editor = input.querySelector("[contenteditable='true']");
                editor.addEventListener("input", () => {
                  const rootTs = input.getAttribute("data-thread-ts");
                  const body = editor.innerText;
                  for (const mirror of inputs) {
                    if (mirror.getAttribute("data-thread-ts") !== rootTs) continue;
                    const mirrorEditor = mirror.querySelector("[contenteditable='true']");
                    if (mirrorEditor !== editor) mirrorEditor.textContent = body;
                    const send = mirror.closest("[data-qa='reply_container']")
                      .querySelector("button[data-qa='texty_send_button']");
                    send.setAttribute("aria-disabled", body.length > 0 ? "false" : "true");
                  }
                });
              }
              document.querySelectorAll("button[data-qa='texty_send_button']").forEach(button => {
                button.addEventListener("click", () => {
                  const replyContainer = button.closest("[data-qa='reply_container']");
                  const input = replyContainer.querySelector("[data-qa='message_input']");
                  const rootTs = input.getAttribute("data-thread-ts");
                  const body = input.querySelector("[contenteditable='true']").innerText;
                  if (!body) return;

                  const row = document.createElement("div");
                  row.setAttribute("role", "listitem");
                  row.setAttribute("data-qa", "virtual-list-item");
                  const message = document.createElement("div");
                  message.setAttribute("role", "presentation");
                  message.setAttribute("data-qa", "message_container");
                  message.setAttribute("data-msg-ts", "1794935800.123456");
                  message.setAttribute("data-msg-channel-id", "C0CK3QVB8AC");
                  const author = document.createElement("button");
                  author.setAttribute("data-qa", "message_sender_name");
                  author.setAttribute("data-message-sender", "UMARIUSZ");
                  author.textContent = "Operator";
                  const content = document.createElement("div");
                  content.setAttribute("data-qa", "message_content");
                  content.textContent = body;
                  const time = document.createElement("a");
                  time.setAttribute("data-ts", "1794935800.123456");
                  time.setAttribute("href", "/archives/C0CK3QVB8AC/p1794935800123456");
                  time.textContent = "time";
                  message.append(author, content, time);
                  row.append(message);
                  const composerRow = button.closest("[role='listitem']");
                  composerRow.parentElement.insertBefore(row, composerRow);

                  for (const mirror of inputs) {
                    if (mirror.getAttribute("data-thread-ts") !== rootTs) continue;
                    mirror.querySelector("[contenteditable='true']").textContent = "";
                    mirror.closest("[data-qa='reply_container']")
                      .querySelector("button[data-qa='texty_send_button']")
                      .setAttribute("aria-disabled", "true");
                  }
                });
              });
            </script>
        """.trimIndent()
        html = html.replace(
            "</body>",
            "$detailPane\n$styleAndBehavior\n</body>",
        )
        Files.writeString(fixture, html)

        val selectors = SlackDomSelectors(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationTitle = "[data-sphinx='conversation-title']",
            messageContainers = "[data-qa='message_container']",
            messageIdAttribute = "data-msg-ts",
            messageConversationIdAttribute = "data-msg-channel-id",
            messageText = "[data-qa='message_content']",
            senderName = "[data-qa='message_sender_name']",
            senderIdSelector = "[data-qa='message_sender_name']",
            senderIdAttribute = "data-message-sender",
            timestampSelector = "[data-ts]",
            timestampAttribute = "data-ts",
            permalinkSelector = "a[data-ts][href*='/archives/']",
            mentionTargetSelector = "[data-member-id]",
            mentionTargetAttribute = "data-member-id",
            threads = SlackThreadsDomSelectors(),
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Lab",
                workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
                workspaceId = "T0CJ373PAR1",
                currentUserId = "UMARIUSZ",
                profileDirectory = directory.resolve("profile"),
                cursorFile = directory.resolve("cursor.json"),
                selectors = selectors,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                headless = true,
                navigationTimeoutMillis = 2_000.0,
                threadRepliesEnabled = true,
            ),
        )
        return Session(source, directory)
    }

    private fun command() = SendMessageCommand(
        destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
        body = "Approved test message",
        requestId = "manual-send-test",
    )

    private fun session(
        conversationId: String = "DMOCK123",
        conversationKind: String = "im",
        ariaDisabled: String? = "false",
        parentAriaDisabled: String? = null,
        peerId: String = "UTESTER01",
        peerVisible: Boolean = true,
        initialDraft: String = "",
        duplicateComposer: Boolean = false,
        duplicateSendResults: Boolean = false,
        groupMembers: List<String>? = null,
        groupMemberCount: Int? = null,
        groupComposerConversationId: String? = null,
        changeGroupMemberOnFill: Boolean = false,
        groupTitle: String? = null,
    ): Session {
        val directory = Files.createTempDirectory("sphinx-slack-ui-send-test")
        val fixture = directory.resolve("dm.html")
        Files.writeString(
            fixture,
            fixtureHtml(
                conversationId = conversationId,
                conversationKind = conversationKind,
                ariaDisabled = ariaDisabled,
                parentAriaDisabled = parentAriaDisabled,
                peerId = peerId,
                peerVisible = peerVisible,
                initialDraft = initialDraft,
                duplicateComposer = duplicateComposer,
                duplicateSendResults = duplicateSendResults,
                groupMembers = groupMembers,
                groupMemberCount = groupMemberCount,
                groupComposerConversationId = groupComposerConversationId ?: conversationId,
                changeGroupMemberOnFill = changeGroupMemberOnFill,
                groupTitle = groupTitle,
            ),
        )
        val selectors = SlackDomSelectors(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationTitle = "[data-sphinx='conversation-title']",
            messageContainers = "[data-qa='message_container']",
            messageIdAttribute = "data-msg-ts",
            messageConversationIdAttribute = "data-msg-channel-id",
            messageText = "[data-qa='message_content']",
            senderName = "[data-qa='message_sender_name']",
            senderIdSelector = "[data-qa='message_sender_name']",
            senderIdAttribute = "data-message-sender",
            timestampSelector = "[data-ts]",
            timestampAttribute = "data-ts",
            permalinkSelector = "a[href*='/archives/']",
            conversationReadStateAttribute = "data-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
            mentionTargetSelector = "[data-member-id]",
            mentionTargetAttribute = "data-member-id",
            sendComposerRootSelector = "[role='group']",
            sendComposerSelector = "[data-qa='message_input'][data-channel-id]",
            sendComposerConversationIdAttribute = "data-channel-id",
            sendComposerEditorSelector = "[role='textbox'][contenteditable='true']",
            sendButtonSelector = "button[aria-label]",
            sendButtonLabelAttribute = "aria-label",
            sendButtonExactLabels = listOf("Send", "Send message", "Send now"),
            directMessagePeerRowSelector = "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']",
            directMessagePeerMemberSelector = "[data-member-id]",
            directMessagePeerMemberIdAttribute = "data-member-id",
            groupDirectMessages = groupMembers?.let {
                SlackGroupDirectMessageDomSelectors(
                    memberListSelector = "[data-qa='group-member-list']",
                    memberCountAttribute = "data-member-count",
                    memberSelector = "[data-group-member]",
                    memberIdAttribute = "data-member-id",
                    conversationTitleSelector = groupTitle?.let { "[data-sphinx='group-title']" },
                    composerRootSelector = "[data-qa='group-composer-root']",
                    composerSelector = "[data-qa='group-message-input'][data-channel-id]",
                    composerConversationIdAttribute = "data-channel-id",
                    composerEditorSelector = "[role='textbox'][contenteditable='true']",
                    sendButtonSelector = "button[aria-label]",
                    sendButtonLabelAttribute = "aria-label",
                    sendButtonExactLabels = listOf("Send"),
                )
            },
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/TMOCK123",
                workspaceId = "TMOCK123",
                currentUserId = "UMARIUSZ",
                profileDirectory = directory.resolve("profile"),
                cursorFile = directory.resolve("cursor.json"),
                selectors = selectors,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                headless = true,
                navigationTimeoutMillis = 2_000.0,
            ),
        )
        return Session(source, directory)
    }

    private data class Session(
        val source: PlaywrightSlackMessageSource,
        val directory: Path,
    ) : AutoCloseable {
        override fun close() {
            source.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun fixtureHtml(
        conversationId: String,
        conversationKind: String,
        ariaDisabled: String?,
        parentAriaDisabled: String?,
        peerId: String,
        peerVisible: Boolean,
        initialDraft: String,
        duplicateComposer: Boolean,
        duplicateSendResults: Boolean,
        groupMembers: List<String>?,
        groupMemberCount: Int?,
        groupComposerConversationId: String,
        changeGroupMemberOnFill: Boolean,
        groupTitle: String?,
    ): String {
        val draft = initialDraft
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val ariaDisabledAttribute = ariaDisabled?.let { " aria-disabled=\"$it\"" }.orEmpty()
        val parentAriaDisabledAttribute = parentAriaDisabled?.let { " aria-disabled=\"$it\"" }.orEmpty()
        val memberRows = groupMembers.orEmpty().joinToString("") { id ->
            "<span data-group-member data-member-id=\"$id\">$id</span>"
        }
        val groupMemberList = groupMembers?.let { members ->
            "<div data-qa=\"group-member-list\" data-member-count=\"${groupMemberCount ?: members.size}\">$memberRows</div>"
        }.orEmpty()
        val genericComposer = """
            <div role="group" aria-label="Slack composer"$parentAriaDisabledAttribute>
              <div data-buttons="true">
                <div data-qa="message_input" data-channel-id="$conversationId" data-message-input="true">
                  <div role="textbox" contenteditable="true">$draft</div>
                </div>
              </div>
              <div role="toolbar">
                <button type="button" aria-label="Send"$ariaDisabledAttribute>Send</button>
              </div>
            </div>
        """.trimIndent()
        val groupComposer = """
            <div data-qa="group-composer-root"$parentAriaDisabledAttribute>
              <div data-qa="group-message-input" data-channel-id="$groupComposerConversationId">
                <div role="textbox" contenteditable="true">$draft</div>
              </div>
              <div role="toolbar">
                <button type="button" aria-label="Send"$ariaDisabledAttribute>Send</button>
              </div>
            </div>
        """.trimIndent()
        val composer = if (groupMembers == null) genericComposer else groupComposer
        val duplicate = if (duplicateComposer) composer else ""
        val sendResultCount = if (duplicateSendResults) 2 else 1
        val peerDisplayStyle = if (peerVisible) "" else " style=\"display:none\""
        val groupTitleMarkup = groupTitle?.let { "<h2 data-sphinx=\"group-title\">$it</h2>" }.orEmpty()
        return """
            <!doctype html>
            <html lang="en">
              <head><meta charset="utf-8"><title>Sphinx DM fixture</title></head>
              <body>
                <div data-sphinx-current-route="/client/TMOCK123/$conversationId"></div>
                <nav>
                  <a data-qa="channel-sidebar-channel"
                     data-qa-channel-sidebar-channel-id="$conversationId"
                     data-qa-channel-sidebar-channel-type="$conversationKind"
                     data-read-state="read"
                     href="#/client/TMOCK123/$conversationId">Sphinx Tester</a>
                </nav>
                <div role="list">
                  <div role="listitem" data-qa="virtual-list-item" data-item-key="0000000000.000001">
                    <a data-member-id="$peerId"$peerDisplayStyle>Sphinx Tester</a>
                  </div>
                </div>
                $groupMemberList
                $groupTitleMarkup
                <h2 data-sphinx="conversation-title">Sphinx Tester</h2>
                <div data-qa="messages"></div>
                $composer
                $duplicate
                <script>
                  if ($changeGroupMemberOnFill) {
                    const editor = document.querySelector('[data-qa="group-message-input"] [role="textbox"]');
                    editor?.addEventListener('input', () => {
                      document.querySelector('[data-group-member]')?.setAttribute('data-member-id', 'UCHANGED01');
                    }, { once: true });
                  }
                  document.querySelectorAll('button[aria-label="Send"]').forEach(button => {
                    button.addEventListener('click', () => {
                      const body = document.querySelector('[role="textbox"]').innerText;
                      const resultCount = $sendResultCount;
                      for (let index = 0; index < resultCount; index += 1) {
                        const message = document.createElement('div');
                        message.setAttribute('data-qa', 'message_container');
                        message.setAttribute('data-msg-ts', '1795560000.123456');
                        message.setAttribute('data-msg-channel-id', '$conversationId');

                        const author = document.createElement('button');
                        author.setAttribute('data-qa', 'message_sender_name');
                        author.setAttribute('data-message-sender', 'UMARIUSZ');
                        author.textContent = 'Operator';
                        const text = document.createElement('div');
                        text.setAttribute('data-qa', 'message_content');
                        text.textContent = body;
                        const time = document.createElement('time');
                        time.setAttribute('data-ts', '1795560000.123456');
                        const permalink = document.createElement('a');
                        permalink.setAttribute('href', '/archives/$conversationId/p1795560000123456');
                        message.append(author, text, time, permalink);
                        document.querySelector('[data-qa="messages"]').append(message);
                      }
                      document.querySelector('[role="textbox"]').innerText = '';
                    });
                  });
                </script>
              </body>
            </html>
        """.trimIndent()
    }
}
