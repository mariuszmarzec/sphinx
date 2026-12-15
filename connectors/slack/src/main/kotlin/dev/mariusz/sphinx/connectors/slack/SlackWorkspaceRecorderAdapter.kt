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
    private val workspaceId: String,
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

    override fun isAppRailDestinationSatisfiedByCurrentView(dataQa: String, currentUrl: String): Boolean {
        if (!isWorkspaceUrlAllowed(currentUrl)) return false
        val segments = runCatching {
            java.net.URI(currentUrl).path.split('/').filter(String::isNotBlank)
        }.getOrNull() ?: return false
        if (segments.size < 2 || segments[0] != "client" || segments[1] != workspaceId) return false

        return when (dataQa) {
            "tab_rail_home_button" ->
                (segments.size == 2) ||
                    (segments.size == 3 && segments[2].matches(Regex("^[CG][A-Z0-9]{6,20}$")))
            // The workspace DMs tab is already satisfied when Slack is on /dms
            // or a conversation nested under that section.
            "tab_rail_dms_button" -> segments.size >= 3 && segments[2] == "dms"
            else -> false
        }
    }

    /**
     * Slack can render its global chrome and Help flexpane before the selected
     * workspace view has hydrated. Require the actual content/navigation surface
     * for the active route before replaying a captured view.
     *
     * For Activity Inbox, the workspace UI may appear before all activity tabs
     * have hydrated. We relax the tab count requirement because the selected tab
     * state is part of the view identity (overlayKey.selectedItems). The core
     * content surface must be present, but 1+ visible tabs is acceptable during
     * restoration as hydration completes.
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

          // Slack's app-rail destinations have different page shells. A global
          // channel-sidebar + view_header requirement rejects valid DMs, Files,
          // Agents and route-less Home subviews such as Directories.
          if (route.endsWith("/activity-inbox") || route.endsWith("/activity-inbox/")) {
            const visibleActivityTabs = Array.from(document.querySelectorAll(
              '[role="tablist"] [role="tab"][data-qa^="activity-saved-view-tab-"]'
            )).filter(visible);
            return visibleActivityTabs.length >= 1;
          }
          if (route.endsWith("/dms") || route.endsWith("/dms/")) {
            return hasVisible('[data-qa="dms_tab_page__destination-input"]') ||
              hasVisible('[data-qa="dms_channel"]');
          }
          if (route.endsWith("/unified-files") || route.endsWith("/unified-files/")) {
            // Browse/Media/Canvases/Lists expose the shared browser prefix. The
            // Deleted destination is different: its empty state is rendered in
            // the primary view without any unfied_files_browser_* elements.
            return hasVisible('[data-qa^="unfied_files_browser_"]') ||
              hasVisible('.p-view_contents--primary h3');
          }
          if (route.endsWith("/platform") || route.endsWith("/platform/")) {
            return hasVisible('[data-qa="agent_browser_tabbed_view_header_title"]') ||
              hasVisible('[data-qa="agent-sessions-filter-input_input"]');
          }

          // Conversation routes and Home's route-less subviews intentionally
          // share the workspace URL. The stable view identity check that follows
          // this readiness gate distinguishes Threads, Directories and channels.
          const routeSegments = route.split("/").filter(Boolean);
          const lastRouteSegment = routeSegments[routeSegments.length - 1] || "";
          if (routeSegments.length === 3 && /^[CDG][A-Z0-9]{6,20}$/i.test(lastRouteSegment)) {
            return hasVisible('[data-qa="view_header"]');
          }
          if (routeSegments.length === 2 && routeSegments[0] === "client") {
            return hasVisible('[data-qa="channel-sidebar"]');
          }

          return hasVisible('[data-qa="channel-sidebar"]') ||
            hasVisible('[data-qa="view_header"]');
        }
    """.trimIndent()

    override fun classifyAction(actionId: String): WorkspaceActionClassification {
        val normalized = actionId.trim().lowercase().replace(Regex("[_\\s]+"), "-")
        if (normalized.isBlank()) return WorkspaceActionClassification.UNKNOWN

        if (normalized in FORBIDDEN_ACTIONS || FORBIDDEN_ACTIONS.any { normalized.startsWith("$it-") }) {
            return WorkspaceActionClassification.FORBIDDEN
        }

        // Files navigation keys can begin with D (for example DeletedUnifiedFiles),
        // so classify the explicit secondary-navigation allowlist before matching D-prefixed
        // Slack conversation IDs. Otherwise a 19-character Files key looks like a DM ID.
        if (normalized in FILES_NAVIGATION_ITEMS ||
            normalized.matches(Regex("^fs[a-z0-9]{6,20}$")) ||
            normalized.matches(Regex("^empty-collection-fs[a-z0-9]{6,20}$"))
        ) {
            return WorkspaceActionClassification.READ_ONLY
        }

        // Stable Slack DOM identifiers discovered in the Sphinx Lab workspace.
        // Opening these destinations is navigation, but it can mark unread content as read.
        if (normalized == "channel-sidebar-channel" ||
            normalized.matches(Regex("^[cdg][a-z0-9]{6,20}$")) ||
            normalized == "vall-threads" ||
            normalized in setOf(
                "reply-in-thread", "open-thread", "open-conversation",
                "switch-channel", "open-direct-message",
            ) ||
            normalized.startsWith("tab-rail-")
        ) {
            return WorkspaceActionClassification.MAY_CHANGE_READ_STATE
        }
        // Home sidebar destinations are explicit navigation surfaces. They do
        // not submit messages or change membership; keep them allowlisted while
        // generic menu, profile, emoji and more-actions triggers remain UNKNOWN.
        if (normalized.startsWith("sectionheading-") ||
            normalized in setOf(
                "unified-directory", "channel-sidebar-directories-link",
                "pbrowse-huddles", "pdrafts",
            )
        ) {
            return WorkspaceActionClassification.READ_ONLY
        }

        val scenario = SlackWorkspaceScenarioCatalog.find(normalized)
            ?: return when (normalized) {
                "open-thread", "open-conversation", "switch-channel", "open-direct-message" ->
                    WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                else -> WorkspaceActionClassification.UNKNOWN
            }

        return when (scenario.risk) {
            SlackWorkspaceScenarioCatalog.Risk.READ_ONLY -> WorkspaceActionClassification.READ_ONLY
            SlackWorkspaceScenarioCatalog.Risk.MAY_CHANGE_READ_STATE ->
                WorkspaceActionClassification.MAY_CHANGE_READ_STATE
            SlackWorkspaceScenarioCatalog.Risk.FORBIDDEN_MUTATION ->
                WorkspaceActionClassification.FORBIDDEN
        }
    }

    private companion object {
        val FILES_NAVIGATION_ITEMS = setOf(
            "browseunifiedfiles", "browseunifiedfilescanvases",
            "browseunifiedfileslists", "browseunifiedfilesmedia",
            "deletedunifiedfiles",
        )
        val FORBIDDEN_ACTIONS = setOf(
            "send", "send-message", "send-thread-reply", "submit-message",
            "edit-message", "delete-message", "add-reaction", "remove-reaction",
            "mark-read", "mark-unread", "join-channel", "leave-channel",
            "invite-user", "pin-message", "unpin-message", "upload-file",
        )
    }
}
