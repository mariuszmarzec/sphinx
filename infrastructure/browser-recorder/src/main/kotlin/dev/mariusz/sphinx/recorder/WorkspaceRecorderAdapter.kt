package dev.mariusz.sphinx.recorder

/**
 * Provider-neutral risk assigned to a named UI action or capture scenario.
 * UNKNOWN is deliberately not treated as read-only.
 */
enum class WorkspaceActionClassification {
    READ_ONLY,
    MAY_CHANGE_READ_STATE,
    MAY_CHANGE_WORKSPACE_STATE,
    FORBIDDEN,
    UNKNOWN,
}

/** A provider scenario exposed to generic recorder tooling. */
data class WorkspaceRecorderScenario(
    val id: String,
    val category: String,
    val description: String,
    val classification: WorkspaceActionClassification,
    val requiresManualNavigation: Boolean = true,
)

/**
 * Contract implemented by provider adapters around the generic recorder.
 *
 * Adapters discover their capture scenarios, enforce their workspace URL
 * boundary, and classify actions before any operator or automation attempts
 * them. An unknown action must always be classified as UNKNOWN.
 */
interface WorkspaceRecorderAdapter {
    val providerId: String

    fun discoverScenarios(): List<WorkspaceRecorderScenario>

    /** Returns true only for HTTPS pages inside the configured workspace. */
    fun isWorkspaceUrlAllowed(url: String): Boolean

    /**
     * Optional provider-specific JavaScript predicate for workspace UI readiness.
     * Return null to use the recorder's generic visible-control heuristic.
     */
    fun workspaceUiReadyScript(): String? = null

    /**
     * Provider-specific confirmation that an app-rail no-op is expected because the
     * current route already belongs to that destination (for example a channel route
     * nested under Slack Home). This defaults to false so no-op clicks remain blockers.
     */
    fun isAppRailDestinationSatisfiedByCurrentView(dataQa: String, currentUrl: String): Boolean = false

    /**
     * Optional provider-specific JavaScript that returns the data-item-key values
     * for currently selected, replayable navigation destinations not represented
     * in the URL (for example Slack's route-less sidebar views). Returned keys must
     * identify visible tree/list items that the adapter classifies as allowed actions.
     */
    fun selectedNavigationItemKeysScript(): String? = null

    /** Unknown action identifiers must return [WorkspaceActionClassification.UNKNOWN]. */
    fun classifyAction(actionId: String): WorkspaceActionClassification
}


/**
 * Shared enforcement used by recorder entry points before and after an
 * operator-supplied action. The default is deny: only READ_ONLY proceeds.
 */
object WorkspaceRecorderActionGuard {
    fun requireReadOnly(
        adapter: WorkspaceRecorderAdapter,
        actionId: String,
        currentUrl: String,
    ) {
        require(adapter.providerId.isNotBlank()) { "Recorder adapter provider ID must not be blank." }
        require(adapter.isWorkspaceUrlAllowed(currentUrl)) {
            "Action is outside the configured provider workspace boundary."
        }
        val classification = adapter.classifyAction(actionId)
        require(classification == WorkspaceActionClassification.READ_ONLY) {
            "Action is not allowed by the recorder: classification is " + classification.name +
                "; only READ_ONLY actions may be recorded."
        }
    }
}
