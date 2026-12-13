package dev.mariusz.sphinx.recorder

/**
 * Provider-neutral risk assigned to a named UI action or capture scenario.
 * UNKNOWN is deliberately not treated as read-only.
 */
enum class WorkspaceActionClassification {
    READ_ONLY,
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

    /** Unknown action identifiers must return [WorkspaceActionClassification.UNKNOWN]. */
    fun classifyAction(actionId: String): WorkspaceActionClassification
}
