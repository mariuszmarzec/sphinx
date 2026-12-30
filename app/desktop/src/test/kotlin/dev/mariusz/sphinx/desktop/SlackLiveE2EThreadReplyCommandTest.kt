package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.time.Instant
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SlackLiveE2EThreadReplyCommandTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T0123456789"),
        displayName = "Sphinx Test",
    )
    private val operator = UserReference(workspace, UserId("U0123456789"), "Operator")

    @Test
    fun `builds replies from the confirmed root for channels DMs and group DMs`() {
        val cases = listOf(
            MessagingDestination.Channel(workspace, ConversationId("C01234567"), "test", "test") to
                sentRoot("C01234567", ConversationKind.PUBLIC_CHANNEL),
            MessagingDestination.User(workspace, UserId("U01234568"), "Test user") to
                sentRoot("D01234567", ConversationKind.DIRECT_MESSAGE),
            // Destination resolution may not expose participants from history.
            // The live Playwright sender must prove the complete set from the exact group header.
            MessagingDestination.GroupDirectMessage(
                workspace,
                ConversationId("G01234567"),
                "Test group",
                participants = null,
            ) to sentRoot("G01234567", ConversationKind.GROUP_DIRECT_MESSAGE),
        )

        cases.forEachIndexed { index, (destination, root) ->
            val requestId = "thread-reply-request-$index"
            val command = buildSlackLiveE2EThreadReplyCommand(
                destination = destination,
                sentRoot = root,
                body = "Reply body $index",
                requestId = requestId,
            )

            assertEquals(destination, command.destination)
            assertEquals("Reply body $index", command.body)
            assertEquals(root.message.reference, command.thread?.rootMessage)
            assertEquals(requestId, command.requestId)
        }
    }

    @Test
    fun `refuses a root returned for another conversation`() {
        val root = sentRoot("C01234567", ConversationKind.PUBLIC_CHANNEL)
        val otherChannel = MessagingDestination.Channel(workspace, ConversationId("C76543210"))

        assertFailsWith<IllegalArgumentException> {
            buildSlackLiveE2EThreadReplyCommand(
                destination = otherChannel,
                sentRoot = root,
                body = "Must not be attached to another root",
                requestId = "wrong-root-request",
            )
        }
    }

    @Test
    fun `refuses a reply when the first send did not return a top-level message`() {
        val root = sentRoot("C01234567", ConversationKind.PUBLIC_CHANNEL)
        val alreadyAReply = root.copy(
            message = root.message.copy(
                thread = dev.mariusz.sphinx.domain.ThreadReference(root.message.reference),
            ),
        )

        assertFailsWith<IllegalArgumentException> {
            buildSlackLiveE2EThreadReplyCommand(
                destination = MessagingDestination.Channel(workspace, ConversationId("C01234567")),
                sentRoot = alreadyAReply,
                body = "Must not be nested under an unknown parent",
                requestId = "nested-root-request",
            )
        }
    }

    private fun sentRoot(conversationId: String, kind: ConversationKind): SentMessage {
        val conversation = ScopedConversationReference(workspace, ConversationId(conversationId), kind)
        return SentMessage(
            NormalizedMessage(
                reference = MessageReference(conversation, MessageId("1799000000.123456")),
                author = operator,
                sentAt = Instant.parse("2026-12-30T12:00:00Z"),
                body = "Confirmed root message",
            ),
        )
    }
}
