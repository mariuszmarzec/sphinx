package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic offline fixtures for the Slack UI emoji reaction flow
 * (REQ-SLACK-004). Every scenario runs against a static HTML fixture whose
 * script-level click handlers reproduce the exact DOM transitions of the
 * captured Slack reaction UI: opening the picker, selecting an emoji entry,
 * and toggling the operator indicator on an existing reaction chip.
 *
 * The reaction path must only ever act on the already-open conversation and
 * fail closed on any unconfirmed identity, read-state or click outcome.
 */
class PlaywrightSlackUiEmojiReactionTest {
    @Test
    fun `resolves the active channel name only for the exact positively read conversation`() = runBlocking {
        val session = session(conversationId = "CCHAN123", conversationKindValue = "channel", channelTitle = "#ventures-engineer-android")
        try {
            session.source.readSnapshotsNow()
            val destination = session.source.resolveReactionAuthorizationDestination(command(conversationId = "CCHAN123", conversationKind = ConversationKind.PUBLIC_CHANNEL))
            val channel = assertIs<MessagingDestination.Channel>(destination)
            assertEquals("CCHAN123", channel.conversationId.value)
            assertEquals("ventures-engineer-android", channel.channelName)
            assertEquals("TMOCK123", channel.workspace.id.value)
        } finally { session.close() }
    }

    @Test
    fun `resolves a DM username only from the exact configured peer identity selectors`() = runBlocking {
        val session = session(peerUserId = "UPEER123", peerUsername = "buildbot-release")
        try {
            session.source.readSnapshotsNow()
            val destination = session.source.resolveReactionAuthorizationDestination(command())
            val user = assertIs<MessagingDestination.User>(destination)
            assertEquals("UPEER123", user.userId.value)
            assertEquals("buildbot-release", user.username)
            assertNull(user.displayName, "A display name must not be used as the authorization identity")
        } finally { session.close() }
    }

    @Test
    fun `resolves exact DM peer ID for canonical authorization when username metadata is absent`() = runBlocking {
        val session = session(peerUserId = "UPEER123", peerUsername = null)
        try {
            session.source.readSnapshotsNow()
            val destination = session.source.resolveReactionAuthorizationDestination(command())
            val user = assertIs<MessagingDestination.User>(destination)
            assertEquals("UPEER123", user.userId.value)
            assertNull(user.username, "A canonical peer-ID rule must not depend on username metadata")
            assertNull(user.displayName, "A display name must not be used as authorization identity")
        } finally { session.close() }
    }

    @Test
    fun `group DM resolves to its exact typed conversation destination for reaction authorization`() = runBlocking {
        val session = session(conversationId = "GMOCK123", conversationKindValue = "mpim", peerUserId = "UPEER123", peerUsername = "buildbot-release")
        try {
            session.source.readSnapshotsNow()
            val destination = session.source.resolveReactionAuthorizationDestination(
                command(conversationId = "GMOCK123", conversationKind = ConversationKind.GROUP_DIRECT_MESSAGE),
            )
            val group = assertIs<MessagingDestination.GroupDirectMessage>(destination)
            assertEquals("GMOCK123", group.conversationId.value)
            assertNull(group.participants, "Message authors and peer metadata must not be used as complete group membership")
        } finally { session.close() }
    }

    @Test
    fun `adds a reaction to the exact visible thread reply under its exact root`() = runBlocking {
        val rootId = "1795560000.123456"
        val replyId = "1795560000.234567"
        val session = session(
            conversationId = "CMOCK123",
            conversationKindValue = "channel",
            channelTitle = "sphinx-playground",
            threadReplyMessageId = replyId,
            pickerMessageId = replyId,
        )
        try {
            session.source.readSnapshotsNow()
            val result = session.source.modifyReactionFromActiveConversation(
                command(
                    conversationId = "CMOCK123",
                    messageId = replyId,
                    conversationKind = ConversationKind.PUBLIC_CHANNEL,
                    requestId = "thread-reply-reaction-add",
                    threadRootMessageId = rootId,
                ),
            ) { null }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertEquals(replyId, success.value.message.id.value)
            assertEquals(EmojiReactionAction.ADD, success.value.action)
            assertEquals(true, success.value.changed)
            assertEquals("added", success.value.postActionState)
        } finally {
            session.close()
        }
    }

