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
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
    fun `finds and opens an unopened DM by exact user identity before sending`() = runBlocking {
        val session = session(conversationId = "CMOCK123", conversationKind = "channel", userSearchConfigured = true)
        try {
            session.source.readSnapshotsNow()
            val body = "Message to a user whose DM was not open."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-unopened-dm",
                ),
            ) { null }
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("DMOCK456", sent.value.message.reference.conversation.id.value)
            val snapshots = session.source.readSnapshotsNow()
            assertEquals(1, snapshots.count { it.conversationId == "DMOCK456" && it.text == body })
            assertFalse(snapshots.any { it.conversationId == "CMOCK123" && it.text == body })
        } finally {
            session.close()
        }
    }
    @Test
    fun `finds and opens an unopened DM by exact Slack user ID`() = runBlocking {
        val session = session(conversationId = "CMOCK123", conversationKind = "channel", userSearchConfigured = true)
        try {
            session.source.readSnapshotsNow()
            val body = "Message found by canonical Slack user ID."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), null),
                    body = body,
                    requestId = "manual-send-unopened-dm-by-id",
                ),
            ) { null }
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("DMOCK456", sent.value.message.reference.conversation.id.value)
            assertEquals(1, session.source.readSnapshotsNow().count { it.conversationId == "DMOCK456" && it.text == body })
        } finally {
            session.close()
        }
    }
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
    fun `channel display-name allowlist is revalidated against the exact active title`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            conversationTitle = "sphinx-playground",
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Channel display-name authorization"
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.Channel(
                        workspace = workspace,
                        conversationId = ConversationId("CMOCK123"),
                        displayName = "sphinx-playground",
                    ),
                    body = body,
                    requestId = "channel-display-name-allowlist",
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
    fun `group DM display-name allowlist is revalidated against the exact active title`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            conversationTitle = "QA Triage",
            directMessagePeerSelectorsConfigured = false,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Group display-name authorization"
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.GroupDirectMessage(
                        workspace = workspace,
                        conversationId = ConversationId("CMOCK123"),
                        displayName = "QA Triage",
                    ),
                    body = body,
                    requestId = "group-display-name-allowlist",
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
    fun `DM display-name mismatch blocks sending before the provider click`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()
            val body = "Must not be sent to a different display name"
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(
                        workspace = workspace,
                        userId = UserId("UTESTER01"),
                        displayName = "Different Person",
                    ),
                    body = body,
                    requestId = "dm-display-name-mismatch",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertEquals("SLACK_SEND_TARGET_NOT_CONFIRMED", (failure.error as ConnectorError.Failed).code)
            assertTrue(session.source.readSnapshotsNow().none { it.text == body })
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends an actual Slack mention by selecting the exact user ID from autocomplete`() = runBlocking {
        val session = session(mentionConfigured = true)
        try {
            session.source.readSnapshotsNow()
            val target = MessagingDestination.User(
                workspace = workspace,
                userId = UserId("UTESTER01"),
                displayName = "Sphinx Tester",
            )
            val mention = UserReference(
                workspace = workspace,
                id = UserId("UPEER001"),
                displayName = "Marcu Tester",
            )
            val command = SendMessageCommand(
                destination = target,
                body = "Hey {{@UPEER001}}!",
                requestId = "outbound-exact-mention",
                mentions = listOf(mention),
            )

            val result = session.source.sendFromActiveConversation(command) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals("Hey @Marcu Tester!", sent.value.message.body)
            val snapshot = session.source.readSnapshotsNow().single { it.conversationId == "DMOCK123" && it.text == "Hey @Marcu Tester!" }
            assertEquals(setOf("UPEER001"), snapshot.mentionedUserIds)
        } finally {
            session.close()
        }
    }

    @Test
    fun `fails closed when the requested mention user is absent from Slack autocomplete`() = runBlocking {
        val session = session(mentionConfigured = true, mentionSuggestionUserId = "UOTHER001")
        try {
            session.source.readSnapshotsNow()
            val command = SendMessageCommand(
                destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                body = "Hey {{@UPEER001}}!",
                requestId = "outbound-mention-user-missing",
                mentions = listOf(UserReference(workspace, UserId("UPEER001"), "Marcu Tester")),
            )

            val result = session.source.sendFromActiveConversation(command) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertEquals("SLACK_MENTION_TARGET_NOT_CONFIRMED", assertIs<ConnectorError.Failed>(failure.error).code)
            assertTrue(session.source.readSnapshotsNow().none { it.text == "Hey @Marcu Tester!" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `fails closed when Slack autocomplete has duplicate exact mention candidates`() = runBlocking {
        val session = session(mentionConfigured = true, duplicateMentionSuggestions = true)
        try {
            session.source.readSnapshotsNow()
            val command = SendMessageCommand(
                destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                body = "Hey {{@UPEER001}}!",
                requestId = "outbound-mention-user-ambiguous",
                mentions = listOf(UserReference(workspace, UserId("UPEER001"), "Marcu Tester")),
            )

            val result = session.source.sendFromActiveConversation(command) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertEquals("SLACK_MENTION_TARGET_NOT_CONFIRMED", assertIs<ConnectorError.Failed>(failure.error).code)
            assertTrue(session.source.readSnapshotsNow().none { it.text == "Hey @Marcu Tester!" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `fails closed when an @mention is requested without a captured autocomplete profile`() = runBlocking {
        val session = session(mentionConfigured = false)
        try {
            session.source.readSnapshotsNow()
            val command = SendMessageCommand(
                destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                body = "Hey {{@UPEER001}}!",
                requestId = "outbound-mention-no-selectors",
                mentions = listOf(UserReference(workspace, UserId("UPEER001"), "Marcu Tester")),
            )

            val result = session.source.sendFromActiveConversation(command) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertEquals("SLACK_MENTION_TARGET_NOT_CONFIRMED", assertIs<ConnectorError.Failed>(failure.error).code)
            assertTrue(session.source.readSnapshotsNow().none { it.text == "Hey @Marcu Tester!" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends an exact approved message to a group DM using the complete captured member set`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            directMessagePeerSelectorsConfigured = false,
        )
        try {
            session.source.readSnapshotsNow()
            assertEquals(true, session.source.supportsManualSend)
            assertEquals(true, session.source.supportsGroupDirectMessageSend)

            val body = "Approved group message — preserve exact text."
            val destination = groupDestination(
                participants = listOf(
                    UserReference(workspace, UserId("UMARIUSZ"), "Operator"),
                    UserReference(workspace, UserId("UPEER001"), "Peer one"),
                    UserReference(workspace, UserId("UPEER002"), "Peer two"),
                ),
            )
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = destination,
                    body = body,
                    requestId = "manual-group-send-test",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("CMOCK123", sent.value.message.reference.conversation.id.value)
            assertEquals("1795560000.123456", sent.value.message.reference.id.value)
            assertEquals("UMARIUSZ", sent.value.message.author.id.value)
            assertEquals(
                1,
                session.source.readSnapshotsNow().count { it.conversationId == "CMOCK123" && it.text == body },
                "The group composer must produce exactly one message in the approved conversation",
            )
        } finally {
            session.close()
        }
    }


    @Test
    fun `one-to-one DM send still fails closed when its peer identity selectors are absent`() = runBlocking {
        val session = session(directMessagePeerSelectorsConfigured = false)
        try {
            session.source.readSnapshotsNow()
            assertEquals(true, session.source.supportsManualSend)

            val result = session.source.sendFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(session.source.readSnapshotsNow().any { it.text == command().body })
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends to an exact group DM without the optional participant selector profile`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            groupDmSelectorsConfigured = false,
        )
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsManualSend)
            assertTrue(session.source.supportsGroupDirectMessageSend)

            val body = "Canonical group conversation send without optional member metadata."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = groupDestination(),
                    body = body,
                    requestId = "manual-group-send-canonical-id",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("CMOCK123", sent.value.message.reference.conversation.id.value)
            assertEquals(
                1,
                session.source.readSnapshotsNow().count { it.conversationId == "CMOCK123" && it.text == body },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM send fails closed when explicit participants lack membership evidence`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            groupDmSelectorsConfigured = false,
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = groupDestination(
                        participants = listOf(
                            UserReference(workspace, UserId("UMARIUSZ"), "Operator"),
                            UserReference(workspace, UserId("UPEER001"), "Peer one"),
                            UserReference(workspace, UserId("UPEER002"), "Peer two"),
                        ),
                    ),
                    body = "Must not send without verifying the supplied member set",
                    requestId = "manual-group-send-explicit-members-no-evidence",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(
                session.source.readSnapshotsNow().any {
                    it.text == "Must not send without verifying the supplied member set"
                },
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM send fails closed when the captured header is bound to another conversation`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            groupDmParticipantsConversationId = "COTHER123",
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = groupDestination(),
                    body = "Must not be sent to a different group",
                    requestId = "manual-group-send-wrong-header",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(session.source.readSnapshotsNow().any { it.text == "Must not be sent to a different group" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM send fails closed when the explicit member count does not match visible members`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
            groupDmDeclaredParticipantCount = 4,
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = groupDestination(),
                    body = "Must not be sent with incomplete membership",
                    requestId = "manual-group-send-incomplete-members",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(session.source.readSnapshotsNow().any { it.text == "Must not be sent with incomplete membership" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM send fails closed when the approved participant set differs from the captured header`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "mpim",
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = groupDestination(
                        participants = listOf(
                            UserReference(workspace, UserId("UMARIUSZ"), "Operator"),
                            UserReference(workspace, UserId("UPEER001"), "Peer one"),
                            UserReference(workspace, UserId("UPEER999"), "Wrong peer"),
                        ),
                    ),
                    body = "Must not be sent to a different membership",
                    requestId = "manual-group-send-membership-mismatch",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(session.source.readSnapshotsNow().any { it.text == "Must not be sent to a different membership" })
        } finally {
            session.close()
        }
    }

    private fun groupDestination(
        participants: List<UserReference>? = null,
    ) = MessagingDestination.GroupDirectMessage(
        workspace = workspace,
        conversationId = ConversationId("CMOCK123"),
        displayName = "Sphinx test group",
        participants = participants,
    )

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
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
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
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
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
        conversationTitle: String = "Sphinx Tester",
        ariaDisabled: String? = "false",
        parentAriaDisabled: String? = null,
        peerId: String = "UTESTER01",
        peerVisible: Boolean = true,
        initialDraft: String = "",
        duplicateComposer: Boolean = false,
        duplicateSendResults: Boolean = false,
        directMessagePeerSelectorsConfigured: Boolean = true,
        groupDmSelectorsConfigured: Boolean = true,
        groupDmParticipantsConversationId: String = conversationId,
        groupDmDeclaredParticipantCount: Int = 3,
        groupDmParticipantIds: List<String> = listOf("UMARIUSZ", "UPEER001", "UPEER002"),
        userSearchConfigured: Boolean = false,
        mentionConfigured: Boolean = false,
        duplicateMentionSuggestions: Boolean = false,
        mentionSuggestionUserId: String = "UPEER001",
    ): Session {
        val directory = Files.createTempDirectory("sphinx-slack-ui-send-test")
        val fixture = directory.resolve("dm.html")
        Files.writeString(
            fixture,
            fixtureHtml(
                conversationId = conversationId,
                conversationKind = conversationKind,
                conversationTitle = conversationTitle,
                ariaDisabled = ariaDisabled,
                parentAriaDisabled = parentAriaDisabled,
                peerId = peerId,
                peerVisible = peerVisible,
                initialDraft = initialDraft,
                duplicateComposer = duplicateComposer,
                duplicateSendResults = duplicateSendResults,
                groupDmParticipantsConversationId = groupDmParticipantsConversationId,
                groupDmDeclaredParticipantCount = groupDmDeclaredParticipantCount,
                groupDmParticipantIds = groupDmParticipantIds,
                userSearchConfigured = userSearchConfigured,
                mentionConfigured = mentionConfigured,
                duplicateMentionSuggestions = duplicateMentionSuggestions,
                mentionSuggestionUserId = mentionSuggestionUserId,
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
            directMessagePeerRowSelector = "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']"
                .takeIf { directMessagePeerSelectorsConfigured },
            directMessagePeerMemberSelector = "[data-member-id]"
                .takeIf { directMessagePeerSelectorsConfigured },
            directMessagePeerMemberIdAttribute = "data-member-id"
                .takeIf { directMessagePeerSelectorsConfigured },
            groupDmParticipantsContainerSelector = "[data-sphinx='group-dm-participants']"
                .takeIf { groupDmSelectorsConfigured && conversationKind == "mpim" },
            groupDmParticipantsConversationIdAttribute = "data-conversation-id"
                .takeIf { groupDmSelectorsConfigured && conversationKind == "mpim" },
            groupDmParticipantsCountAttribute = "data-member-count"
                .takeIf { groupDmSelectorsConfigured && conversationKind == "mpim" },
            groupDmParticipantMemberSelector = "[data-sphinx='group-member']"
                .takeIf { groupDmSelectorsConfigured && conversationKind == "mpim" },
            groupDmParticipantMemberIdAttribute = "data-member-id"
                .takeIf { groupDmSelectorsConfigured && conversationKind == "mpim" },
            mentionSuggestions = if (mentionConfigured) SlackMentionDomSelectors(
                suggestionItemsSelector = "[data-sphinx='mention-suggestion']",
                suggestionUserIdAttribute = "data-user-id",
                suggestionDisplayNameSelector = "[data-sphinx='mention-suggestion-name']",
                selectedMentionSelector = "[data-sphinx='selected-mention']",
                selectedMentionUserIdAttribute = "data-member-id",
            ) else null,
            userSearch = if (userSearchConfigured) SlackUserSearchDomSelectors(
                searchTriggerSelector = "[data-sphinx='people-search-trigger']",
                searchInputSelector = "[data-sphinx='people-search-input']",
                userResultItemsSelector = "[data-sphinx='people-search-result']",
                userIdAttribute = "data-user-id",
                displayNameSelector = "[data-sphinx='people-search-name']",
                openDirectMessageSelector = "[data-sphinx='open-dm']",
            ) else null,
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
        conversationTitle: String,
        ariaDisabled: String?,
        parentAriaDisabled: String?,
        peerId: String,
        peerVisible: Boolean,
        initialDraft: String,
        duplicateComposer: Boolean,
        duplicateSendResults: Boolean,
        groupDmParticipantsConversationId: String,
        groupDmDeclaredParticipantCount: Int,
        groupDmParticipantIds: List<String>,
        userSearchConfigured: Boolean,
        mentionConfigured: Boolean,
        duplicateMentionSuggestions: Boolean,
        mentionSuggestionUserId: String,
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
        val peerIntroVisibility = if (conversationKind == "im") "" else " hidden"
        val mentionAutocomplete = if (mentionConfigured) """
            <div data-sphinx="mention-suggestion" data-user-id="$mentionSuggestionUserId" hidden>
              <span data-sphinx="mention-suggestion-name">Marcu Tester</span>
            </div>
            ${if (duplicateMentionSuggestions) """
              <div data-sphinx="mention-suggestion" data-user-id="$mentionSuggestionUserId" hidden>
                <span data-sphinx="mention-suggestion-name">Marcu Tester</span>
              </div>
            """ else ""}
        """ else ""
        val peopleSearch = if (userSearchConfigured) """
            <button type="button" data-sphinx="people-search-trigger">Find people</button>
            <input data-sphinx="people-search-input" hidden>
            <div data-sphinx="people-search-result" data-user-id="UTESTER01" hidden>
              <span data-sphinx="people-search-name">Sphinx Tester</span>
              <button type="button" data-sphinx="open-dm">Message</button>
            </div>
        """.trimIndent() else ""
        val groupDmHeader = if (conversationKind == "mpim") {
            val participants = groupDmParticipantIds.joinToString("\n") { participantId ->
                """<button type="button" data-sphinx="group-member" data-member-id="$participantId">Member</button>"""
            }
            """
                <section data-sphinx="group-dm-participants"
                         data-conversation-id="$groupDmParticipantsConversationId"
                         data-member-count="$groupDmDeclaredParticipantCount">
                  $participants
                </section>
            """.trimIndent()
        } else {
            ""
        }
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
                <div role="list" data-sphinx="dm-intro"$peerIntroVisibility>
                  <div role="listitem" data-qa="virtual-list-item" data-item-key="0000000000.000001">
                    <a data-member-id="$peerId"$peerDisplayStyle>Sphinx Tester</a>
                  </div>
                </div>
                $peopleSearch
                $mentionAutocomplete
                <h2 data-sphinx="conversation-title">$conversationTitle</h2>
                $groupDmHeader
                <div data-qa="messages"></div>
                $composer
                $duplicate
                <script>
                  const searchTrigger = document.querySelector('[data-sphinx="people-search-trigger"]');
                  if (searchTrigger) {
                    searchTrigger.addEventListener("click", () => {
                      const input = document.querySelector('[data-sphinx="people-search-input"]');
                      input.hidden = false;
                      input.addEventListener("input", () => {
                        document.querySelector('[data-sphinx="people-search-result"]').hidden = input.value.trim().length === 0;
                      });
                    });
                    document.querySelector('[data-sphinx="open-dm"]').addEventListener("click", () => {
                      const conversationId = "DMOCK456";
                      document.querySelector("[data-sphinx-current-route]").setAttribute("data-sphinx-current-route", "/client/TMOCK123/" + conversationId);
                      const row = document.createElement("a");
                      row.setAttribute("data-qa", "channel-sidebar-channel");
                      row.setAttribute("data-qa-channel-sidebar-channel-id", conversationId);
                      row.setAttribute("data-qa-channel-sidebar-channel-type", "im");
                      row.setAttribute("data-read-state", "read");
                      row.setAttribute("href", "#/client/TMOCK123/" + conversationId);
                      row.textContent = "Sphinx Tester";
                      document.querySelector("nav").append(row);
                      document.querySelector("[data-sphinx=dm-intro]").hidden = false;
                      document.querySelector("[data-sphinx=dm-intro]").innerHTML = '<div role="listitem" data-qa="virtual-list-item" data-item-key="0000000000.000001"><a data-member-id="UTESTER01">Sphinx Tester</a></div>';
                      document.querySelector("[data-qa=message_input]").setAttribute("data-channel-id", conversationId);
                      document.querySelector("[data-sphinx=conversation-title]").textContent = "Sphinx Tester";
                    });
                  }
                  const mentionEditor = document.querySelector('[role="textbox"]');
                  const mentionSuggestion = document.querySelector('[data-sphinx="mention-suggestion"]');
                  if (mentionEditor && mentionSuggestion) {
                    mentionEditor.addEventListener('input', () => {
                      mentionSuggestion.hidden = !mentionEditor.innerText.endsWith("@Marcu Tester");
                    });
                    mentionSuggestion.addEventListener('click', () => {
                      const label = "@Marcu Tester";
                      const current = mentionEditor.innerText;
                      mentionEditor.innerText = current.slice(0, -label.length);
                      const selected = document.createElement('span');
                      selected.setAttribute('data-sphinx', 'selected-mention');
                      selected.setAttribute('data-member-id', "UPEER001");
                      selected.textContent = label;
                      mentionEditor.append(selected);
                      mentionSuggestion.hidden = true;
                    });
                  }
                  document.querySelectorAll('button[aria-label="Send"]').forEach(button => {
                    button.addEventListener('click', () => {
                      const editor = document.querySelector('[role="textbox"]');
                      const body = editor.innerText;
                      const resultCount = $sendResultCount;
                      for (let index = 0; index < resultCount; index += 1) {
                        const message = document.createElement('div');
                        message.setAttribute('data-qa', 'message_container');
                        message.setAttribute('data-msg-ts', '1795560000.123456');
                        const conversationId = document.querySelector('[data-qa="message_input"]').getAttribute("data-channel-id");
                        message.setAttribute("data-msg-channel-id", conversationId);

                        const author = document.createElement('button');
                        author.setAttribute('data-qa', 'message_sender_name');
                        author.setAttribute('data-message-sender', 'UMARIUSZ');
                        author.textContent = 'Operator';
                        const text = document.createElement('div');
                        text.setAttribute('data-qa', 'message_content');
                        text.innerHTML = editor.innerHTML;
                        const time = document.createElement('time');
                        time.setAttribute('data-ts', '1795560000.123456');
                        const permalink = document.createElement('a');
                        permalink.setAttribute("href", "/archives/" + conversationId + "/p1795560000123456");
                        message.append(author, text, time, permalink);
                        document.querySelector('[data-qa="messages"]').append(message);
                      }
                      editor.innerHTML = '';
                    });
                  });
                </script>
              </body>
            </html>
        """.trimIndent()
    }
}
