package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SlackWorkspaceScenarioCatalogTest {
    @Test
    fun `catalog covers requested Slack interaction surfaces`() {
        val ids = SlackWorkspaceScenarioCatalog.scenarios.map { it.id }.toSet()

        assertTrue(ids.containsAll(setOf(
            "workspace-shell",
            "channel-list",
            "channel-details",
            "channel-switch",
            "message-hover-actions",
            "message-overflow-menu",
            "composer-empty",
            "composer-formatting",
            "emoji-picker-open",
            "emoji-picker-search",
            "custom-emoji",
            "reaction-picker",
            "thread-panel",
            "thread-reply-composer",
            "global-threads",
            "user-profile-popover",
            "user-profile-full",
            "search-empty",
            "search-autocomplete",
            "search-results",
            "search-filters",
            "attachment-preview",
            "modal-and-tooltip",
            "keyboard-navigation",
        )))
        assertEquals(ids.size, SlackWorkspaceScenarioCatalog.scenarios.size, "Scenario IDs must be unique")
    }

    @Test
    fun `every scenario has explicit classification and safe defaults`() {
        assertTrue(SlackWorkspaceScenarioCatalog.scenarios.isNotEmpty())
        // All scenarios are explicitly classified; unknown risk would be UNSAFE
        assertTrue(SlackWorkspaceScenarioCatalog.scenarios.all {
            it.risk in listOf(SlackWorkspaceScenarioCatalog.Risk.READ_ONLY, SlackWorkspaceScenarioCatalog.Risk.MAY_CHANGE_READ_STATE)
        })
        // Manual navigation is the default
        assertTrue(SlackWorkspaceScenarioCatalog.scenarios.all {
            it.requiresManualNavigation
        })
    }

    @Test
    fun `scenario lookup is exact and unknown labels are rejected`() {
        assertNotNull(SlackWorkspaceScenarioCatalog.find("emoji-picker-search"))
        assertFalse(SlackWorkspaceScenarioCatalog.find("send-message") != null)
    }

    @Test
    fun `rendered checklist explains capture sequence and prohibited mutations`() {
        val rendered = SlackWorkspaceScenarioCatalog.render()

        assertTrue(rendered.contains("scenario start <id>"))
        assertTrue(rendered.contains("emoji-picker-open"))
        assertTrue(rendered.contains("global-threads"))
        assertTrue(rendered.contains("Never send/edit/delete messages"))
    }
}
