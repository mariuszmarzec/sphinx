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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
    fun `opens a visible DM by sidebar display name when peer ID selectors are absent`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            sidebarDmCandidateConfigured = true,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Message to the visible DM selected by display name."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-sidebar-name-without-peer-id-selector",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Display-name candidate DM send failed: $result",
            )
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
    fun `does not let a matching sidebar name override a conflicting configured peer ID`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            sidebarDmCandidateConfigured = true,
            sidebarPeerIdentitySelectorsConfigured = true,
            sidebarDmCandidatePeerId = "UOTHER1234",
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Must not send when exact sidebar peer ID conflicts."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-conflicting-sidebar-peer-id",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED", error.code)
            assertFalse(session.source.readSnapshotsNow().any { it.text == body })
        } finally {
            session.close()
        }
    }

    @Test
    fun `opens an unopened DM from Slack nested member-name result without a dedicated action selector`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Message opened from the exact nested Slack People result."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-nested-people-result",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Nested member-name result should open its exact DM: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("DMOCK456", sent.value.message.reference.conversation.id.value)
            assertEquals(
                1,
                session.source.readSnapshotsNow().count { it.conversationId == "DMOCK456" && it.text == body },
            )
            assertFalse(session.source.readSnapshotsNow().any { it.conversationId == "CMOCK123" && it.text == body })
        } finally {
            session.close()
        }
    }

    @Test
    fun `search ignores a matching Unreads and drafts suggestion and resolves the People result`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
        )
        try {
            session.source.readSnapshotsNow()

            // The fixture exposes "mmawsff02" in the mixed autocomplete's
            // Unreads & drafts section, but the selected People results contain
            // the actual user row. Only the latter may establish identity.
            val entries = session.source.searchUsersNow("mmawsff02", "resolve-handle-from-people-results")

            assertEquals(1, entries.size)
            assertEquals("UTESTER01", entries.single().userId)
            assertEquals("Sphinx Tester", entries.single().displayName)
        } finally {
            session.close()
        }
    }

    @Test
    fun `live user search discovers canonical ID from an exact-name DM header when autocomplete omits it`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
            userSearchNestedResultHasId = false,
        )
        try {
            session.source.readSnapshotsNow()

            val entries = session.source.searchUsersNow("Sphinx Tester", "resolve-user-without-dom-id")

            assertEquals(1, entries.size)
            assertEquals("UTESTER01", entries.single().userId)
            assertEquals("Sphinx Tester", entries.single().displayName)
        } finally {
            session.close()
        }
    }

    @Test
    fun `live user search by canonical ID verifies the sole People result against the DM header when DOM omits the ID`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
            userSearchNestedResultHasId = false,
        )
        try {
            session.source.readSnapshotsNow()

            val entries = session.source.searchUsersNow("UTESTER01", "resolve-user-by-canonical-id")

            assertEquals(1, entries.size)
            assertEquals("UTESTER01", entries.single().userId)
            assertEquals("Sphinx Tester", entries.single().displayName)
        } finally {
            session.close()
        }
    }

    @Test
    fun `opens exact-name People result without a member ID and verifies the DM header before sending`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
            userSearchNestedResultHasId = false,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Send only after the DM header confirms the canonical peer ID."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-name-result-without-member-id",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "The exact-name People result should navigate first, then verify the DM peer: $result",
            )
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
    fun `opens the sole People result for a username even when its visible display name differs`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKind = "channel",
            userSearchConfigured = true,
            userSearchNestedResultConfigured = true,
            userSearchNestedResultHasId = false,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Username search must verify the canonical peer from the resulting DM header."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(
                        workspace,
                        UserId("UTESTER01"),
                        "mmawsff02",
                    ),
                    body = body,
                    requestId = "manual-send-username-display-name-mismatch",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "The unique People row must be verified by canonical DM peer ID: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("DMOCK456", sent.value.message.reference.conversation.id.value)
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
    fun `sends a thread reply from the root message without the global Threads view`() = runBlocking {
        val session = threadSession()
        try {
            // Boot the dedicated fixture-backed browser and prove the exact root is visible
            // in the ordinary conversation; this fixture intentionally has no global Threads view.
            val before = session.source.readSnapshotsNow()
            val rootTimestamp = "1794935682.674949"
            assertTrue(before.any {
                it.conversationId == "C0CK3QVB8AC" &&
                    it.messageTs == rootTimestamp &&
                    it.text == "koty lubią mleko"
            })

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

            assertEquals(rootTimestamp, sent.value.message.thread?.rootMessage?.id?.value)
            val after = session.source.readSnapshotsNow()
            assertTrue(after.any {
                it.conversationId == "C0CK3QVB8AC" &&
                    it.messageTs == "1794935800.123456" &&
                    it.senderId == "UMARIUSZ" &&
                    it.text == body
            }, "The reply must be visible in the exact conversation after the per-message thread send.")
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
    fun `verifies the DM peer from unique message author IDs when intro selectors are absent`() = runBlocking {
        val session = session(
            directMessagePeerSelectorsConfigured = false,
            dmPeerAuthorEvidenceConfigured = true,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Send only after the unique message author proves the DM peer."
            val result = session.source.sendFromActiveConversation(
                SendMessageCommand(
                    destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
                    body = body,
                    requestId = "manual-send-dm-peer-from-author-evidence",
                ),
            ) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(result)
            assertEquals(body, sent.value.message.body)
            assertEquals("DMOCK123", sent.value.message.reference.conversation.id.value)
            val snapshots = session.source.readSnapshotsNow()
            assertEquals(1, snapshots.count { it.conversationId == "DMOCK123" && it.text == body })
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
    fun `clears a pre existing composer draft and sends only the approved body`() = runBlocking {
        val session = session(initialDraft = "operator's existing draft")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.sendFromActiveConversation(command()) { null }

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Pre-existing composer draft should have been cleared before send: $result",
            )
            assertEquals(command().body, sent.value.message.body)
            val snapshots = session.source.readSnapshotsNow()
            assertEquals(1, snapshots.count { it.conversationId == "DMOCK123" && it.text == command().body })
            assertFalse(snapshots.any { it.text == "operator's existing draft" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `queues simultaneous sends from separate agents through the shared profile operation queue`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()
            val first = command().copy(body = "First queued agent message", requestId = "queued-agent-first")
            val second = command().copy(body = "Second queued agent message", requestId = "queued-agent-second")

            // Undispatched starts establish FIFO arrival order before either request suspends.
            val firstRequest = async(start = CoroutineStart.UNDISPATCHED) {
                session.source.sendFromActiveConversation(first) { null }
            }
            val secondRequest = async(start = CoroutineStart.UNDISPATCHED) {
                session.source.sendFromActiveConversation(second) { null }
            }

            val firstResult = firstRequest.await()
            val secondResult = secondRequest.await()
            assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                firstResult,
                "First queued send failed: $firstResult",
            )
            assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                secondResult,
                "Second queued send failed: $secondResult",
            )

            val sentBodies = session.source.readSnapshotsNow()
                .filter { it.conversationId == "DMOCK123" }
                .map { it.text }
                .filter { it == first.body || it == second.body }
            assertEquals(listOf(first.body, second.body), sentBodies)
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
    fun `clears a pre existing thread reply draft before sending the approved reply`() = runBlocking {
        val session = threadSession(initialDraft = "operator's unsent thread draft")
        try {
            session.source.readSnapshotsNow()
            val body = "Approved thread reply after clearing a stale draft"

            val result = session.source.sendFromActiveConversation(
                command = threadCommand(body, "thread-reply-with-existing-draft"),
                authorizeImmediatelyBeforeClick = { null },
            )

            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Pre-existing thread composer draft should have been cleared before reply: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("C0CK3QVB8AC", sent.value.message.reference.conversation.id.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `opens an unopened exact DM before opening its message thread`() = runBlocking {
        val session = threadSession(
            conversationId = "D0CJD7Y6YKW",
            conversationKind = ConversationKind.DIRECT_MESSAGE,
            peerId = "U0CJD7XMS12",
            initialActiveConversationId = "C0OTHER1234",
        )
        try {
            session.source.readSnapshotsNow()
            session.source.setMockActiveConversationForTesting("C0OTHER1234")
            val body = "Reply from a DM that was not initially open"
            val result = session.source.sendFromActiveConversation(
                command = threadDmCommand(body, "thread-reply-unopened-dm"),
                authorizeImmediatelyBeforeClick = { null },
            )
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Unopened DM thread send failed: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("D0CJD7Y6YKW", sent.value.message.reference.conversation.id.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends thread reply in MarcuTester DM under exact existing root`() = runBlocking {
        val session = threadSession(
            conversationId = "D0CJD7Y6YKW",
            conversationKind = ConversationKind.DIRECT_MESSAGE,
            peerId = "U0CJD7XMS12",
        )
        try {
            val before = session.source.readSnapshotsNow()
            assertTrue(before.any {
                it.conversationId == "D0CJD7Y6YKW" &&
                    it.messageTs == "1794935682.674949" &&
                    it.text == "koty lubią mleko"
            }, "The reply must target MarcuTester's exact existing root message.")
            val body = "ptaki lubia ziarna"
            val result = session.source.sendFromActiveConversation(
                command = threadDmCommand(body, "thread-reply-dm"),
                authorizeImmediatelyBeforeClick = { null },
            )
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "1:1 DM thread send failed: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("D0CJD7Y6YKW", sent.value.message.reference.conversation.id.value)
            assertEquals("1794935682.674949", sent.value.message.thread?.rootMessage?.id?.value)
            val snapshots = session.source.readSnapshotsNow()
            assertTrue(snapshots.any { it.conversationId == "D0CJD7Y6YKW" && it.text == body })
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends a thread reply in a group DM with exact complete participant evidence`() = runBlocking {
        val session = threadSession(
            conversationId = "G0CK3QVB8AC",
            conversationKind = ConversationKind.GROUP_DIRECT_MESSAGE,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Reply inside the exact group DM thread"
            val result = session.source.sendFromActiveConversation(
                command = threadGroupCommand(body, "thread-reply-group-dm"),
                authorizeImmediatelyBeforeClick = { null },
            )
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Group DM thread send failed: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("G0CK3QVB8AC", sent.value.message.reference.conversation.id.value)
            assertEquals("1794935682.674949", sent.value.message.thread?.rootMessage?.id?.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `sends a group DM thread reply when the active header proves members absent from history`() = runBlocking {
        val session = threadSession(
            conversationId = "G0CK3QVB8AC",
            conversationKind = ConversationKind.GROUP_DIRECT_MESSAGE,
        )
        try {
            session.source.readSnapshotsNow()
            val body = "Reply with members verified from the live Group DM header"
            val unresolvedDestination = MessagingDestination.GroupDirectMessage(
                workspace = threadWorkspace,
                conversationId = ConversationId("G0CK3QVB8AC"),
                displayName = "Sphinx test group",
                participants = null,
            )
            val command = threadCommand(
                destination = unresolvedDestination,
                conversationId = "G0CK3QVB8AC",
                kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                body = body,
                requestId = "thread-reply-group-dm-header-members",
            )
            val result = session.source.sendFromActiveConversation(
                command = command,
                authorizeImmediatelyBeforeClick = { null },
            )
            val sent = assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.SentMessage>>(
                result,
                "Group DM thread send should use the exact participant set proven by the active header: $result",
            )
            assertEquals(body, sent.value.message.body)
            assertEquals("G0CK3QVB8AC", sent.value.message.reference.conversation.id.value)
            assertEquals("1794935682.674949", sent.value.message.thread?.rootMessage?.id?.value)
        } finally {
            session.close()
        }
    }

    @Test
    fun `group DM thread reply fails closed without complete participant evidence`() = runBlocking {
        val session = threadSession(
            conversationId = "G0CK3QVB8AC",
            conversationKind = ConversationKind.GROUP_DIRECT_MESSAGE,
            includeGroupParticipantEvidence = false,
        )
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0
            val result = session.source.sendFromActiveConversation(
                command = threadGroupCommand("Must not send without member proof", "thread-reply-group-dm-no-members"),
                authorizeImmediatelyBeforeClick = {
                    authorizationChecks++
                    null
                },
            )
            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.Failed>(failure.error)
            assertEquals("GROUP_DM_THREAD_REPLY_NOT_SUPPORTED", error.code)
            assertEquals(0, authorizationChecks)
            val snapshots = session.source.readSnapshotsNow()
            assertFalse(snapshots.any { it.text == "Must not send without member proof" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `final outbound denial prevents a thread reply click and leaves no new reply`() = runBlocking {
        val session = threadSession()
        try {
            session.source.readSnapshotsNow()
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
            val after = session.source.readSnapshotsNow()
            assertFalse(
                after.any { it.conversationId == "C0CK3QVB8AC" && it.text == "This must not be sent" },
                "A final authorization denial must not create a thread reply.",
            )
        } finally {
            session.close()
        }
    }

    private fun command() = SendMessageCommand(
        destination = MessagingDestination.User(workspace, UserId("UTESTER01"), "Sphinx Tester"),
        body = "Approved test message",
        requestId = "manual-send-test",
    )

    private val threadWorkspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T0CJ373PAR1"),
        displayName = "Sphinx Lab",
    )

    private fun threadCommand(
        body: String,
        requestId: String,
    ): SendMessageCommand = threadCommand(
        destination = MessagingDestination.Channel(
            workspace = threadWorkspace,
            conversationId = ConversationId("C0CK3QVB8AC"),
            displayName = "#ventures-engineering",
        ),
        conversationId = "C0CK3QVB8AC",
        kind = ConversationKind.PUBLIC_CHANNEL,
        body = body,
        requestId = requestId,
    )

    private fun threadDmCommand(body: String, requestId: String): SendMessageCommand =
        threadCommand(
            destination = MessagingDestination.User(
                workspace = threadWorkspace,
                userId = UserId("U0CJD7XMS12"),
                displayName = "MarcuTester",
            ),
            conversationId = "D0CJD7Y6YKW",
            kind = ConversationKind.DIRECT_MESSAGE,
            body = body,
            requestId = requestId,
        )

    private fun threadGroupCommand(body: String, requestId: String): SendMessageCommand {
        val members = listOf("UMARIUSZ", "UPEER001", "UPEER002").map { id ->
            UserReference(threadWorkspace, UserId(id))
        }
        return threadCommand(
            destination = MessagingDestination.GroupDirectMessage(
                workspace = threadWorkspace,
                conversationId = ConversationId("G0CK3QVB8AC"),
                displayName = "Sphinx test group",
                participants = members,
            ),
            conversationId = "G0CK3QVB8AC",
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
            body = body,
            requestId = requestId,
        )
    }

    private fun threadCommand(
        destination: MessagingDestination,
        conversationId: String,
        kind: ConversationKind,
        body: String,
        requestId: String,
    ): SendMessageCommand {
        val rootTimestamp = "1794935682.674949"
        val conversation = ScopedConversationReference(
            workspace = threadWorkspace,
            id = ConversationId(conversationId),
            kind = kind,
            displayName = destination.displayName,
        )
        return SendMessageCommand(
            destination = destination,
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

    private fun threadSession(
        initialDraft: String = "",
        conversationId: String = "C0CK3QVB8AC",
        conversationKind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        peerId: String = "U0CJD7XMS12",
        includeGroupParticipantEvidence: Boolean = true,
        initialActiveConversationId: String = conversationId,
    ): Session {
        val directory = Files.createTempDirectory("sphinx-slack-thread-send-test")
        val fixture = directory.resolve("conversation-thread.html")
        val rootTimestamp = "1794935682.674949"
        val sidebarKind = when (conversationKind) {
            ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL -> "channel"
            ConversationKind.DIRECT_MESSAGE -> "im"
            ConversationKind.GROUP_DIRECT_MESSAGE -> "mpim"
        }
        val rootSender = when (conversationKind) {
            ConversationKind.DIRECT_MESSAGE -> peerId
            ConversationKind.GROUP_DIRECT_MESSAGE -> "UPEER001"
            else -> "UPEER001"
        }
        val participantIds = listOf("UMARIUSZ", "UPEER001", "UPEER002")
        val groupHeader = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
            includeGroupParticipantEvidence
        ) {
            """
                <section data-sphinx="group-dm-participants"
                         data-conversation-id="$conversationId"
                         data-member-count="${participantIds.size}">
                  ${participantIds.joinToString("\n") { id ->
                      """<button type="button" data-sphinx="group-member" data-member-id="$id">Member</button>"""
                  }}
                </section>
            """.trimIndent()
        } else {
            ""
        }

        fun messageMarkup(id: String, senderId: String, body: String, includeThreadButton: Boolean) = """
            <div role="presentation" data-qa="message_container"
                 data-msg-ts="$id" data-msg-channel-id="$conversationId">
              <button data-qa="message_sender_name" data-message-sender="$senderId">$senderId</button>
              <div data-qa="message_content">$body</div>
              <time data-ts="$id"></time>
              <a data-ts="$id" href="/archives/$conversationId/p${id.replace(".", "")}">Timestamp</a>
              ${if (includeThreadButton) """<button type="button" aria-label="Reply in thread">Reply in thread</button>""" else ""}
            </div>
        """.trimIndent()

        val mainRoot = messageMarkup(rootTimestamp, rootSender, "koty lubią mleko", true)
        val threadRoot = messageMarkup(rootTimestamp, rootSender, "koty lubią mleko", false)
        val html = """
            <!doctype html>
            <html>
              <head>
                <meta charset="utf-8">
                <style>
                  [data-qa='message_container'], [data-qa='reply_container'],
                  [data-qa='message_input'], [data-qa='message_input'] [contenteditable='true'],
                  button[data-qa='texty_send_button'] { display:block; min-height:2px; min-width:2px; }
                </style>
              </head>
              <body>
                <div data-sphinx-current-route="/client/T0CJ373PAR1/$initialActiveConversationId"></div>
                <nav aria-label="Workspace conversations">
                  ${if (initialActiveConversationId != conversationId) """
                    <a data-qa="channel-sidebar-channel"
                       data-qa-channel-sidebar-channel-id="$initialActiveConversationId"
                       data-qa-channel-sidebar-channel-type="channel"
                       data-read-state="read"
                       href="#/client/T0CJ373PAR1/$initialActiveConversationId">Other conversation</a>
                  """ else ""}
                  <a data-qa="channel-sidebar-channel"
                     data-qa-channel-sidebar-channel-id="$conversationId"
                     data-qa-channel-sidebar-channel-type="$sidebarKind"
                     data-read-state="read"
                     href="${if (initialActiveConversationId == conversationId) "/client/T0CJ373PAR1/$conversationId" else "#/client/T0CJ373PAR1/$conversationId"}">${if (conversationKind == ConversationKind.DIRECT_MESSAGE) "MarcuTester" else "Conversation"}</a>
                </nav>
                <h2 data-sphinx="conversation-title">Conversation</h2>
                $groupHeader
                <section data-qa="messages">$mainRoot</section>
                <div data-qa="message_input_container">
                  <div data-qa="message_input" data-channel-id="$conversationId">
                    <div role="textbox" contenteditable="true"></div>
                  </div>
                  <button type="button" aria-label="Send" aria-disabled="true">Send</button>
                </div>
                <aside aria-label="Thread in Conversation" hidden>
                  $threadRoot
                  <div data-qa="reply_container">
                    <div data-qa="message_input" data-channel-id="$conversationId"
                         data-thread-ts="$rootTimestamp">
                      <div role="textbox" contenteditable="true">$initialDraft</div>
                    </div>
                    <button type="button" data-qa="texty_send_button" aria-label="Send message"
                            aria-disabled="true">Send</button>
                  </div>
                </aside>
                <script>
                  document.querySelectorAll('nav a[data-qa="channel-sidebar-channel"]').forEach(row => {
                    row.addEventListener("click", () => {
                      document.querySelector("[data-sphinx-current-route]")
                        .setAttribute("data-sphinx-current-route", row.getAttribute("href").replace(/^#/, ""));
                    });
                  });
                  document.querySelectorAll('button[aria-label="Reply in thread"]').forEach(button => {
                    button.addEventListener("click", () => {
                      document.querySelector('[aria-label^="Thread in"]').removeAttribute("hidden");
                    });
                  });
                  const editor = document.querySelector(
                    '[aria-label^="Thread in"] [data-qa="message_input"] [contenteditable="true"]'
                  );
                  const send = document.querySelector(
                    '[aria-label^="Thread in"] button[data-qa="texty_send_button"]'
                  );
                  if (editor && send) {
                    editor.addEventListener("input", () => {
                      send.setAttribute("aria-disabled", editor.innerText.trim().length > 0 ? "false" : "true");
                    });
                    send.addEventListener("click", () => {
                      const body = editor.innerText;
                      if (!body.trim() || send.getAttribute("aria-disabled") !== "false") return;
                      const message = document.createElement("div");
                      message.setAttribute("role", "presentation");
                      message.setAttribute("data-qa", "message_container");
                      message.setAttribute("data-msg-ts", "1794935800.123456");
                      message.setAttribute("data-msg-channel-id", "$conversationId");
                      const author = document.createElement("button");
                      author.setAttribute("data-qa", "message_sender_name");
                      author.setAttribute("data-message-sender", "UMARIUSZ");
                      author.textContent = "UMARIUSZ";
                      const text = document.createElement("div");
                      text.setAttribute("data-qa", "message_content");
                      text.textContent = body;
                      const time = document.createElement("time");
                      time.setAttribute("data-ts", "1794935800.123456");
                      const link = document.createElement("a");
                      link.setAttribute("data-ts", "1794935800.123456");
                      link.setAttribute("href", "/archives/$conversationId/p1794935800123456");
                      message.append(author, text, time, link);
                      document.querySelector('[aria-label^="Thread in"]').insertBefore(
                        message,
                        document.querySelector('[aria-label^="Thread in"] [data-qa="reply_container"]')
                      );
                      editor.innerText = "";
                      send.setAttribute("aria-disabled", "true");
                    });
                  }
                </script>
              </body>
            </html>
        """.trimIndent()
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
            conversationReadStateAttribute = "data-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
            sendComposerRootSelector = "[data-qa='message_input_container']",
            sendComposerSelector = "[data-qa='message_input'][data-channel-id]",
            sendComposerConversationIdAttribute = "data-channel-id",
            sendComposerEditorSelector = "[role='textbox'][contenteditable='true']",
            sendButtonSelector = "button[aria-label]",
            sendButtonLabelAttribute = "aria-label",
            sendButtonExactLabels = listOf("Send"),
            groupDmParticipantsContainerSelector = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
                includeGroupParticipantEvidence
            ) "[data-sphinx='group-dm-participants']" else null,
            groupDmParticipantsConversationIdAttribute = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
                includeGroupParticipantEvidence
            ) "data-conversation-id" else null,
            groupDmParticipantsCountAttribute = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
                includeGroupParticipantEvidence
            ) "data-member-count" else null,
            groupDmParticipantMemberSelector = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
                includeGroupParticipantEvidence
            ) "[data-sphinx='group-member']" else null,
            groupDmParticipantMemberIdAttribute = if (conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE &&
                includeGroupParticipantEvidence
            ) "data-member-id" else null,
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
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                headless = true,
                navigationTimeoutMillis = 2_000.0,
                threadRepliesEnabled = true,
            ),
        )
        return Session(source, directory)
    }

    @Test
    fun `thread reply capability remains advertised when the legacy repository opt in is disabled`() {
        val session = session(
            conversationId = "DMOCK123",
            conversationKind = "im",
            threadRepliesEnabled = false,
        )
        try {
            // Capability discovery is optimistic; missing thread DOM evidence is reported
            // only when the operation is attempted, never by hiding the capability.
            assertTrue(session.source.supportsThreadSend)
        } finally {
            session.close()
        }
    }

    @Test
    fun `thread reply capability is available when complete captured evidence exists`() {
        val session = session(
            conversationId = "DMOCK123",
            conversationKind = "im",
            directMessagePeerSelectorsConfigured = true,
            groupDmSelectorsConfigured = true,
        )
        try {
            assertTrue(session.source.supportsThreadSend)
        } finally {
            session.close()
        }
    }

    private fun session(
        conversationId: String = "DMOCK123",
        conversationKind: String = "im",
        ariaDisabled: String? = "dynamic",
        parentAriaDisabled: String? = null,
        peerId: String = "UTESTER01",
        peerVisible: Boolean = true,
        initialDraft: String = "",
        duplicateComposer: Boolean = false,
        duplicateSendResults: Boolean = false,
        threadRepliesEnabled: Boolean = true,
        directMessagePeerSelectorsConfigured: Boolean = true,
        groupDmSelectorsConfigured: Boolean = true,
        groupDmParticipantsConversationId: String = conversationId,
        groupDmDeclaredParticipantCount: Int = 3,
        groupDmParticipantIds: List<String> = listOf("UMARIUSZ", "UPEER001", "UPEER002"),
        userSearchConfigured: Boolean = false,
        userSearchNestedResultConfigured: Boolean = false,
        userSearchNestedResultHasId: Boolean = true,
        sidebarDmCandidateConfigured: Boolean = false,
        sidebarPeerIdentitySelectorsConfigured: Boolean = false,
        sidebarDmCandidatePeerId: String = "UTESTER01",
        dmPeerAuthorEvidenceConfigured: Boolean = false,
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
                groupDmParticipantsConversationId = groupDmParticipantsConversationId,
                groupDmDeclaredParticipantCount = groupDmDeclaredParticipantCount,
                groupDmParticipantIds = groupDmParticipantIds,
                userSearchConfigured = userSearchConfigured,
                userSearchNestedResultConfigured = userSearchNestedResultConfigured,
                userSearchNestedResultHasId = userSearchNestedResultHasId,
                sidebarDmCandidateConfigured = sidebarDmCandidateConfigured,
                sidebarPeerIdentitySelectorsConfigured = sidebarPeerIdentitySelectorsConfigured,
                sidebarDmCandidatePeerId = sidebarDmCandidatePeerId,
                dmPeerAuthorEvidenceConfigured = dmPeerAuthorEvidenceConfigured,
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
            directMessageSidebarPeerSelector = "[data-sphinx='sidebar-peer']"
                .takeIf { sidebarPeerIdentitySelectorsConfigured },
            directMessageSidebarPeerMemberIdAttribute = "data-member-id"
                .takeIf { sidebarPeerIdentitySelectorsConfigured },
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
            userSearch = if (userSearchConfigured) SlackUserSearchDomSelectors(
                searchTriggerSelector = "[data-sphinx='people-search-trigger']",
                searchInputSelector = "[data-sphinx='people-search-input']",
                userResultItemsSelector = if (userSearchNestedResultConfigured) {
                    "[data-qa='member_name']"
                } else {
                    "[data-sphinx='people-search-result']"
                },
                userIdAttribute = if (userSearchNestedResultConfigured) "data-member-id" else "data-user-id",
                displayNameSelector = if (userSearchNestedResultConfigured) "xpath=." else "[data-sphinx='people-search-name']",
                openDirectMessageSelector = if (userSearchNestedResultConfigured) null else "[data-sphinx='open-dm']",
                newMessageButtonSelector = "[data-sphinx='new-message-trigger']",
                newMessageRecipientInputSelector = "[data-sphinx='new-message-recipient-input']",
                newMessageRecipientResultItemsSelector = "[data-sphinx='new-message-recipient-result']",
                newMessageRecipientUserIdAttribute = "data-member-id",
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
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                headless = true,
                navigationTimeoutMillis = 2_000.0,
                threadRepliesEnabled = threadRepliesEnabled,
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
        groupDmParticipantsConversationId: String,
        groupDmDeclaredParticipantCount: Int,
        groupDmParticipantIds: List<String>,
        userSearchConfigured: Boolean,
        userSearchNestedResultConfigured: Boolean,
        userSearchNestedResultHasId: Boolean,
        sidebarDmCandidateConfigured: Boolean,
        sidebarPeerIdentitySelectorsConfigured: Boolean,
        sidebarDmCandidatePeerId: String,
        dmPeerAuthorEvidenceConfigured: Boolean,
    ): String {
        val draft = initialDraft
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        // The normal fixture models Slack: Send starts disabled for an empty editor
        // and becomes enabled only after text is entered. Explicit values keep the
        // permanently enabled/disabled/missing-ARIA control cases available to tests.
        val autoEnableSendControl = ariaDisabled == "dynamic"
        val ariaDisabledAttribute = when (ariaDisabled) {
            "dynamic" -> " aria-disabled=\"true\""
            null -> ""
            else -> " aria-disabled=\"$ariaDisabled\""
        }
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
        val sidebarDmPeer = if (sidebarPeerIdentitySelectorsConfigured) {
            """<span data-sphinx="sidebar-peer" data-member-id="$sidebarDmCandidatePeerId"></span>"""
        } else {
            ""
        }
        val sidebarDmCandidate = if (sidebarDmCandidateConfigured) """
            <a data-sphinx="sidebar-dm-candidate"
               data-qa="channel-sidebar-channel"
               data-qa-channel-sidebar-channel-id="DMOCK456"
               data-qa-channel-sidebar-channel-type="im"
               data-read-state="read"
               href="#/client/TMOCK123/DMOCK456">Sphinx Tester$sidebarDmPeer</a>
        """.trimIndent() else ""
        val sidebarDmNavigation = if (sidebarDmCandidateConfigured) """
            const sidebarDmCandidate = document.querySelector('[data-sphinx="sidebar-dm-candidate"]');
            sidebarDmCandidate.addEventListener("click", () => {
              const conversationId = "DMOCK456";
              document.querySelector("[data-sphinx-current-route]")
                .setAttribute("data-sphinx-current-route", "/client/TMOCK123/" + conversationId);
              document.querySelector("[data-sphinx=dm-intro]").hidden = false;
              document.querySelector("[data-qa=message_input]").setAttribute("data-channel-id", conversationId);
              document.querySelector("[data-sphinx=conversation-title]").textContent = "Sphinx Tester";
            });
        """.trimIndent() else ""
        val peopleSearch = if (!userSearchConfigured) "" else """
            <button type="button" data-sphinx="new-message-trigger">+</button>
            <input data-sphinx="new-message-recipient-input" hidden>
            <div data-sphinx="new-message-recipient-result" data-member-id="UTESTER01" hidden>
              <span data-qa="member_name">Sphinx Tester</span>
            </div>
            <button type="button" data-sphinx="people-search-trigger">Find people</button>
            <input data-sphinx="people-search-input" hidden>
            <div data-sphinx="search-autocomplete" hidden>
              <div data-sphinx="unreads-and-drafts">mmawsff02</div>
            </div>
            <button type="button" data-sphinx="people-filter" hidden>People</button>
            <div data-sphinx="people-search-result" hidden>
              <div role="option"${if (userSearchNestedResultHasId) " data-member-id=\"UTESTER01\"" else ""}>
                <span data-qa="member-entity__primary-name">
                  <span data-qa="member_name">Sphinx Tester</span>
                </span>
              </div>
            </div>
        """.trimIndent() else """
            <button type="button" data-sphinx="people-search-trigger">Find people</button>
            <input data-sphinx="people-search-input" hidden>
            <div data-sphinx="search-autocomplete" hidden>
              <div data-sphinx="unreads-and-drafts">mmawsff02</div>
            </div>
            <button type="button" data-sphinx="people-filter" hidden>People</button>
            <div data-sphinx="people-search-result" data-user-id="UTESTER01" hidden>
              <span data-sphinx="people-search-name">Sphinx Tester</span>
              <button type="button" data-sphinx="open-dm">Message</button>
            </div>
        """.trimIndent()
        val openActionSelector = if (userSearchNestedResultConfigured) {
            "[role=\"option\"]"
        } else {
            "[data-sphinx=\"open-dm\"]"
        }
        val sendControlBehavior = if (autoEnableSendControl) """
            document.querySelectorAll('button[aria-label="Send"]').forEach(button => {
              const root = button.closest('[role="group"]');
              const editor = root?.querySelector('[role="textbox"]');
              const syncSendReadiness = () => {
                const hasBody = (editor?.innerText ?? '').trim().length > 0;
                button.setAttribute('aria-disabled', hasBody ? 'false' : 'true');
              };
              editor?.addEventListener('input', syncSendReadiness);
              syncSendReadiness();
            });
        """.trimIndent() else ""
        val dmPeerAuthorEvidence = if (dmPeerAuthorEvidenceConfigured) """
            <div data-qa="message_container"
                 data-msg-ts="1795560000.000001"
                 data-msg-channel-id="$conversationId">
              <button data-qa="message_sender_name" data-message-sender="UTESTER01">Sphinx Tester</button>
              <div data-qa="message_content">Existing message from the DM peer.</div>
              <time data-ts="1795560000.000001"></time>
            </div>
        """ else ""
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
                  $sidebarDmCandidate
                </nav>
                <div role="list" data-sphinx="dm-intro"$peerIntroVisibility>
                  <div role="listitem" data-qa="virtual-list-item" data-item-key="0000000000.000001">
                    <a data-member-id="$peerId"$peerDisplayStyle>Sphinx Tester</a>
                  </div>
                </div>
                $peopleSearch
                <h2 data-sphinx="conversation-title">Sphinx Tester</h2>
                $groupDmHeader
                <div data-qa="messages">$dmPeerAuthorEvidence</div>
                $composer
                $duplicate
                <script>
                  const searchTrigger = document.querySelector('[data-sphinx="people-search-trigger"]');
                  if (searchTrigger) {
                    searchTrigger.addEventListener("click", () => {
                      const input = document.querySelector('[data-sphinx="people-search-input"]');
                      input.hidden = false;
                      input.addEventListener("input", () => {
                        document.querySelector('[data-sphinx="search-autocomplete"]').hidden =
                          input.value.trim().length === 0;
                      });
                      input.addEventListener("keydown", event => {
                        if (event.key === "Enter") {
                          event.preventDefault();
                          document.querySelector('[data-sphinx="search-autocomplete"]').hidden = true;
                          document.querySelector('[data-sphinx="people-filter"]').hidden = false;
                        }
                      });
                    });
                    document.querySelector('[data-sphinx="people-filter"]')?.addEventListener("click", () => {
                      const showPeopleResults = () => {
                        document.querySelector('[data-sphinx="people-search-result"]').hidden = false;
                      };
                      if ($userSearchNestedResultConfigured) {
                        setTimeout(showPeopleResults, 800);
                      } else {
                        showPeopleResults();
                      }
                    });
                    const openDm = () => {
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
                    };
                    const openAction = document.querySelector('$openActionSelector');
                    openAction?.addEventListener("click", openDm);

                    // Model Slack's Direct messages "+" -> New message -> To menu.
                    const newMessageTrigger = document.querySelector('[data-sphinx="new-message-trigger"]');
                    const recipientInput = document.querySelector('[data-sphinx="new-message-recipient-input"]');
                    const recipientResult = document.querySelector('[data-sphinx="new-message-recipient-result"]');
                    newMessageTrigger?.addEventListener("click", () => { recipientInput.hidden = false; });
                    recipientInput?.addEventListener("input", () => {
                      recipientResult.hidden = recipientInput.value.trim().length === 0;
                    });
                    recipientResult?.addEventListener("click", openDm);
                  }
                  $sidebarDmNavigation
                  $sendControlBehavior
                  let sendSequence = 0;
                  document.querySelectorAll('button[aria-label="Send"]').forEach(button => {
                    button.addEventListener('click', () => {
                      const body = document.querySelector('[role="textbox"]').innerText;
                      const resultCount = $sendResultCount;
                      const messageTimestamp = "1795560000." + String(123456 + sendSequence).padStart(6, "0");
                      const permalinkTimestamp = messageTimestamp.replace(".", "");
                      sendSequence += 1;
                      for (let index = 0; index < resultCount; index += 1) {
                        const message = document.createElement('div');
                        message.setAttribute('data-qa', 'message_container');
                        message.setAttribute('data-msg-ts', messageTimestamp);
                        const conversationId = document.querySelector('[data-qa="message_input"]').getAttribute("data-channel-id");
                        message.setAttribute("data-msg-channel-id", conversationId);

                        const author = document.createElement('button');
                        author.setAttribute('data-qa', 'message_sender_name');
                        author.setAttribute('data-message-sender', 'UMARIUSZ');
                        author.textContent = 'Operator';
                        const text = document.createElement('div');
                        text.setAttribute('data-qa', 'message_content');
                        text.textContent = body;
                        const time = document.createElement('time');
                        time.setAttribute('data-ts', messageTimestamp);
                        const permalink = document.createElement('a');
                        permalink.setAttribute("href", "/archives/" + conversationId + "/p" + permalinkTimestamp);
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