    @Test
    fun `thread reply reaction fails closed when the supplied root does not own the reply`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKindValue = "channel",
            threadReplyMessageId = "1795560000.234567",
            pickerMessageId = "1795560000.234567",
        )
        try {
            session.source.readSnapshotsNow()
            val result = session.source.modifyReactionFromActiveConversation(
                command(
                    conversationId = "CMOCK123",
                    messageId = "1795560000.234567",
                    conversationKind = ConversationKind.PUBLIC_CHANNEL,
                    requestId = "thread-reply-wrong-root",
                    threadRootMessageId = "1795560000.999999",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_MESSAGE_NOT_VISIBLE", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `thread reply reaction fails closed when the exact reply appears more than once`() = runBlocking {
        val session = session(
            conversationId = "CMOCK123",
            conversationKindValue = "channel",
            threadReplyMessageId = "1795560000.234567",
            duplicateThreadReply = true,
            pickerMessageId = "1795560000.234567",
        )
        try {
            session.source.readSnapshotsNow()
            val result = session.source.modifyReactionFromActiveConversation(
                command(
                    conversationId = "CMOCK123",
                    messageId = "1795560000.234567",
                    conversationKind = ConversationKind.PUBLIC_CHANNEL,
                    requestId = "thread-reply-duplicate-target",
                    threadRootMessageId = "1795560000.123456",
                ),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
        } finally {
            session.close()
        }
    }

    @Test
    fun `adds the requested reaction through the picker and reports added`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsEmojiReactions)

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertEquals("thumbsup", success.value.emoji)
            assertEquals(EmojiReactionAction.ADD, success.value.action)
            assertTrue(success.value.changed)
            assertEquals("added", success.value.postActionState)
            assertEquals(command().message, success.value.message)
            assertEquals(1, authorizationChecks, "The policy must be re-checked exactly once, before the only click")
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:2]"), "ADD must open the picker and select exactly one emoji")
        } finally {
            session.close()
        }
    }


    @Test
    fun `causal singleton picker ownership supports Slack dialog without owner attributes`() = runBlocking {
        val session = session(
            causalPickerOwnership = true,
            capturedReactionChipShape = true,
        )
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsEmojiReactions)

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertEquals("thumbsup", success.value.emoji)
            assertEquals("added", success.value.postActionState)
            assertTrue(success.value.changed)
            assertEquals(1, authorizationChecks)
            val snapshot = session.source.readSnapshotsNow().single()
            assertTrue(snapshot.text.contains("[reaction-ui-clicks:2]"))
        } finally {
            session.close()
        }
    }

    @Test
    fun `causal singleton picker replacement during authorization is rejected`() = runBlocking {
        val session = session(
            causalPickerOwnership = true,
            replacePickerAfterOpen = true,
            capturedReactionChipShape = true,
        )
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsEmojiReactions)

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                delay(1_000)
                null
            }

            assertIs<ConnectorResult.Failure>(result)
            assertEquals(1, authorizationChecks)
            val snapshot = session.source.readSnapshotsNow().single()
            assertTrue(
                snapshot.text.contains("[reaction-ui-clicks:1]"),
                "Opening the picker may occur, but a replacement dialog must not receive the authorized emoji click",
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `causal singleton picker ownership refuses a pre existing visible dialog`() = runBlocking {
        val session = session(
            causalPickerOwnership = true,
            pickerInitiallyVisible = true,
            capturedReactionChipShape = true,
        )
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsEmojiReactions)

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            assertIs<ConnectorResult.Failure>(result)
            assertEquals(0, authorizationChecks, "A pre-existing picker must not be attributed to this message")
            val snapshot = session.source.readSnapshotsNow().single()
            assertTrue(snapshot.text.contains("[reaction-ui-clicks:0]"), "No picker or emoji option may be clicked")
        } finally {
            session.close()
        }
    }

    @Test
    fun `adds reaction when captured Slack add button uses Add a reaction label`() = runBlocking {
        val session = session(
            addReactionButtonLabel = "Add a reaction",
            addReactionButtonSelector = "[aria-label='Add a reaction']",
        )
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertTrue(success.value.changed)
            assertEquals("added", success.value.postActionState)
            assertEquals(1, authorizationChecks)
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:2]"), "The alternate observed add label must still use exactly two clicks")
        } finally {
            session.close()
        }
    }

    @Test
    fun `already held reaction is an idempotent no-op without any provider click`() = runBlocking {
        val session = session(initialReactionsJson = """[{"emoji":"thumbsup","count":2,"operatorReacted":true}]""")
        try {
            session.source.readSnapshotsNow()

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertFalse(success.value.changed)
            assertEquals("added", success.value.postActionState)
            assertEquals(0, authorizationChecks, "No authorization is required when no provider-side click happens")
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:0]"), "Idempotent ADD must not click")
        } finally {
            session.close()
        }
    }

    @Test
    fun `reads nested captured emoji image and aria pressed state when removing an operator reaction`() = runBlocking {
        val session = session(
            capturedReactionChipShape = true,
            initialReactionsJson = """[{"emoji":"thumbsup","count":2,"operatorReacted":true}]""",
        )
        try {
            session.source.readSnapshotsNow()
            assertTrue(session.source.supportsEmojiReactions)

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(
                command(action = EmojiReactionAction.REMOVE),
            ) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertTrue(success.value.changed)
            assertEquals("thumbsup", success.value.emoji)
            assertEquals("removed", success.value.postActionState)
            assertEquals(1, authorizationChecks)
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:1]"), "REMOVE must click exactly one chip using captured aria-pressed state")
        } finally {
            session.close()
        }
    }

    @Test
    fun `unknown aria pressed values fail closed without clicking`() = runBlocking {
        val session = session(
            capturedReactionChipShape = true,
            capturedUnknownPressedValue = true,
            initialReactionsJson = """[{"emoji":"thumbsup","count":2,"operatorReacted":true}]""",
        )
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(
                command(action = EmojiReactionAction.REMOVE),
            ) {
                authorizationChecks += 1
                null
            }
            val failure = assertIs<ConnectorResult.Failure>(result)
            assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals(0, authorizationChecks)
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:0]"), "Unknown operator state must not click")
        } finally {
            session.close()
        }
    }

    @Test
    fun `removes the operator reaction by clicking the chip and reports removed`() = runBlocking {
        val session = session(initialReactionsJson = """[{"emoji":"thumbsup","count":2,"operatorReacted":true}]""")
        try {
            session.source.readSnapshotsNow()

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(
                command(action = EmojiReactionAction.REMOVE),
            ) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertTrue(success.value.changed)
            assertEquals("removed", success.value.postActionState)
            assertEquals(1, authorizationChecks)
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:1]"), "REMOVE must perform exactly one reaction-chip click")
        } finally {
            session.close()
        }
    }

    @Test
    fun `removing an absent reaction is an idempotent no-op without any provider click`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            var authorizationChecks = 0
            val result = session.source.modifyReactionFromActiveConversation(
                command(action = EmojiReactionAction.REMOVE),
            ) {
                authorizationChecks += 1
                null
            }

            val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertFalse(success.value.changed)
            assertEquals("removed", success.value.postActionState)
            assertEquals(0, authorizationChecks)
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:0]"), "Idempotent REMOVE must not click")
        } finally {
            session.close()
        }
    }

    @Test
    fun `add then remove in sequence flips the chip state exactly once each`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val added = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
                session.source.modifyReactionFromActiveConversation(command(requestId = "seq-add")) { null },
            )
            assertTrue(added.value.changed)
            assertEquals("added", added.value.postActionState)

            val removed = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
                session.source.modifyReactionFromActiveConversation(
                    command(action = EmojiReactionAction.REMOVE, requestId = "seq-remove"),
                ) { null },
            )
            assertTrue(removed.value.changed)
            assertEquals("removed", removed.value.postActionState)

            val reAdded = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
                session.source.modifyReactionFromActiveConversation(command(requestId = "seq-add-again")) { null },
            )
            assertTrue(reAdded.value.changed)
            assertEquals("added", reAdded.value.postActionState)
        } finally {
            session.close()
        }
    }

    @Test
    fun `a final outbound denial prevents the reaction click`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val denied = session.source.modifyReactionFromActiveConversation(command()) {
                ConnectorError.OutboundDenied(
                    canonicalAddress = "slack://TMOCK123/user/DMOCK123",
                    reason = "NO_MATCH",
                    policyVersion = 3,
                )
            }
            val failure = assertIs<ConnectorResult.Failure>(denied)
            val error = assertIs<ConnectorError.OutboundDenied>(failure.error)
            assertEquals("NO_MATCH", error.reason)

            // The denied call must not have mutated the DOM: the follow-up
            // allowed call still performs the first (and only) click.
            val allowed = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
                session.source.modifyReactionFromActiveConversation(
                    command(requestId = "reaction-after-denial"),
                ) { null },
            )
            assertTrue(allowed.value.changed)
            assertEquals("added", allowed.value.postActionState)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a reaction whose conversation does not match the open route`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(
                command(conversationId = "CMOCK999"),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_TARGET_NOT_CONFIRMED", error.reason)
            assertEquals("CMOCK999", error.conversationId)
            assertEquals("TMOCK123", error.workspaceId)
        } finally {
            session.close()
        }
    }


    @Test
    fun `refuses the exact route when the supplied conversation kind does not match the visible Slack row`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(
                command(conversationKind = ConversationKind.PUBLIC_CHANNEL),
            ) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_TARGET_NOT_CONFIRMED", error.reason)
            assertEquals(0, authorizationChecks, "A mismatched conversation kind must be rejected before authorization")
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a reaction from a different workspace`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(
                command(workspaceId = "TOTHER99"),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_TARGET_NOT_CONFIRMED", error.reason)
            assertEquals("TOTHER99", error.workspaceId)
            assertEquals("DMOCK123", error.conversationId)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a reaction when the conversation is unread`() = runBlocking {
        val session = session(readState = "unread")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_CONVERSATION_NOT_READ", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a reaction when the conversation read state is unknown`() = runBlocking {
        val session = session(readState = "mystery")
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_CONVERSATION_NOT_READ", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `read only workspace attestation does not authorize reactions`() = runBlocking {
        val session = session(
            readState = "mystery",
            readOnlyNavigationAttestation = true,
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_CONVERSATION_NOT_READ", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses a reaction when the target message is not visible`() = runBlocking {
        val session = session()
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(
                command(messageId = "9999999.999999"),
            ) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_MESSAGE_NOT_VISIBLE", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses duplicate visible copies of the exact message target`() = runBlocking {
        val duplicate = """
            <div data-qa="message_container" data-msg-ts="1795560000.123456" data-msg-channel-id="DMOCK123">
              <div data-qa="message_content">Duplicate virtualized message</div>
              <div data-qa="message_reactions"></div>
            </div>
        """.trimIndent()
        val session = session(duplicateMessageHtml = duplicate)
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_MESSAGE_NOT_VISIBLE", error.reason)
            assertEquals(0, authorizationChecks)
        } finally {
            session.close()
        }
    }

    @Test
    fun `reports an unknown outcome when the picker offers ambiguous entries`() = runBlocking {
        val session = session(
            pickerEntriesHtml = """
                <button type="button" data-qa="emoji_entry" data-emoji-name="thumbsup">:+1:</button>
                <button type="button" data-qa="emoji_entry" data-emoji-name="thumbsup">:+1:</button>
            """.trimIndent(),
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals(EmojiReactionAction.ADD, error.action)
            assertEquals("thumbsup", error.emoji)
            assertEquals("SLACK_REACTION_OUTCOME_UNCONFIRMED", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `reports an unconfirmed state when reaction chips are ambiguous`() = runBlocking {
        val session = session(
            initialReactionsJson = (
                """[{"emoji":"thumbsup","count":1,"operatorReacted":false},""" +
                    """{"emoji":"thumbsup","count":1,"operatorReacted":false}]"""
            ),
        )
        try {
            session.source.readSnapshotsNow()

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals(EmojiReactionAction.ADD, error.action)
            assertEquals("SLACK_REACTION_STATE_UNCONFIRMED", error.reason)
        } finally {
            session.close()
        }
    }

    @Test
    fun `hidden own-reaction indicator is treated as unknown, not absent`() = runBlocking {
        val session = session(
            initialReactionsJson = """[{"emoji":"thumbsup","count":2,"operatorReacted":true,"indicatorVisible":false}]""",
        )
        try {
            session.source.readSnapshotsNow()
            val failure = assertIs<ConnectorResult.Failure>(
                session.source.modifyReactionFromActiveConversation(command()) { null },
            )
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals("SLACK_REACTION_STATE_UNCONFIRMED", error.reason)
        } finally {
            session.close()
        }
    }



    @Test
    fun `does not authorize a disabled add reaction button`() = runBlocking {
        val session = session(addReactionButtonDisabled = true)
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals("SLACK_REACTION_OUTCOME_UNCONFIRMED", error.reason)
            assertEquals(0, authorizationChecks, "A disabled add control must fail before authorization")
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not authorize ambiguous duplicate add reaction buttons`() = runBlocking {
        val session = session(duplicateAddReactionButton = true)
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals("SLACK_REACTION_OUTCOME_UNCONFIRMED", error.reason)
            assertEquals(0, authorizationChecks, "An ambiguous add control must fail before authorization")
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not authorize a disabled emoji picker entry`() = runBlocking {
        val session = session(
            pickerEntriesHtml = """
                <button type="button" disabled data-qa="emoji_entry" data-emoji-name="thumbsup">:+1:</button>
            """.trimIndent(),
        )
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals("SLACK_REACTION_OUTCOME_UNCONFIRMED", error.reason)
            assertEquals(0, authorizationChecks, "A disabled picker entry must be rejected before final authorization")
        } finally {
            session.close()
        }
    }

    @Test
    fun `does not retry or report success when the picker click fails after Slack changes the state`() = runBlocking {
        val session = session(
            pickerEntriesHtml = """
                <button type="button"
                        data-qa="emoji_entry"
                        data-emoji-name="thumbsup"
                        data-sphinx-click-failure-after-state-change="true">:+1:</button>
            """.trimIndent(),
        )
        try {
            session.source.readSnapshotsNow()
            var authorizationChecks = 0

            val result = session.source.modifyReactionFromActiveConversation(command()) {
                authorizationChecks += 1
                null
            }

            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionOutcomeUnknown>(failure.error)
            assertEquals("SLACK_REACTION_OUTCOME_UNCONFIRMED", error.reason)
            assertEquals(1, authorizationChecks)

            val observed = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
                session.source.modifyReactionFromActiveConversation(
                    command(requestId = "reaction-after-ambiguous-click"),
                ) {
                    authorizationChecks += 1
                    null
                },
            )
            assertFalse(observed.value.changed)
            assertEquals("added", observed.value.postActionState)
            assertEquals(1, authorizationChecks, "The already-satisfied state must not trigger another authorization or click")
            val clicks = session.source.readSnapshotsNow().single().text
            assertTrue(clicks.contains("[reaction-ui-clicks:1]"), "An ambiguous picker click must not retry the selection click")
        } finally {
            session.close()
        }
    }

    @Test
    fun `reaction modification does not trigger another watcher scan lifecycle`() = runBlocking {
        var scanCallbacks = 0
        val session = session(
            onScanStarted = { scanCallbacks += 1 },
            onScanSucceeded = { scanCallbacks += 1 },
        )
        try {
            session.source.readSnapshotsNow()
            val callbacksAfterInitialFixtureRead = scanCallbacks
            assertTrue(callbacksAfterInitialFixtureRead > 0)

            val result = session.source.modifyReactionFromActiveConversation(command()) { null }

            assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
            assertEquals(
                callbacksAfterInitialFixtureRead,
                scanCallbacks,
                "Reaction mutation must not start a watcher scan or intake cycle",
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses an emoji picker bound to a different message`() = runBlocking {
        val session = session(pickerMessageId = "1795560000.999999")
        try {
            session.source.readSnapshotsNow()
            val result = session.source.modifyReactionFromActiveConversation(command()) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            session.close()
        }
    }

    @Test
    fun `refuses an emoji picker bound to a different conversation`() = runBlocking {
        val session = session(pickerConversationId = "DOTHER")
        try {
            session.source.readSnapshotsNow()
            val result = session.source.modifyReactionFromActiveConversation(command()) { null }
            assertIs<ConnectorResult.Failure>(result)
        } finally {
            session.close()
        }
    }

    @Test
    fun `positive READ evidence alone enables reactions but other values stay blocked`() = runBlocking {
        val readSession = session(withUnreadStateValue = false, readState = "read")
        try {
            readSession.source.readSnapshotsNow()
            assertTrue(readSession.source.supportsEmojiReactions)

            val result = readSession.source.modifyReactionFromActiveConversation(command()) { null }
            assertIs<ConnectorResult.Success<EmojiReactionResult>>(result)
        } finally {
            readSession.close()
        }

        val unknownSession = session(withUnreadStateValue = false, readState = "unread")
        try {
            unknownSession.source.readSnapshotsNow()
            assertTrue(unknownSession.source.supportsEmojiReactions)

            val result = unknownSession.source.modifyReactionFromActiveConversation(command()) { null }
            val failure = assertIs<ConnectorResult.Failure>(result)
            val error = assertIs<ConnectorError.SlackReactionTargetNotConfirmed>(failure.error)
            assertEquals("SLACK_REACTION_CONVERSATION_NOT_READ", error.reason)
        } finally {
            unknownSession.close()
        }
    }

    @Test
    fun `reaction capability requires complete reaction selectors but not optional read-state classification`()  {
        val directory = Files.createTempDirectory("sphinx-slack-reaction-capability")
        try {
            val withoutReactions = PlaywrightSlackMessageSource(
                config = baseConfig(directory, selectors(withReactions = false)),
            )
            assertFalse(withoutReactions.supportsEmojiReactions)
            withoutReactions.close()

            val withoutReadState = PlaywrightSlackMessageSource(
                config = baseConfig(directory, selectors(withReadState = false)),
            )
            assertTrue(withoutReadState.supportsEmojiReactions)
            withoutReadState.close()

            val withoutMessageConversationScope = PlaywrightSlackMessageSource(
                config = baseConfig(
                    directory,
                    selectors().copy(messageConversationIdAttribute = null),
                ),
            )
            assertFalse(withoutMessageConversationScope.supportsEmojiReactions)
            withoutMessageConversationScope.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun command(
        conversationId: String = "DMOCK123",
        workspaceId: String = "TMOCK123",
        messageId: String = "1795560000.123456",
        emoji: String = "thumbsup",
        action: EmojiReactionAction = EmojiReactionAction.ADD,
        requestId: String = "reaction-test-1",
        conversationKind: ConversationKind = ConversationKind.DIRECT_MESSAGE,
        threadRootMessageId: String? = null,
    ) = EmojiReactionCommand(
        message = MessageReference(
            conversation = ScopedConversationReference(
                workspace = WorkspaceReference(
                    provider = ProviderReference(ProviderId("slack"), "Slack"),
                    id = WorkspaceId(workspaceId),
                    displayName = "Sphinx Mock",
                ),
                id = ConversationId(conversationId),
                kind = conversationKind,
            ),
            id = MessageId(messageId),
        ),
        emoji = emoji,
        action = action,
        requestId = requestId,
        threadRootMessageId = threadRootMessageId,
    )

    private fun session(
        conversationId: String = "DMOCK123",
        conversationKindValue: String = "im",
        channelTitle: String = "Sphinx Tester",
        threadReplyMessageId: String? = null,
        duplicateThreadReply: Boolean = false,
        peerUserId: String? = null,
        peerUsername: String? = null,
        readState: String = "read",
        withUnreadStateValue: Boolean = true,
        initialReactionsJson: String = DEFAULT_INITIAL_REACTIONS,
        pickerEntriesHtml: String = DEFAULT_PICKER_ENTRIES,
        duplicateMessageHtml: String = "",
        addReactionButtonDisabled: Boolean = false,
        duplicateAddReactionButton: Boolean = false,
        addReactionButtonLabel: String = "Add reaction",
        addReactionButtonSelector: String = "[data-qa='add_reaction']",
        pickerMessageId: String = "1795560000.123456",
        pickerConversationId: String = conversationId,
        causalPickerOwnership: Boolean = false,
        pickerInitiallyVisible: Boolean = false,
        replacePickerAfterOpen: Boolean = false,
        capturedReactionChipShape: Boolean = false,
        capturedUnknownPressedValue: Boolean = false,
        readOnlyNavigationAttestation: Boolean = false,
        onScanStarted: () -> Unit = {},
        onScanSucceeded: (Boolean) -> Unit = {},
    ): Session {
        val directory = Files.createTempDirectory("sphinx-slack-ui-reaction-test")
        val fixture = directory.resolve("reactions.html")
        Files.writeString(
            fixture,
            fixtureHtml(
                conversationId = conversationId,
                conversationKindValue = conversationKindValue,
                channelTitle = channelTitle,
                threadReplyMessageId = threadReplyMessageId,
                duplicateThreadReply = duplicateThreadReply,
                peerUserId = peerUserId,
                peerUsername = peerUsername,
                readState = readState,
                initialReactionsJson = initialReactionsJson,
                pickerEntriesHtml = pickerEntriesHtml,
                duplicateMessageHtml = duplicateMessageHtml,
                addReactionButtonDisabled = addReactionButtonDisabled,
                duplicateAddReactionButton = duplicateAddReactionButton,
                addReactionButtonLabel = addReactionButtonLabel,
                pickerMessageId = pickerMessageId,
                pickerConversationId = pickerConversationId,
                causalPickerOwnership = causalPickerOwnership,
                pickerInitiallyVisible = pickerInitiallyVisible,
                replacePickerAfterOpen = replacePickerAfterOpen,
                capturedReactionChipShape = capturedReactionChipShape,
                capturedUnknownPressedValue = capturedUnknownPressedValue,
            ),
        )
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://sphinx-lab.slack.com/client/TMOCK123",
                workspaceId = "TMOCK123",
                readOnlyNavigationAttestationWorkspaceId =
                    "TMOCK123".takeIf { readOnlyNavigationAttestation },
                currentUserId = "UMARIUSZ",
                profileDirectory = directory.resolve("profile"),
                cursorFile = directory.resolve("cursor.json"),
                selectors = selectors(
                    addReactionButtonSelector = addReactionButtonSelector,
                    capturedReactionChipShape = capturedReactionChipShape,
                    causalPickerOwnership = causalPickerOwnership,
                    withUnreadStateValue = withUnreadStateValue,
                    withThreadReplies = threadReplyMessageId != null,
                ),
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                headless = true,
                navigationTimeoutMillis = 2_000.0,
            ),
            onScanStarted = onScanStarted,
            onScanSucceeded = onScanSucceeded,
        )
        return Session(source, directory)
    }

    private fun baseConfig(directory: Path, selectors: SlackDomSelectors) = PlaywrightSlackConfig(
        workspaceName = "Sphinx Mock",
        workspaceUrl = "https://sphinx-lab.slack.com/client/TMOCK123",
        workspaceId = "TMOCK123",
        currentUserId = "UMARIUSZ",
        profileDirectory = directory.resolve("profile"),
        cursorFile = directory.resolve("cursor.json"),
        selectors = selectors,
        mockFixturePath = directory.resolve("reactions.html"),
        headless = true,
        navigationTimeoutMillis = 2_000.0,
    )

    private fun selectors(
        withReactions: Boolean = true,
        withReadState: Boolean = true,
        addReactionButtonSelector: String = "[data-qa='add_reaction']",
        capturedReactionChipShape: Boolean = false,
        causalPickerOwnership: Boolean = false,
        withUnreadStateValue: Boolean = true,
        withThreadReplies: Boolean = false,
    ) = SlackDomSelectors(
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
        directMessagePeerRowSelector = "[data-qa='dm-introduction']",
        directMessagePeerMemberSelector = "[data-qa='dm-peer']",
        directMessagePeerMemberIdAttribute = "data-member-id",
        directMessagePeerUsernameSelector = "[data-qa='peer-username']",
        conversationReadStateAttribute = if (withReadState) "data-read-state" else null,
        conversationReadValue = if (withReadState) "read" else null,
        conversationUnreadValue = if (withReadState && withUnreadStateValue) "unread" else null,
        mentionTargetSelector = "[data-member-id]",
        mentionTargetAttribute = "data-member-id",
        threadRootAttribute = "data-thread-root-ts".takeIf { withThreadReplies },
        threadContextSelector = "[data-qa='thread_context']".takeIf { withThreadReplies },
        threadMessageContainers = "[data-qa='thread_message']".takeIf { withThreadReplies },
        threadMessageIdAttribute = "data-thread-message-id".takeIf { withThreadReplies },
        threadMessageSenderIdSelector = "[data-qa='thread_message_sender']".takeIf { withThreadReplies },
        threadMessageSenderIdAttribute = "data-message-sender".takeIf { withThreadReplies },
        threadMessageSenderNameSelector = "[data-qa='thread_message_sender']".takeIf { withThreadReplies },
        threadMessageTimestampSelector = "time[data-thread-ts]".takeIf { withThreadReplies },
        threadMessageTimestampAttribute = "data-thread-ts".takeIf { withThreadReplies },
        threadMessageTextSelector = "[data-qa='thread_message_content']".takeIf { withThreadReplies },
        reactions = if (withReactions) {
            reactionSelectors(addReactionButtonSelector, capturedReactionChipShape, causalPickerOwnership)
        } else {
            null
        },
    )

    private fun reactionSelectors(
        addReactionButtonSelector: String,
        capturedReactionChipShape: Boolean = false,
        causalPickerOwnership: Boolean = false,
    ) = SlackReactionsDomSelectors(
        containerSelector = "[data-qa='message_reactions']",
        reactionButtonSelector = "[data-qa='message_reaction_chip']",
        reactionEmojiAttribute = if (capturedReactionChipShape) "data-stringify-emoji" else "data-emoji-name",
        reactionEmojiElementSelector = if (capturedReactionChipShape) "img[data-qa='emoji']" else null,
        reactionCountAttribute = "data-reaction-count",
        operatorReactedIndicatorSelector = if (capturedReactionChipShape) null else "[data-qa='operator_reacted']",
        operatorReactedAttribute = if (capturedReactionChipShape) "aria-pressed" else null,
        operatorReactedValue = if (capturedReactionChipShape) "true" else null,
        operatorNotReactedValue = if (capturedReactionChipShape) "false" else null,
        addReactionButtonSelector = addReactionButtonSelector,
        pickerRootSelector = "[data-qa='emoji_picker']",
        pickerEmojiSelector = "[data-qa='emoji_entry']",
        pickerEmojiAttribute = "data-emoji-name",
        pickerOwnershipMode = if (causalPickerOwnership) {
            SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON
        } else {
            SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES
        },
        pickerMessageIdAttribute = if (causalPickerOwnership) null else "data-message-id",
        pickerConversationIdAttribute = if (causalPickerOwnership) null else "data-conversation-id",
        pickerCloseSelector = "[data-qa='emoji_picker_close']",
    )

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
        conversationKindValue: String,
        channelTitle: String,
        threadReplyMessageId: String?,
        duplicateThreadReply: Boolean,
        peerUserId: String?,
        peerUsername: String?,
        readState: String,
        initialReactionsJson: String,
        pickerEntriesHtml: String,
        duplicateMessageHtml: String,
        addReactionButtonDisabled: Boolean,
        duplicateAddReactionButton: Boolean,
        addReactionButtonLabel: String,
        pickerMessageId: String,
        pickerConversationId: String,
        causalPickerOwnership: Boolean,
        pickerInitiallyVisible: Boolean,
        replacePickerAfterOpen: Boolean,
        capturedReactionChipShape: Boolean,
        capturedUnknownPressedValue: Boolean,
    ): String = """
        <!doctype html>
        <html lang="en">
          <head><meta charset="utf-8"><title>Sphinx reactions fixture</title></head>
          <body>
            <div data-sphinx-current-route="/client/TMOCK123/$conversationId"></div>
            ${if (peerUserId != null) """
            <div data-qa="dm-introduction">
              <a data-qa="dm-peer" data-member-id="$peerUserId">
                ${peerUsername?.let { "<span data-qa='peer-username'>@$it</span>" } ?: "Peer profile"}
              </a>
            </div>
            """ else ""}
            <nav>
              <a data-qa="channel-sidebar-channel"
                 data-qa-channel-sidebar-channel-id="$conversationId"
                 data-qa-channel-sidebar-channel-type="$conversationKindValue"
                 data-qa-channel-sidebar-channel-is-selected="true"
                 data-read-state="$readState"
                 href="#/client/TMOCK123/$conversationId">Sphinx Tester</a>
            </nav>
            <h2 data-sphinx="conversation-title">$channelTitle</h2>
            <div data-qa="messages">
              <div data-qa="message_container" data-msg-ts="1795560000.123456" data-msg-channel-id="$conversationId">
                <button data-qa="message_sender_name" data-message-sender="UTESTER01">Sphinx Tester</button>
                <div data-qa="message_content">Fixture message awaiting an exact reaction</div>
                <time data-ts="1795560000.123456"></time>
                <a href="/archives/$conversationId/p1795560000123456">permalink</a>
                <div data-qa="message_reactions"></div>
                <button type="button" data-qa="add_reaction" aria-label="$addReactionButtonLabel" ${if (addReactionButtonDisabled) "disabled" else ""}>$addReactionButtonLabel</button>
                ${if (duplicateAddReactionButton) """<button type="button" data-qa="add_reaction" aria-label="$addReactionButtonLabel">Duplicate add reaction</button>""" else ""}
                ${if (threadReplyMessageId != null) """
                  <div data-qa="thread_context" data-thread-root-ts="1795560000.123456">
                    <div data-qa="thread_message" data-thread-message-id="$threadReplyMessageId">
                      <button data-qa="thread_message_sender" data-message-sender="UPEER001">Thread author</button>
                      <div data-qa="thread_message_content">Exact thread reply</div>
                      <time data-thread-ts="$threadReplyMessageId"></time>
                      <div data-qa="message_reactions"></div>
                      <button type="button" data-qa="add_reaction" aria-label="$addReactionButtonLabel">$addReactionButtonLabel</button>
                    </div>
                    ${if (duplicateThreadReply) """
                      <div data-qa="thread_message" data-thread-message-id="$threadReplyMessageId">
                        <button data-qa="thread_message_sender" data-message-sender="UPEER001">Duplicate thread author</button>
                        <div data-qa="thread_message_content">Duplicate reply</div>
                        <time data-thread-ts="$threadReplyMessageId"></time>
                        <div data-qa="message_reactions"></div>
                        <button type="button" data-qa="add_reaction" aria-label="$addReactionButtonLabel">$addReactionButtonLabel</button>
                      </div>
                    """ else ""}
                  </div>
                """ else ""}
              </div>
              $duplicateMessageHtml
            </div>
            <div data-qa="emoji_picker"
                 ${if (causalPickerOwnership) "" else "data-message-id=\"$pickerMessageId\" data-conversation-id=\"$pickerConversationId\""}
                 ${if (pickerInitiallyVisible) "" else "hidden"}>
              $pickerEntriesHtml
              <button type="button" data-qa="emoji_picker_close" aria-label="Close emoji picker">Close</button>
            </div>
            <script>
              (function () {
                const reactionsState = $initialReactionsJson;
                const reactionContainers = document.querySelectorAll('[data-qa="message_reactions"]');
                const container = reactionContainers[${if (threadReplyMessageId != null) 1 else 0}] || reactionContainers[0];
                const picker = document.querySelector('[data-qa="emoji_picker"]');
                let reactionUiClickCount = 0;
                const messageContents = document.querySelectorAll('[data-qa="message_content"], [data-qa="thread_message_content"]');
                const messageContent = messageContents[${if (threadReplyMessageId != null) 1 else 0}] || messageContents[0];

                function noteReactionUiClick() {
                  reactionUiClickCount += 1;
                  if (messageContent) {
                    messageContent.textContent = 'Fixture message awaiting an exact reaction [reaction-ui-clicks:' + reactionUiClickCount + ']';
                  }
                }

                if (messageContent) {
                  messageContent.textContent = 'Fixture message awaiting an exact reaction [reaction-ui-clicks:0]';
                }

                function renderChips() {
                  container.innerHTML = '';
                  reactionsState.forEach(function (reaction) {
                    const chip = document.createElement('button');
                    chip.type = 'button';
                    chip.setAttribute('data-qa', 'message_reaction_chip');
                    chip.setAttribute('data-reaction-count', String(reaction.count));
                    if (${capturedReactionChipShape}) {
                      chip.setAttribute('aria-pressed', ${capturedUnknownPressedValue} ? 'mixed' : (reaction.operatorReacted ? 'true' : 'false'));
                      const emojiImage = document.createElement('img');
                      emojiImage.setAttribute('data-qa', 'emoji');
                      emojiImage.setAttribute('data-stringify-type', 'emoji');
                      emojiImage.setAttribute('data-stringify-emoji', reaction.emoji);
                      emojiImage.setAttribute('width', '16');
                      emojiImage.setAttribute('height', '16');
                      chip.appendChild(emojiImage);
                    } else {
                      chip.setAttribute('data-emoji-name', reaction.emoji);
                      if (reaction.operatorReacted) {
                        const indicator = document.createElement('span');
                        indicator.setAttribute('data-qa', 'operator_reacted');
                        indicator.setAttribute('data-sphinx-you', 'true');
                        if (reaction.indicatorVisible === false) { indicator.hidden = true; }
                        indicator.textContent = 'You';
                        chip.appendChild(indicator);
                      }
                    }
                    chip.addEventListener('click', function () {
                      noteReactionUiClick();
                      if (!reaction.operatorReacted) { return; }
                      reaction.operatorReacted = false;
                      reaction.count = reaction.count - 1;
                      renderChips();
                    });
                    container.appendChild(chip);
                  });
                }

                document.querySelectorAll('[data-qa="add_reaction"]').forEach(function (button) {
                  button.addEventListener('click', function () {
                    noteReactionUiClick();
                    picker.hidden = false;
                    if (${replacePickerAfterOpen}) {
                      window.setTimeout(function () {
                        const replacement = picker.cloneNode(true);
                        replacement.addEventListener('click', function (event) {
                          if (event.target.closest('[data-qa="emoji_entry"]')) {
                            noteReactionUiClick();
                          }
                        });
                        picker.replaceWith(replacement);
                      }, 500);
                    }
                  });
                });

                document.querySelectorAll('[data-qa="emoji_entry"]').forEach(function (entry) {
                  entry.addEventListener('mouseenter', function () {
                    if (!entry.hasAttribute('data-sphinx-click-failure-after-state-change')) { return; }
                    const emoji = entry.getAttribute('data-emoji-name');
                    let existing = null;
                    reactionsState.forEach(function (reaction) {
                      if (reaction.emoji === emoji) { existing = reaction; }
                    });
                    if (existing) {
                      existing.operatorReacted = true;
                      existing.count = existing.count + 1;
                    } else {
                      reactionsState.push({ emoji: emoji, count: 1, operatorReacted: true });
                    }
                    picker.hidden = true;
                    renderChips();
                    entry.remove();
                  }, { once: true });
                  entry.addEventListener('click', function () {
                    noteReactionUiClick();
                    const emoji = entry.getAttribute('data-emoji-name');
                    let existing = null;
                    reactionsState.forEach(function (reaction) {
                      if (reaction.emoji === emoji) { existing = reaction; }
                    });
                    if (existing) {
                      existing.operatorReacted = true;
                      existing.count = existing.count + 1;
                    } else {
                      reactionsState.push({ emoji: emoji, count: 1, operatorReacted: true });
                    }
                    picker.hidden = true;
                    renderChips();
                  });
                });

                const closeButton = document.querySelector('[data-qa="emoji_picker_close"]');
                if (closeButton) {
                  closeButton.addEventListener('click', function () {
                    picker.hidden = true;
                  });
                }

                renderChips();
              })();
            </script>
          </body>
        </html>
    """.trimIndent()

    private companion object {
        const val DEFAULT_INITIAL_REACTIONS = """[{"emoji":"eyes","count":3,"operatorReacted":false}]"""
        const val DEFAULT_PICKER_ENTRIES =
            """<button type="button" data-qa="emoji_entry" data-emoji-name="thumbsup">:+1:</button>"""
    }
}
