package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.SendMessageCommand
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
    ): String {
        val draft = initialDraft
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val ariaDisabledAttribute = ariaDisabled?.let { " aria-disabled=\"$it\"" }.orEmpty()
        val parentAriaDisabledAttribute = parentAriaDisabled?.let { " aria-disabled=\"$it\"" }.orEmpty()
        val composer = """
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
        val duplicate = if (duplicateComposer) composer else ""
        val sendResultCount = if (duplicateSendResults) 2 else 1
        val peerDisplayStyle = if (peerVisible) "" else " style=\"display:none\""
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
                <h2 data-sphinx="conversation-title">Sphinx Tester</h2>
                <div data-qa="messages"></div>
                $composer
                $duplicate
                <script>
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
