package dev.mariusz.sphinx.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import dev.mariusz.sphinx.application.ManualSendProposal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ManualSendProposalPanelTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `disabled confirm cannot invoke callback while cancel remains available`() = runComposeUiTest {
        val confirmations = mutableListOf<String>()
        val cancellations = mutableListOf<String>()
        val proposal = proposal()

        setContent {
            MaterialTheme {
                ManualSendProposalPanel(
                    proposals = listOf(proposal),
                    canConfirm = false,
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = confirmations::add,
                    onCancel = cancellations::add,
                )
            }
        }

        onNodeWithText("Sphinx Tester").assertExists()
        onNodeWithText("slack://T0CJ373PAR1/channel/C0CK3QVB8AC").assertExists()
        onNodeWithText("Reply in thread — root timestamp: 1794935682.674949").assertExists()
        onNodeWithText("Exact message body").assertExists()
        onNodeWithText(proposal.body).assertExists()
        onNodeWithText("Expires: ${proposal.expiresAt}").assertExists()
        onNodeWithText(
            "Sending is disabled. Slack SEND_MESSAGES remains unavailable until the real composer and send interaction are validated.",
        ).assertExists()

        onNodeWithTag(MANUAL_SEND_CONFIRM_BUTTON_TAG).assertIsNotEnabled()
        // A disabled semantics action must not reach the operator confirmation callback.
        runCatching { onNodeWithTag(MANUAL_SEND_CONFIRM_BUTTON_TAG).performClick() }
        assertTrue(confirmations.isEmpty())

        onNodeWithTag(MANUAL_SEND_CANCEL_BUTTON_TAG).assertIsEnabled().performClick()
        assertEquals(listOf(proposal.confirmationId), cancellations)
        assertTrue(confirmations.isEmpty())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `enabled confirm invokes the exact proposal callback once`() = runComposeUiTest {
        val confirmations = mutableListOf<String>()
        val cancellations = mutableListOf<String>()
        val proposal = proposal()

        setContent {
            MaterialTheme {
                ManualSendProposalPanel(
                    proposals = listOf(proposal),
                    canConfirm = true,
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = confirmations::add,
                    onCancel = cancellations::add,
                )
            }
        }

        onNodeWithTag(MANUAL_SEND_CONFIRM_BUTTON_TAG).assertIsEnabled().performClick()

        assertEquals(listOf(proposal.confirmationId), confirmations)
        assertTrue(cancellations.isEmpty())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `empty panel remains absent without a status message`() = runComposeUiTest {
        setContent {
            MaterialTheme {
                ManualSendProposalPanel(
                    proposals = emptyList(),
                    canConfirm = false,
                    statusMessage = null,
                    onCopy = {},
                    onConfirm = {},
                    onCancel = {},
                )
            }
        }

        onNodeWithText("Prepared messages — operator review").assertDoesNotExist()
    }

    private fun proposal() = ManualSendProposal(
        confirmationId = "opaque-test-confirmation-id",
        destinationLabel = "Sphinx Tester",
        destinationAddress = "slack://T0CJ373PAR1/channel/C0CK3QVB8AC",
        body = "Exact test body — preserve & review this text.",
        preparedAt = Instant.parse("2026-11-29T12:00:00Z"),
        expiresAt = Instant.parse("2026-11-29T12:05:00Z"),
        requestId = "manual-send-ui-test",
        threadRootMessageId = "1794935682.674949",
    )
}
