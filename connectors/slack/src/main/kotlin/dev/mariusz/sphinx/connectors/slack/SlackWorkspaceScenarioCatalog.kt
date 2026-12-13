package dev.mariusz.sphinx.connectors.slack

/**
 * Read-only operator scenario catalogue for capturing the Slack UI before the
 * source workspace expires. Each scenario is captured manually so the operator
 * can avoid opening unread conversations or triggering outbound mutations.
 */
object SlackWorkspaceScenarioCatalog {
    data class Scenario(
        val id: String,
        val area: String,
        val instruction: String,
        val risk: Risk = Risk.READ_ONLY,
        val requiresManualNavigation: Boolean = true,
    )

    enum class Risk { READ_ONLY, MAY_CHANGE_READ_STATE, FORBIDDEN_MUTATION }

    val scenarios: List<Scenario> = listOf(
        Scenario("workspace-shell", "workspace", "Capture the initial workspace shell and sidebar."),
        Scenario("channel-list", "navigation", "Expand channel groups and capture the visible channel list."),
        Scenario("channel-details", "channel", "Open a channel details panel only when it is safe to do so."),
        Scenario("channel-switch", "navigation", "Switch between already-read channels; capture the destination state."),
        Scenario("message-hover-actions", "messages", "Hover a message and capture the available action toolbar."),
        Scenario("message-overflow-menu", "messages", "Open the message overflow menu; do not select an action."),
        Scenario("composer-empty", "composer", "Capture the empty message composer and formatting controls."),
        Scenario("composer-formatting", "composer", "Open formatting controls without typing or sending a message."),
        Scenario("emoji-picker-open", "emoji", "Open the emoji picker without selecting an emoji."),
        Scenario("emoji-picker-search", "emoji", "Search for a common emoji; do not select it."),
        Scenario("custom-emoji", "emoji", "Capture the custom emoji tab/list if available."),
        Scenario("reaction-picker", "reactions", "Open the reaction picker from a message; do not add a reaction."),
        Scenario(
            "thread-panel",
            "threads",
            "Open a thread only if opening it cannot alter unread state.",
            risk = Risk.MAY_CHANGE_READ_STATE,
        ),
        Scenario(
            "thread-reply-composer",
            "threads",
            "Capture the empty thread reply composer; do not submit.",
            risk = Risk.MAY_CHANGE_READ_STATE,
        ),
        Scenario(
            "global-threads",
            "threads",
            "Open the global Threads view only when the workspace's unread state can be preserved.",
            risk = Risk.MAY_CHANGE_READ_STATE,
        ),
        Scenario("user-profile-popover", "profiles", "Open a user profile popover from a visible avatar."),
        Scenario("user-profile-full", "profiles", "Open the full profile view from a profile popover."),
        Scenario("search-empty", "search", "Focus the global search field without submitting a query."),
        Scenario("search-autocomplete", "search", "Type a synthetic/non-sensitive query and capture suggestions; clear it afterwards."),
        Scenario(
            "search-results",
            "search",
            "Capture search results only when opening a result cannot change unread state.",
            risk = Risk.MAY_CHANGE_READ_STATE,
        ),
        Scenario("search-filters", "search", "Open search filters and capture their controls without applying changes."),
        Scenario("attachment-preview", "attachments", "Open a safe preview for an attachment the operator is allowed to view."),
        Scenario("modal-and-tooltip", "overlays", "Capture a non-destructive modal and tooltip state."),
        Scenario("keyboard-navigation", "accessibility", "Capture focus states using read-only keyboard navigation."),
    )

    fun find(id: String): Scenario? = scenarios.firstOrNull { it.id == id }

    fun render(): String = buildString {
        appendLine("Slack UI capture scenarios (" + scenarios.size + ")")
        appendLine("Use: scenario start <id>, perform the read-only UI step, scenario finish")
        appendLine("Never send/edit/delete messages, add/remove reactions, mark unread, join, or invite.")
        scenarios.forEach { scenario ->
            appendLine()
            append(scenario.id)
            append(" [")
            append(scenario.area)
            append("] ")
            append(scenario.instruction)
        }
    }
}
