package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackUiInventoryCaptureTest {
    private val workspaceId = "T0CJ373PAR1"

    @Test
    fun `channel conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `direct message conversation route is accepted`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/D1234567890",
                workspaceId,
            ),
        )
    }

    @Test
    fun `group direct message route is accepted with trailing route segment`() {
        assertTrue(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId/G1234567890/thread",
                workspaceId,
            ),
        )
    }

    @Test
    fun `workspace root is not a conversation route`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/$workspaceId",
                workspaceId,
            ),
        )
    }

    @Test
    fun `other workspace conversation route is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://app.slack.com/client/TOTHER99/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

    @Test
    fun `non Slack conversation route is rejected`() {
        assertFalse(
            SlackUiInventoryCapture.isConversationRoute(
                "https://example.invalid/client/$workspaceId/C0CHU374G8P",
                workspaceId,
            ),
        )
    }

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
