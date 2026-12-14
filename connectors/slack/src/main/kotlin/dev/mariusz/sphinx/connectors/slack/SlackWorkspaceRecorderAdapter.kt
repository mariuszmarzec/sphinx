package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.recorder.WorkspaceActionClassification
import dev.mariusz.sphinx.recorder.WorkspaceRecorderAdapter
import dev.mariusz.sphinx.recorder.WorkspaceRecorderScenario
import dev.mariusz.sphinx.recorder.WorkspaceUrlPolicy

/**
 * Slack-specific implementation of the generic authenticated workspace
 * recorder contract. No Slack selectors or route rules leak into recorder core.
 */
class SlackWorkspaceRecorderAdapter(
    workspaceId: String,
    allowedHosts: Set<String> = setOf("app.slack.com"),
) : WorkspaceRecorderAdapter {
    init {
        require(workspaceId.matches(Regex("^T[A-Z0-9]{6,20}$"))) { "Invalid Slack workspace ID." }
    }

    private val urlPolicy = WorkspaceUrlPolicy(
        allowedHosts = allowedHosts,
        allowedPathPrefixes = setOf("/client/$workspaceId"),
    )

    override val providerId: String = "slack"

    override fun discoverScenarios(): List<WorkspaceRecorderScenario> =
        SlackWorkspaceScenarioCatalog.scenarios.map { scenario ->
            WorkspaceRecorderScenario(
                id = scenario.id,
                category = scenario.area,
                description = scenario.instruction,
                classification = when (scenario.risk) {
                    SlackWorkspaceScenarioCatalog.Risk.READ_ONLY -> WorkspaceActionClassification.READ_ONLY
                    SlackWorkspaceScenarioCatalog.Risk.MAY_CHANGE_READ_STATE ->
                        WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE
                    SlackWorkspaceScenarioCatalog.Risk.FORBIDDEN_MUTATION ->
                        WorkspaceActionClassification.FORBIDDEN
                },
                requiresManualNavigation = scenario.requiresManualNavigation,
            )
        }

    override fun isWorkspaceUrlAllowed(url: String): Boolean =
        urlPolicy.isAllowedWorkspaceUrl(url)

    /**
     * Slack can render its global chrome and Help flexpane before the selected
     * workspace view has hydrated. Require the actual content/navigation surface
     * for the active route before replaying a captured view.
     */
    override fun workspaceUiReadyScript(): String = """
        () => {
          const visible = (el) => {
            if (!el) return false;
            const rect = el.getBoundingClientRect();
            const style = getComputedStyle(el);
            return rect.width > 0 && rect.height > 0 &&
              style.display !== "none" && style.visibility !== "hidden" &&
              style.pointerEvents !== "none" && !el.closest('[aria-hidden="true"]');
          };
          const hasVisible = (selector) =>
            Array.from(document.querySelectorAll(selector)).some(visible);
          const route = location.pathname;
          if (route.endsWith("/activity-inbox") || route.endsWith("/activity-inbox/")) {
            const visibleActivityTabs = Array.from(document.querySelectorAll(
              '[role="tablist"] [role="tab"][data-qa^="activity-saved-view-tab-"]'
            )).filter(visible);
            return visibleActivityTabs.length >= 2;
          }
          return hasVisible('[data-qa="channel-sidebar"]') &&
            hasVisible('[data-qa="view_header"]');
        }
    """.trimIndent()

    override fun classifyAction(actionId: String): WorkspaceActionClassification {
        val normalized = actionId.trim().lowercase().replace(Regex("[_\\s]+"), "-")
        if (normalized.isBlank()) return WorkspaceActionClassification.UNKNOWN

        if (normalized in FORBIDDEN_ACTIONS) return WorkspaceActionClassification.FORBIDDEN

        val scenario = SlackWorkspaceScenarioCatalog.find(normalized)
            ?: return when (normalized) {
                "open-thread", "open-conversation", "switch-channel", "open-direct-message" ->
                    WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE
                else -> WorkspaceActionClassification.UNKNOWN
            }

        return when (scenario.risk) {
            SlackWorkspaceScenarioCatalog.Risk.READ_ONLY -> WorkspaceActionClassification.READ_ONLY
            SlackWorkspaceScenarioCatalog.Risk.MAY_CHANGE_READ_STATE ->
                WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE
            SlackWorkspaceScenarioCatalog.Risk.FORBIDDEN_MUTATION ->
                WorkspaceActionClassification.FORBIDDEN
        }
    }

    private companion object {
        val FORBIDDEN_ACTIONS = setOf(
            "send", "send-message", "send-thread-reply", "submit-message",
            "edit-message", "delete-message", "add-reaction", "remove-reaction",
            "mark-read", "mark-unread", "join-channel", "leave-channel",
            "invite-user", "pin-message", "unpin-message", "upload-file",
        )
    }
}
