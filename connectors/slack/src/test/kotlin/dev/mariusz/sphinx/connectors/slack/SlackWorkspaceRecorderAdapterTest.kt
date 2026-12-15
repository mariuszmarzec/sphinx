package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.recorder.WorkspaceActionClassification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackWorkspaceRecorderAdapterTest {
    private val adapter = SlackWorkspaceRecorderAdapter(
        workspaceId = "T0CJ373PAR1",
        allowedHosts = setOf("app.slack.com", "sphinx-lab.slack.com"),
    )

    @Test
    fun discoversTheSlackScenarioCatalogThroughTheGenericContract() {
        assertEquals("slack", adapter.providerId)
        assertEquals(
            SlackWorkspaceScenarioCatalog.scenarios.map { it.id },
            adapter.discoverScenarios().map { it.id },
        )
    }

    @Test
    fun rejectsUrlsOutsideTheConfiguredWorkspaceBoundary() {
        assertTrue(adapter.isWorkspaceUrlAllowed("https://app.slack.com/client/T0CJ373PAR1"))
        assertTrue(adapter.isWorkspaceUrlAllowed("https://sphinx-lab.slack.com/client/T0CJ373PAR1/C12345678"))
        assertFalse(adapter.isWorkspaceUrlAllowed("https://app.slack.com/client/TOTHER123/C12345678"))
        assertFalse(adapter.isWorkspaceUrlAllowed("https://evil-slack.com/client/T0CJ373PAR1"))
        assertFalse(adapter.isWorkspaceUrlAllowed("http://app.slack.com/client/T0CJ373PAR1"))
    }

    @Test
    fun workspaceReadinessRequiresTheRenderedSlackContentSurface() {
        val script = adapter.workspaceUiReadyScript() ?: error("Slack readiness script must be provided")
        assertTrue(script.contains("data-qa=\"channel-sidebar\""))
        assertTrue(script.contains("data-qa=\"view_header\""))
        assertTrue(script.contains("[role=\"tablist\"]"))
        assertTrue(script.contains("[role=\"tab\"]"))
        assertTrue(script.contains("data-qa^=\"activity-saved-view-tab-\""))
        assertTrue(script.contains("visibleActivityTabs.length >= 1"))
        assertFalse(script.contains("activity-inbox-sidebar-header-title"))
    }

    @Test
    fun classifiesMutatingAndReadStateSensitiveActionsFailClosed() {
        assertEquals(WorkspaceActionClassification.FORBIDDEN, adapter.classifyAction("send-message"))
        assertEquals(WorkspaceActionClassification.FORBIDDEN, adapter.classifyAction("delete_message"))
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("thread-panel"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("open-thread"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("thread-reply-composer"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("global-threads"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("message-hover-actions"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("channel-sidebar-channel"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("C12345678"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("G12345678"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("Reply in thread"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("Vall_threads"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("sectionHeading-LCHANNELS"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("more-actions"),
        )
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction("future-action"))
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction(" "))
    }
}
