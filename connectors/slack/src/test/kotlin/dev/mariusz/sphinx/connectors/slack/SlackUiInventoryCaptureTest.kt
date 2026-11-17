package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackUiInventoryCaptureTest {
    private val workspaceId = "T0CJ373PAR1"

    @Test
    fun `workspace root without trailing slash is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId",
                workspaceId,
            ),
        )
    }

    @Test
    fun `workspace root with trailing slash is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId/",
                workspaceId,
            ),
        )
    }

    @Test
    fun `conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `other workspace is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/TOTHER99/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `lookalike workspace path is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://app.slack.com/client/${workspaceId}OTHER",
                workspaceId,
            ),
        )
    }

    @Test
    fun `non Slack host is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isAllowedWorkspacePage(
                "https://example.invalid/client/$workspaceId",
                workspaceId,
            ),
        )
    }
}
