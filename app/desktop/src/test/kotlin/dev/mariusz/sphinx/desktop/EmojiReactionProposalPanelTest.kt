package dev.mariusz.sphinx.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import dev.mariusz.sphinx.application.EmojiReactionProposal
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmojiReactionProposalPanelTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `confirm and cancel forward the exact workspace and request identity`() = runComposeUiTest {
        val proposal = proposal()
        val confirmations = mutableListOf<Pair<String, String>>()
        val cancellations = mutableListOf<Pair<String, String>>()

        setContent {
            MaterialTheme {
                EmojiReactionProposalPanel(
                    proposals = listOf(proposal),
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = { workspace, request -> confirmations += workspace to request },
                    onCancel = { workspace, request -> cancellations += workspace to request },
                )
            }
        }

        onNodeWithText("Slack · workspace T-TEST").assertExists()
        onNodeWithText("PUBLIC_CHANNEL · conversation C-TEST · message 1794935736.924989").assertExists()
        onNodeWithText("ADD reaction :thumbsup:").assertExists()
        onNodeWithTag(EMOJI_REACTION_CONFIRM_BUTTON_TAG).assertIsEnabled().performClick()
        onNodeWithTag(EMOJI_REACTION_CANCEL_BUTTON_TAG).assertIsEnabled().performClick()

        assertEquals(listOf("T-TEST" to proposal.requestId), confirmations)
        assertEquals(listOf("T-TEST" to proposal.requestId), cancellations)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `confirming proposal explains unknown outcome and exposes no retry action`() = runComposeUiTest {
        setContent {
            MaterialTheme {
                EmojiReactionProposalPanel(
                    proposals = listOf(proposal(status = EmojiReactionProposalStatus.CONFIRMING)),
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = { _, _ -> error("Confirm must not be offered for an in-flight proposal") },
                    onCancel = { _, _ -> error("Cancel must not be offered after the one-time claim") },
                )
            }
        }

        onNodeWithText("Confirmation was claimed. The outcome may be unknown; do not retry this request.").assertExists()
        onNodeWithTag(EMOJI_REACTION_CONFIRM_BUTTON_TAG).assertDoesNotExist()
        onNodeWithTag(EMOJI_REACTION_CANCEL_BUTTON_TAG).assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `empty panel remains absent without a status message`() = runComposeUiTest {
        setContent {
            MaterialTheme {
                EmojiReactionProposalPanel(
                    proposals = emptyList(),
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = { _, _ -> },
                    onCancel = { _, _ -> },
                )
            }
        }
        onNodeWithText("Prepared Slack reactions — operator review").assertDoesNotExist()
        assertTrue(true)
    }

    private fun proposal(status: EmojiReactionProposalStatus = EmojiReactionProposalStatus.PENDING_REVIEW): EmojiReactionProposal {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T-TEST"),
        )
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C-TEST"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        val message = MessageReference(conversation, MessageId("1794935736.924989"))
        return EmojiReactionProposal(
            requestId = "reaction-ui-test",
            status = status,
            message = message,
            canonicalDestination = "slack://T-TEST/channel/C-TEST",
            emoji = "thumbsup",
            action = EmojiReactionAction.ADD,
            preparedAt = Instant.parse("2026-12-17T10:00:00Z"),
            expiresAt = Instant.parse("2026-12-17T10:05:00Z"),
        )
    }
}
