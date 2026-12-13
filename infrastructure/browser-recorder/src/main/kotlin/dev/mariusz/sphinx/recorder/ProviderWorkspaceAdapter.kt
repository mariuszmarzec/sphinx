package dev.mariusz.sphinx.recorder

import kotlinx.serialization.Serializable

/**
 * Provider-neutral contract for workspace-specific recorder adapters.
 *
 * The generic [BrowserWorkspaceRecorder] core is deliberately free of provider-
 * specific routes, selectors, and mutation logic. All provider knowledge
 * lives in adapter implementations that satisfy this contract.
 *
 * Adapters MUST NOT perform workspace mutations on their own. They expose
 * only reviewed, read-only navigation and capture actions.
 *
 * This interface is implemented by provider modules (e.g., Slack adapter)
 * and consumed by operator-facing capture tools.
 */
interface ProviderWorkspaceAdapter {

    /**
     * Unique provider identifier used in canonical addresses and diagnostics.
     * Example: "slack", "teams".
     */
    val providerId: String

    /**
     * Human-readable provider name for operator UI.
     */
    val providerName: String

    /**
     * Returns the [WorkspaceUrlPolicy] that restricts capture to the
     * configured workspace origin and paths. The policy enforces HTTPS,
     * host allowlisting, and path-prefix scoping.
     */
    fun workspaceUrlPolicy(workspaceId: String, workspaceHost: String): WorkspaceUrlPolicy

    /**
     * Discovers and returns all capture scenarios supported by this provider.
     * Each scenario describes a read-only UI state or interaction that can
     * be captured for documentation, testing, or regression evidence.
     *
     * Scenarios are operator-driven: the operator navigates to the state
     * and triggers capture. The adapter does not automatically crawl.
     */
    fun discoverScenarios(): List<CaptureScenario>

    /**
     * Returns a [NavigationPlan] for safely reaching a scenario's target
     * state from a known-good workspace location (e.g., the workspace shell).
     *
     * The plan MUST NOT include mutations (send, react, join, invite, etc.).
     * It may include read-only navigation: opening menus, expanding panels,
     * focusing search, hovering for tooltips.
     *
     * Implementations should prefer semantic selectors (role, label, test-id)
     * over brittle CSS/XPath. Selector stability is the adapter's responsibility.
     */
    fun navigationPlanFor(scenarioId: String): NavigationPlan?

    /**
     * Classifies an operator-initiated action as read-only or mutation.
     *
     * The generic recorder uses this to enforce read-only guardrails:
     * - [ActionClassification.READ_ONLY] actions may be recorded via
     *   [BrowserWorkspaceRecorder.recordAction] or manual begin/finish.
     * - [ActionClassification.MUTATION] actions are rejected by the recorder
     *   core and must not be exposed to the operator in capture mode.
     * - [ActionClassification.UNCERTAIN] actions are rejected unless the
     *   adapter provides an explicit override with justification.
     */
    fun classifyAction(actionLabel: String, currentUrl: String): ActionClassification

    /**
     * Validates that the current page represents an authenticated workspace
     * session (not a login, SSO, or expired-session page).
     *
     * Called before each capture to ensure evidence reflects the target
     * workspace content, not an authentication barrier.
     */
    fun validateAuthenticatedSession(page: com.microsoft.playwright.Page, policy: WorkspaceUrlPolicy): Boolean

    /**
     * Returns provider-specific selectors and locator strategies for
     * common UI elements. Used by navigation plans and scenario execution.
     *
     * This is intentionally opaque to the generic core; the core never
     * accesses selectors directly.
     */
    fun selectorProfile(): SelectorProfile
}

/**
 * Describes a single capture scenario: a read-only UI state or interaction
 * that the operator can navigate to and capture.
 */
@Serializable
data class CaptureScenario(
    /** Stable machine-readable ID, e.g., "emoji-picker-open". */
    val id: String,

    /** Logical area grouping, e.g., "emoji", "threads", "composer". */
    val area: String,

    /** Human-readable instruction for the operator. */
    val instruction: String,

    /** Risk classification for this scenario. */
    val risk: ScenarioRisk = ScenarioRisk.READ_ONLY,

    /** Whether the operator must manually navigate to the state. */
    val requiresManualNavigation: Boolean = true,

    /** Optional: preconditions that must be met before capture. */
    val preconditions: List<String> = emptyList(),
)

/**
 * Risk level of a capture scenario.
 */
enum class ScenarioRisk {
    /** Purely observational; no read-state side effects expected. */
    READ_ONLY,
    /** May incidentally mark items as read (e.g., opening a thread). */
    MAY_CHANGE_READ_STATE,
    /** Involves a workspace mutation; MUST NOT be exposed in capture mode. */
    FORBIDDEN_MUTATION,
}

/**
 * Plan for navigating to a scenario's target state.
 */
data class NavigationPlan(
    /** Ordered steps the operator or automation should perform. */
    val steps: List<NavigationStep>,

    /** Expected URL pattern after navigation (sanitized by WorkspaceUrlPolicy). */
    val expectedUrlPattern: String,

    /** Selectors or heuristics to verify the target state is reached. */
    val verification: List<String>,
)

/**
 * A single read-only navigation step.
 */
data class NavigationStep(
    /** Human description, e.g., "Click the emoji button in the composer". */
    val description: String,

    /** Selector or locator strategy (adapter-specific). */
    val locator: String,

    /** Interaction type. Only read-only types are permitted. */
    val interaction: NavigationInteraction,

    /** Optional: expected outcome description. */
    val expectedOutcome: String? = null,
)

/**
 * Permitted read-only navigation interactions.
 */
enum class NavigationInteraction {
    /** Hover an element to reveal a tooltip or menu. */
    HOVER,
    /** Click a read-only control (menu, tab, expand button). */
    CLICK_READ_ONLY,
    /** Focus an input without submitting. */
    FOCUS,
    /** Press a key (e.g., Escape to close a modal). */
    KEY_PRESS,
    /** Wait for a condition (network idle, element visible). */
    WAIT,
}

/**
 * Classification of an operator action for read-only guardrails.
 */
enum class ActionClassification {
    /** Confirmed read-only; safe to record in capture mode. */
    READ_ONLY,
    /** Confirmed mutation; MUST be rejected by recorder core. */
    MUTATION,
    /** Cannot be determined; rejected unless adapter provides override. */
    UNCERTAIN,
}

/**
 * Provider-specific selector and locator profile.
 * Opaque to the generic recorder core.
 */
interface SelectorProfile {
    /** Returns a locator string for a named UI element, or null if unsupported. */
    fun locatorFor(elementName: String): String?
}
