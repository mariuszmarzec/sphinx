package dev.mariusz.sphinx.recorder

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.LoadState
import com.microsoft.playwright.options.WaitUntilState
import java.nio.file.Files
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.UUID

/** Bounds for an unattended crawl of an authenticated test workspace. */
data class WorkspaceAutoCrawlerOptions(
    val maxStates: Int = 500,
    val maxActions: Int = 5_000,
    val maxDepth: Int = 7,
    val maxTargetsPerState: Int = 250,
    val settleMillis: Double = 450.0,
    val allowStateChangingActions: Boolean = false,
    /** Permit opening known conversations/threads even though Slack may update their read state. */
    val allowReadStateChanges: Boolean = false,
    /** In provider capture profiles, reject interactive controls not classified by the adapter. */
    val requireProviderClassification: Boolean = false,
    /** Allow app-rail destinations only when their resulting views can be discovered and replayed. */
    val allowWorkspaceAppRailNavigation: Boolean = false,
    /**
     * App-rail destinations that are already represented by the current route may be
     * considered satisfied when clicking them produces no new view (for example Slack
     * Home while a channel route is open under Home).
     */
    val workspaceAppRailTargetsSatisfiedByCurrentView: Set<String> = emptySet(),
    /** Stable provider control IDs to ignore, such as a persistent assistant launcher. */
    val excludedTargetDataQa: Set<String> = emptySet(),
    /** Exact accessible names of benign assistant dialogs whose own Close button should be used. */
    val dismissDialogAriaLabels: Set<String> = emptySet(),
    /** Provider-owned close buttons for transient blocking coachmarks/popovers inside dialogs. */
    val dismissOverlayCloseButtonDataQa: Set<String> = emptySet(),
    /**
     * Explicit close selectors for ambient overlays that must be captured as an action result,
     * then closed before the crawler resumes exploring the underlying parent view.
     */
    val dismissAmbientOverlayCloseButtonSelectors: List<String> = emptyList(),
    /** Maximum wall-clock time for one crawl. The crawler stops at a safe checkpoint. */
    val maxRuntimeMillis: Long = 30 * 60 * 1_000L,
    /** How often progress is reported to the caller. */
    val progressIntervalMillis: Long = 30 * 1_000L,
    /** Timeout for UI restoration and identity verification (milliseconds). */
    val restoreUiTimeoutMillis: Long = 20_000L,
    /** Stability period for view identity verification (milliseconds). */
    val restoreIdentityStabilityMillis: Long = 3_500L,
    /**
     * CSS selectors for ambient overlays that should NOT participate in view identity.
     * These are UI elements that may appear/disappear without signaling a distinct
     * navigation state (e.g., Slack's "What's New" help flexpane, transient toasts).
     * The overlay key script will exclude matching elements from identity hashing.
     */
    val ambientOverlaySelectors: List<String> = emptyList(),
    /** When false, only search fields may be filled; ordinary forms and composers stay untouched. */
    val allowFormInteractions: Boolean = true,
    /** When false, controls inside menus, dialogs, pickers and popovers are observed but not activated. */
    val allowOverlayInteractions: Boolean = true,
    /** Derive scroll samples from the largest visible scroll region so virtualized history has overlapping coverage. */
    val adaptiveScrollSampling: Boolean = false,
    /** Maximum scroll positions sampled in one view before reporting an explicit coverage blocker. */
    val maxScrollSamplesPerView: Int = 40,
    /** Distance between adaptive samples, expressed as a fraction of the scroll viewport height. */
    val scrollViewportStepFraction: Double = 0.8,
    /** Settling delay after a scroll; distinct from the slower post-action hydration delay. */
    val scrollSettleMillis: Double = 350.0,
    /** Fractions used when adaptive scroll sampling is disabled. */
    val scrollFractions: List<Double> = listOf(0.25, 0.5, 0.75, 1.0),
) {
    init {
        require(maxStates in 1..5_000)
        require(maxActions in 1..50_000)
        require(maxDepth in 0..20)
        require(maxTargetsPerState in 1..2_000)
        require(settleMillis in 0.0..10_000.0)
        require(maxRuntimeMillis in 1_000L..3 * 60 * 60 * 1_000L)
        require(progressIntervalMillis in 1_000L..5 * 60 * 1_000L)
        require(excludedTargetDataQa.size <= 50 && excludedTargetDataQa.all { it.isNotBlank() && it.length <= 120 })
        require(workspaceAppRailTargetsSatisfiedByCurrentView.size <= 20 &&
            workspaceAppRailTargetsSatisfiedByCurrentView.all { it.matches(Regex("^tab_rail_[A-Za-z0-9_-]{1,80}$")) })
        require(dismissDialogAriaLabels.size <= 20 &&
            dismissDialogAriaLabels.all { it.isNotBlank() && it.length <= 160 && '"' !in it && '\\' !in it })
        require(dismissOverlayCloseButtonDataQa.size <= 20 &&
            dismissOverlayCloseButtonDataQa.all { it.matches(Regex("^[A-Za-z0-9_-]{1,100}$")) })
        require(dismissAmbientOverlayCloseButtonSelectors.size <= 20 &&
            dismissAmbientOverlayCloseButtonSelectors.all { it.isNotBlank() && it.length <= 500 }) {
            "Ambient overlay close selectors must be 1-20 non-empty strings up to 500 chars each."
        }
        require(restoreUiTimeoutMillis in 5_000L..120_000L) { "Restore UI timeout must be between 5 and 120 seconds." }
        require(restoreIdentityStabilityMillis in 500L..30_000L) { "Stability period must be between 500ms and 30 seconds." }
        require(ambientOverlaySelectors.size <= 50 &&
            ambientOverlaySelectors.all { it.isNotBlank() && it.length <= 500 }) {
            "Ambient overlay selectors must be 1-50 non-empty strings up to 500 chars each."
        }
        require(maxScrollSamplesPerView in 1..200) {
            "Maximum scroll samples per view must be between 1 and 200."
        }
        require(scrollViewportStepFraction.isFinite() && scrollViewportStepFraction in 0.5..1.0) {
            "Scroll viewport step fraction must be between 0.5 and 1.0."
        }
        require(scrollSettleMillis.isFinite() && scrollSettleMillis in 0.0..10_000.0) {
            "Scroll settle delay must be between 0 and 10000 milliseconds."
        }
        require(scrollFractions.isNotEmpty() && scrollFractions.size <= 40 &&
            scrollFractions.all { it.isFinite() && it > 0.0 && it <= 1.0 } &&
            scrollFractions.distinct().size == scrollFractions.size &&
            scrollFractions == scrollFractions.sorted()) {
            "Scroll fractions must be 1-40 unique ascending values in (0, 1]."
        }
    }
}

data class WorkspaceAutoCrawlerProgress(
    val statesCaptured: Int,
    val actionsAttempted: Int,
    val actionsSkipped: Int,
    val actionFailures: Int,
    val queuedViews: Int,
    val elapsedMillis: Long,
    val visitedViewNodes: Int = 0,
    val viewEdges: Int = 0,
    val duplicateViewVisitsSkipped: Int = 0,
    val unvisitedViewNodes: Int = 0,
    val unvisitedViewVisits: Int = 0,
    val scrollSamplingLimitedViews: Int = 0,
    val maxRequiredScrollSamples: Int = 0,
    val workspaceAppRailTargetsDiscovered: Int = 0,
    val workspaceAppRailTargetsVisited: Int = 0,
)

data class WorkspaceAutoCrawlerViewNode(
    val id: String,
    val route: String,
    val overlayKey: String,
    val firstStateLabel: String?,
    val visited: Boolean = false,
)

data class WorkspaceAutoCrawlerViewEdge(
    val sourceNodeId: String,
    val targetNodeId: String,
    val targetKind: String,
    val targetTag: String,
    val targetRole: String?,
    val targetDataQa: String?,
    val targetItemKey: String?,
    val targetHrefPath: String?,
)

data class WorkspaceAutoCrawlerGraph(
    val nodes: List<WorkspaceAutoCrawlerViewNode> = emptyList(),
    val edges: List<WorkspaceAutoCrawlerViewEdge> = emptyList(),
    val duplicateViewVisitsSkipped: Int = 0,
)

/**
 * Bounded, text-free sample of a skipped control. Labels, placeholders and rendered
 * text are deliberately omitted because they can contain message or user content.
 */
data class WorkspaceAutoCrawlerSkippedTargetSample(
    val reason: String,
    val targetKind: String,
    val targetTag: String,
    val targetRole: String?,
    val targetDataQa: String?,
    val targetItemKey: String?,
    val targetHrefPath: String?,
    val insideOverlay: Boolean,
    val occurrences: Int = 1,
)

data class WorkspaceAutoCrawlerReport(
    val statesCaptured: Int,
    val actionsAttempted: Int,
    val actionsSkipped: Int,
    val actionFailures: Int,
    val queuedViews: Int,
    val limitReached: Boolean,
    val elapsedMillis: Long,
    val skippedByReason: Map<String, Int> = emptyMap(),
    val stopReason: String? = null,
    val visitedViewNodes: Int = 0,
    val viewEdges: Int = 0,
    val duplicateViewVisitsSkipped: Int = 0,
    val unvisitedViewNodes: Int = 0,
    val unvisitedViewVisits: Int = 0,
    /** True only when the discovered graph is drained and no required workspace area is known to be skipped. */
    val coverageComplete: Boolean = false,
    val workspaceCoverageComplete: Boolean = false,
    val workspaceCoverageBlockers: Set<String> = emptySet(),
    val readStateChangesAllowed: Boolean = false,
    val scrollSamplingLimitedViews: Int = 0,
    val maxRequiredScrollSamples: Int = 0,
    val workspaceAppRailTargetsDiscovered: Set<String> = emptySet(),
    val workspaceAppRailTargetsVisited: Set<String> = emptySet(),
    val skippedTargetSamples: List<WorkspaceAutoCrawlerSkippedTargetSample> = emptyList(),
    val skippedTargetSamplesTruncated: Int = 0,
)

/** Breadth-first Playwright crawler for rendered controls in an authenticated workspace. */
internal class WorkspaceAutoCrawler(
    private val page: Page,
    private val adapter: WorkspaceRecorderAdapter,
    private val captureState: (String) -> CapturedWorkspaceState,
    private val recordAction: (WorkspaceRecorderAction) -> Unit,
    private val options: WorkspaceAutoCrawlerOptions,
    private val onProgress: (WorkspaceAutoCrawlerProgress) -> Unit = {},
    private val onGraph: (WorkspaceAutoCrawlerGraph) -> Unit = {},
) {
    private val runId = UUID.randomUUID().toString().take(8)
    private val queue = ArrayDeque<Visit>()
    private val queuedViewVisits = mutableSetOf<String>()
    private val exploredViewVisits = mutableSetOf<String>()
    private val visitedStates = linkedMapOf<String, String>()
    private val attemptedActions = mutableSetOf<String>()
    private val viewNodes = linkedMapOf<String, WorkspaceAutoCrawlerViewNode>()
    private val viewEdges = linkedMapOf<String, WorkspaceAutoCrawlerViewEdge>()
    private var duplicateViewVisitsSkipped = 0
    private var actionsAttempted = 0
    private var actionsSkipped = 0
    private var actionFailures = 0
    private var actionSequence = 0
    private var sentTestMessages = 0
    private val skippedByReason = linkedMapOf<String, Int>()
    private val scrollSamplingLimitedViewIds = mutableSetOf<String>()
    private var maxRequiredScrollSamples = 0
    private val workspaceAppRailTargetsDiscovered = mutableSetOf<String>()
    private val workspaceAppRailTargetsAttempted = mutableSetOf<String>()
    private val workspaceAppRailTargetsVisited = mutableSetOf<String>()
    private val skippedTargetSamples = linkedMapOf<String, WorkspaceAutoCrawlerSkippedTargetSample>()
    private val truncatedSkippedTargetSampleKeys = mutableSetOf<String>()
    private var skippedTargetSamplesTruncated = 0
    private var nextProgressAtMillis = 0L
    private lateinit var rootUrl: String

    private fun recordSkipped(reason: String, target: Target? = null) {
        actionsSkipped++
        skippedByReason[reason] = (skippedByReason[reason] ?: 0) + 1
        if (target == null) return

        val hrefPath = target.href?.let { href ->
            runCatching { java.net.URI(href).path }.getOrNull()
        }
        val key = listOf(
            reason, target.kind, target.tag, target.role, target.dataQa,
            target.dataItemKey, hrefPath.orEmpty(), target.insideOverlay.toString(),
        ).joinToString("|")
        val existing = skippedTargetSamples[key]
        if (existing != null) {
            skippedTargetSamples[key] = existing.copy(occurrences = existing.occurrences + 1)
        } else if (skippedTargetSamples.size < MAX_SKIPPED_TARGET_SAMPLES) {
            skippedTargetSamples[key] = WorkspaceAutoCrawlerSkippedTargetSample(
                reason = reason,
                targetKind = target.kind,
                targetTag = target.tag,
                targetRole = target.role.takeIf { it.isNotBlank() },
                targetDataQa = target.dataQa.takeIf { it.isNotBlank() },
                targetItemKey = target.dataItemKey.takeIf { it.isNotBlank() },
                targetHrefPath = hrefPath,
                insideOverlay = target.insideOverlay,
            )
        } else if (truncatedSkippedTargetSampleKeys.add(key)) {
            skippedTargetSamplesTruncated++
        }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        (System.nanoTime() - startedAtNanos) / 1_000_000

    private fun runtimeLimitReached(startedAtNanos: Long): Boolean =
        elapsedMillis(startedAtNanos) >= options.maxRuntimeMillis

    private fun progressSnapshot(startedAtNanos: Long) = WorkspaceAutoCrawlerProgress(
        statesCaptured = visitedStates.size,
        actionsAttempted = actionsAttempted,
        actionsSkipped = actionsSkipped,
        actionFailures = actionFailures,
        queuedViews = queue.size,
        elapsedMillis = elapsedMillis(startedAtNanos),
        visitedViewNodes = viewNodes.values.count { it.visited },
        viewEdges = viewEdges.size,
        duplicateViewVisitsSkipped = duplicateViewVisitsSkipped,
        unvisitedViewNodes = viewNodes.values.count { !it.visited },
        unvisitedViewVisits = queuedViewVisits.count { it !in exploredViewVisits },
        scrollSamplingLimitedViews = scrollSamplingLimitedViewIds.size,
        maxRequiredScrollSamples = maxRequiredScrollSamples,
        workspaceAppRailTargetsDiscovered = workspaceAppRailTargetsDiscovered.size,
        workspaceAppRailTargetsVisited = workspaceAppRailTargetsVisited.size,
    )

    private fun reportProgress(startedAtNanos: Long) {
        runCatching { onProgress(progressSnapshot(startedAtNanos)) }
    }

    private fun reportProgressIfDue(startedAtNanos: Long) {
        val elapsed = elapsedMillis(startedAtNanos)
        if (elapsed >= nextProgressAtMillis) {
            reportProgress(startedAtNanos)
            nextProgressAtMillis = elapsed + options.progressIntervalMillis
        }
    }

    fun run(): WorkspaceAutoCrawlerReport {
        require(adapter.providerId.isNotBlank()) { "Crawler adapter provider ID must not be blank." }
        rootUrl = page.url()
        require(adapter.isWorkspaceUrlAllowed(rootUrl)) {
            "The browser is not inside the configured workspace. Sign in and return to the workspace first."
        }
        // Dismiss only provider-configured transient overlays through their own
        // close controls before identifying the root view. Coachmarks can sit in
        // ReactModal portals and intercept every background click.
        dismissConfiguredOverlays()
        // Ambient flexpanes such as Slack Help are not part of the workspace view.
        // Close a pre-existing pane before capturing the root so it cannot obstruct
        // controls throughout the crawl.
        dismissAmbientOverlayCloseButtons()

        val startedAt = System.nanoTime()
        nextProgressAtMillis = options.progressIntervalMillis
        val rootState = captureUniqueState("workspace-root")
        val rootFingerprint = stateFingerprint()
        val rootViewNode = registerViewNode(rootState)
        queue += Visit(
            path = pathWithCurrentNavigationSelections(emptyList()),
            depth = 0,
            expectedFingerprint = rootFingerprint,
            expectedViewNodeId = rootViewNode.id,
            scrollFraction = 0.0,
            sweepScrollPositions = true,
        )
        queuedViewVisits += viewVisitKey(rootViewNode.id, scrollFraction = 0.0)

        var stopReason: String? = null
        crawlLoop@ while (queue.isNotEmpty()) {
            val elapsedBeforeVisit = elapsedMillis(startedAt)
            reportProgressIfDue(startedAt)
            when {
                elapsedBeforeVisit >= options.maxRuntimeMillis -> {
                    stopReason = "runtime-limit"
                    break@crawlLoop
                }
                visitedStates.size >= options.maxStates -> {
                    stopReason = "state-limit"
                    break@crawlLoop
                }
                actionsAttempted >= options.maxActions -> {
                    stopReason = "action-limit"
                    break@crawlLoop
                }
            }

            val visit = queue.removeFirst()
            if (!restore(visit)) {
                recordSkipped("visit-state-restore-failed")
                reportProgressIfDue(startedAt)
                continue
            }

            // Slack virtualizes long lists. Compare each sampled position with
            // the state at the beginning of the sweep, then fingerprint the final
            // restored parent after scrolling back below.
            val beforeScrollFingerprint = stateFingerprint()
            if (visit.sweepScrollPositions) {
                val scrollPlan = scrollSamplingPlan()
                // Report the measured requirement for every adaptive sweep, not
                // only the capped ones. Otherwise a complete scan misleadingly reports 0.
                maxRequiredScrollSamples = maxOf(maxRequiredScrollSamples, scrollPlan.requiredSamples)
                if (scrollPlan.truncated) {
                    scrollSamplingLimitedViewIds += visit.expectedViewNodeId ?: stateFingerprint()
                }
                for (fraction in scrollPlan.fractions.filter { it > visit.scrollFraction }) {
                    if (runtimeLimitReached(startedAt)) {
                        stopReason = "runtime-limit"
                        break
                    }
                    scrollToFraction(fraction)
                    val scrolledFingerprint = stateFingerprint()
                    if (scrolledFingerprint != beforeScrollFingerprint) {
                        val scrollState = captureUniqueState("crawl-scroll")
                        val scrollViewNode = registerViewNode(scrollState)
                        val scrollKey = viewVisitKey(scrollViewNode.id, fraction)
                        if (queuedViewVisits.add(scrollKey)) {
                            queue += Visit(
                                path = visit.path,
                                depth = visit.depth,
                                expectedFingerprint = scrolledFingerprint,
                                expectedViewNodeId = scrollViewNode.id,
                                scrollFraction = fraction,
                                sweepScrollPositions = false,
                            )
                        } else {
                            duplicateViewVisitsSkipped++
                            emitGraph()
                        }
                    }
                    reportProgressIfDue(startedAt)
                }
                if (stopReason != null) break@crawlLoop
                scrollToFraction(visit.scrollFraction)
                settle()
            }

            dismissConfiguredOverlays()
            // The scroll sweep can change Slack's virtualized DOM. Fingerprint
            // the actual restored parent only after all scrolling has finished.
            val parentFingerprint = stateFingerprint()
            val parentState = visitedStates[parentFingerprint] ?: captureUniqueState("crawl-state")
            val parentViewNode = registerViewNode(parentState)
            val parentVisitKey = viewVisitKey(parentViewNode.id, visit.scrollFraction)
            if (!exploredViewVisits.add(parentVisitKey)) {
                duplicateViewVisitsSkipped++
                reportProgressIfDue(startedAt)
                emitGraph()
                continue@crawlLoop
            }
            markViewNodeVisited(parentViewNode.id)
            // Some Slack sidebar destinations (Threads, Directories, Drafts) keep the
            // same URL. Preserve their replay step even when the item was already
            // selected and therefore did not create a distinct view node.
            var parentPath = pathWithCurrentNavigationSelections(visit.path)
            // The sidebar is virtualized and section headers reveal channel/DM rows
            // only after they are expanded. Keep discovering controls as the current
            // route changes structurally; a one-time snapshot misses those descendants.
            val pendingTargets = ArrayDeque<Target>()
            val pendingTargetKeys = mutableSetOf<String>()
            fun enqueueCurrentTargets() {
                val newlyDiscovered = mutableListOf<Target>()
                discoverTargets()
                    .sortedBy(::targetPriority)
                    .take(options.maxTargetsPerState)
                    .forEach { target ->
                        val key = stableTargetKey(target) + "|" + target.occurrence
                        if (pendingTargetKeys.add(key)) newlyDiscovered += target
                    }
                if (newlyDiscovered.isNotEmpty()) {
                    // A newly expanded channel row must jump ahead of generic controls
                    // that were discovered earlier while its section was still collapsed.
                    val prioritized = (pendingTargets.toList() + newlyDiscovered)
                        .sortedBy(::targetPriority)
                    pendingTargets.clear()
                    pendingTargets.addAll(prioritized)
                }
            }
            enqueueCurrentTargets()

            while (pendingTargets.isNotEmpty()) {
                val initialTarget = pendingTargets.removeFirst()
                when {
                    runtimeLimitReached(startedAt) -> {
                        stopReason = "runtime-limit"
                        break
                    }
                    actionsAttempted >= options.maxActions -> {
                        stopReason = "action-limit"
                        break
                    }
                    visitedStates.size >= options.maxStates -> {
                        stopReason = "state-limit"
                        break
                    }
                }
                // Workspace-global navigation controls are rendered on multiple
                // routes but must be considered only once per crawl. App-rail destinations
                // are prioritized ahead of channel/DM rows so an unrestorable conversation
                // cannot starve navigation into the other workspace sections.
                // Controls inside a dialog/menu are scoped to that overlay node; other
                // background controls are scoped to their route.
                val sidebarItem = (
                    initialTarget.dataItemKey.startsWith("C") ||
                        initialTarget.dataItemKey.startsWith("D") ||
                        initialTarget.dataItemKey.startsWith("G") ||
                        initialTarget.dataItemKey.startsWith("sectionHeading-") ||
                        initialTarget.dataItemKey == "Vall_threads" ||
                        initialTarget.dataQa.contains("channel_sidebar") ||
                        initialTarget.dataQa.startsWith("tab_rail_")
                    )
                val actionScope = when {
                    initialTarget.insideOverlay -> parentViewNode.id
                    sidebarItem -> "workspace-sidebar"
                    else -> parentViewNode.route
                }
                val attemptKey = actionScope + "|" + stableTargetKey(initialTarget) + "|" + initialTarget.occurrence
                if (!attemptedActions.add(attemptKey)) continue

                val reason = skipReason(initialTarget)
                if (reason != null) {
                    recordSkipped(reason, initialTarget)
                    reportProgressIfDue(startedAt)
                    continue
                }

                // restoreAfterAction() returns us to this parent view after every
                // attempted interaction. Reloading/replaying the whole route here
                // for each control is both expensive and breaks virtualized lists.
                val currentTarget = discoverTargets().firstOrNull {
                    stableTargetKey(it) == stableTargetKey(initialTarget) &&
                        it.occurrence == initialTarget.occurrence
                }
                if (currentTarget == null) {
                    recordSkipped("target-not-present-after-parent-restore", initialTarget)
                    reportProgressIfDue(startedAt)
                    continue
                }

                actionSequence++
                actionsAttempted++
                val actionLabel = "auto-%05d-%s".format(actionSequence, currentTarget.kind)
                val beforeUrl = page.url()
                var succeeded = false
                var afterState: String? = null
                var failureType: String? = null

                try {
                    execute(currentTarget, replay = false)
                    settle()
                    if (adapter.isWorkspaceUrlAllowed(page.url())) {
                        afterState = captureUniqueState("crawl")
                        succeeded = true
                        val afterFingerprint = stateFingerprint()
                        val afterViewNode = registerViewNode(afterState)
                        recordViewEdge(parentViewNode, afterViewNode, currentTarget)
                        if (currentTarget.dataQa.startsWith("tab_rail_")) {
                            workspaceAppRailTargetsAttempted += currentTarget.dataQa
                            if (afterViewNode.id == parentViewNode.id) {
                                if (currentTarget.dataQa in options.workspaceAppRailTargetsSatisfiedByCurrentView &&
                                    adapter.isAppRailDestinationSatisfiedByCurrentView(currentTarget.dataQa, page.url())
                                ) {
                                    workspaceAppRailTargetsVisited += currentTarget.dataQa
                                } else {
                                    recordSkipped("workspace-app-rail-no-view-transition", currentTarget)
                                }
                            } else if (visit.depth >= options.maxDepth || !isReplayable(currentTarget)) {
                                recordSkipped("workspace-app-rail-not-replayable", currentTarget)
                            } else {
                                workspaceAppRailTargetsVisited += currentTarget.dataQa
                            }
                        }
                        if (afterViewNode.id != parentViewNode.id &&
                            visit.depth < options.maxDepth &&
                            isReplayable(currentTarget)
                        ) {
                            // Capture route-less selection state from the child view as well as the
                            // interaction that opened it. DMs and Files keep part of their
                            // navigation in selected rows without changing the URL.
                            val nextPath = pathWithCurrentNavigationSelections(
                                parentPath + replayStep(currentTarget),
                            )
                            // A newly opened route/overlay has its own independent scroll regions.
                            // Never inherit the parent's scroll fraction or the child's first viewport
                            // positions can be skipped entirely.
                            val nextScrollFraction = 0.0
                            val nextKey = viewVisitKey(afterViewNode.id, scrollFraction = nextScrollFraction)
                            if (queuedViewVisits.add(nextKey)) {
                                queue += Visit(
                                    path = nextPath,
                                    depth = visit.depth + 1,
                                    expectedFingerprint = afterFingerprint,
                                    expectedViewNodeId = afterViewNode.id,
                                    scrollFraction = nextScrollFraction,
                                    sweepScrollPositions = true,
                                )
                            } else {
                                duplicateViewVisitsSkipped++
                                emitGraph()
                            }
                        } else if (beforeUrl == page.url() &&
                            isRouteLessNavigationTreeTarget(currentTarget)
                        ) {
                            parentPath = parentPath + replayStep(currentTarget)
                        }
                    } else {
                        failureType = "NavigationOutsideWorkspace"
                    }
                } catch (failure: Throwable) {
                    failureType = failure::class.simpleName ?: "InteractionFailure"
                    actionFailures++
                } finally {
                    clearMarkers()
                    recordAction(
                        WorkspaceRecorderAction(
                            label = actionLabel,
                            beforeState = parentState,
                            afterState = afterState,
                            completed = succeeded,
                            failureType = failureType,
                            targetKind = currentTarget.kind,
                            targetTag = currentTarget.tag,
                            targetRole = currentTarget.role.takeIf(String::isNotBlank),
                            targetDataQa = currentTarget.dataQa.takeIf(String::isNotBlank),
                            targetItemKey = currentTarget.dataItemKey.takeIf(String::isNotBlank),
                            targetHrefPath = currentTarget.href?.let(::safeHrefPath),
                        ),
                    )
                }

                // Prefer browser history / Escape to return to the parent state. Reload
                // and replay the path only when the UI cannot be restored in-place.
                reportProgressIfDue(startedAt)
                if (!restoreAfterAction(visit.copy(path = parentPath), parentViewNode.id, beforeUrl)) {
                    val workspaceStillUsable = runCatching {
                        !page.isClosed() && adapter.isWorkspaceUrlAllowed(page.url())
                    }.getOrDefault(false)
                    if (!workspaceStillUsable) {
                        stopReason = "restore-after-action-failed"
                        break
                    }

                    // A single view can contain navigation state that cannot be
                    // reconstructed from its URL (for example Slack's Drafts/Huddles
                    // sidebar destinations). Abandon only this visit's remaining
                    // targets. The BFS queue already contains independent child views
                    // with replay paths; a local restore failure must not discard them.
                    recordSkipped("parent-view-restore-failed")
                    break
                }
                // Re-scan after every completed interaction. Expanding a sidebar
                // section reveals its child treeitems without changing the route.
                enqueueCurrentTargets()
            }
            if (stopReason == "runtime-limit" || stopReason == "action-limit" ||
                stopReason == "state-limit" || stopReason == "restore-after-action-failed"
            ) break@crawlLoop
        }

        if (stopReason == null) {
            stopReason = when {
                queue.isEmpty() -> "queue-drained"
                visitedStates.size >= options.maxStates -> "state-limit"
                actionsAttempted >= options.maxActions -> "action-limit"
                runtimeLimitReached(startedAt) -> "runtime-limit"
                else -> "stopped"
            }
        }
        val visitedViewNodeCount = viewNodes.values.count { it.visited }
        val unvisitedViewNodeCount = viewNodes.size - visitedViewNodeCount
        // View nodes can be captured as transient, non-replayable action results.
        // Completeness must be measured against queued route/scroll visits, not
        // every graph node ever observed.
        val unvisitedViewVisitCount = queuedViewVisits.count { it !in exploredViewVisits }
        val reportedStopReason = if (stopReason == "queue-drained" && unvisitedViewVisitCount > 0) {
            "queue-drained-incomplete"
        } else {
            stopReason
        }
        val queueCoverageComplete = reportedStopReason == "queue-drained" && unvisitedViewVisitCount == 0
        val workspaceCoverageBlockers = buildSet {
            if (!queueCoverageComplete) add("discovered-view-visits-incomplete")
            if (actionFailures > 0) add("action-failures")
            if ((skippedByReason["workspace-app-rail-navigation"] ?: 0) > 0) {
                add("workspace-app-rail-navigation")
            }
            if (options.allowWorkspaceAppRailNavigation && workspaceAppRailTargetsDiscovered.isEmpty()) {
                add("workspace-app-rail-not-observed")
            }
            if (workspaceAppRailTargetsVisited.size < workspaceAppRailTargetsDiscovered.size) {
                add("workspace-app-rail-incomplete")
            }
            if ((skippedByReason["provider-action-unclassified"] ?: 0) > 0) {
                add("provider-action-unclassified")
            }
            if ((skippedByReason["provider-state-changing-action"] ?: 0) > 0) {
                add("workspace-state-changing-actions-skipped")
            }
            if ((skippedByReason["provider-read-state-change-disabled"] ?: 0) > 0) {
                add("read-state-navigation-disabled")
            }
            if (scrollSamplingLimitedViewIds.isNotEmpty()) {
                add("scroll-sampling-budget-exceeded")
            }
            if ((skippedByReason["parent-view-restore-failed"] ?: 0) > 0) {
                add("parent-view-restore-failed")
            }
            if ((skippedByReason["target-not-present-after-parent-restore"] ?: 0) > 0) {
                add("target-not-present-after-parent-restore")
            }
        }
        reportProgress(startedAt)
        return WorkspaceAutoCrawlerReport(
            statesCaptured = visitedStates.size,
            actionsAttempted = actionsAttempted,
            actionsSkipped = actionsSkipped,
            actionFailures = actionFailures,
            queuedViews = queuedViewVisits.size,
            // Restore failures are not size/runtime/action limits. Keep this flag
            // tied to the configured crawler bounds rather than every non-drained exit.
            limitReached = stopReason in setOf("runtime-limit", "state-limit", "action-limit"),
            elapsedMillis = elapsedMillis(startedAt),
            skippedByReason = skippedByReason.toMap(),
            stopReason = reportedStopReason,
            visitedViewNodes = visitedViewNodeCount,
            viewEdges = viewEdges.size,
            duplicateViewVisitsSkipped = duplicateViewVisitsSkipped,
            unvisitedViewNodes = unvisitedViewNodeCount,
            unvisitedViewVisits = unvisitedViewVisitCount,
            coverageComplete = queueCoverageComplete,
            workspaceCoverageComplete = workspaceCoverageBlockers.isEmpty(),
            workspaceCoverageBlockers = workspaceCoverageBlockers,
            readStateChangesAllowed = options.allowReadStateChanges,
            scrollSamplingLimitedViews = scrollSamplingLimitedViewIds.size,
            maxRequiredScrollSamples = maxRequiredScrollSamples,
            workspaceAppRailTargetsDiscovered = workspaceAppRailTargetsDiscovered.toSet(),
            workspaceAppRailTargetsVisited = workspaceAppRailTargetsVisited.toSet(),
            skippedTargetSamples = skippedTargetSamples.values.toList(),
            skippedTargetSamplesTruncated = skippedTargetSamplesTruncated,
        )
    }

    private fun restore(visit: Visit, verifyFingerprint: Boolean = true): Boolean = runCatching {
        if (page.isClosed()) return false
        if (adapter.isWorkspaceUrlAllowed(page.url()) && verifyFingerprint) {
            scrollToFraction(visit.scrollFraction)
            val expectedViewNodeId = visit.expectedViewNodeId
            if (expectedViewNodeId != null && currentViewNodeIdentity().id == expectedViewNodeId) return true
            if (expectedViewNodeId == null && visit.expectedFingerprint != null &&
                stateFingerprint() == visit.expectedFingerprint
            ) return true
        }
        page.navigate(
            rootUrl,
            Page.NavigateOptions()
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(30_000.0),
        )
        settle()
        if (!adapter.isWorkspaceUrlAllowed(page.url())) return false
        // Slack can expose its workspace URL before its SPA shell and selected view
        // have hydrated. Wait for usable controls before restoring the sidebar/replay.
        if (!waitForWorkspaceUiReady()) return false
        dismissConfiguredOverlays()
        // A full navigation can reset Slack's expanded sidebar groups. Restore
        // them before replaying a path that may need channel/DM rows.
        if (!ensureSidebarSectionsExpanded()) return false

        for (step in visit.path) {
            if (step.navigationSelectionKey != null &&
                step.navigationSelectionKey in selectedNavigationItemKeys()
            ) {
                // A route-less navigation selection can survive a reload in
                // Slack's client state. Do not click an already-active row:
                // some destinations turn a repeat click into a popover.
                continue
            }
            val target = discoverTargets().firstOrNull {
                stableTargetKey(it) == step.key && it.occurrence == step.occurrence
            } ?: return false
            execute(target, replay = true, replayValue = step.value)
            settle()
            if (!adapter.isWorkspaceUrlAllowed(page.url())) return false
            if (!waitForWorkspaceUiReady()) return false
            // Replaying a full-page route can recreate provider welcome/assistant
            // dialogs. Remove only explicitly configured benign overlays so the
            // restored view matches the captured node and later path steps remain
            // actionable.
            dismissConfiguredOverlays()
        }
        scrollToFraction(visit.scrollFraction)
        settle()
        if (!ensureSidebarSectionsExpanded()) return false
        // The graph identity deliberately ignores live message text and timestamps,
        // but must match the node that was queued. Never process a different view
        // merely because replay ended somewhere inside the workspace.
        if (!adapter.isWorkspaceUrlAllowed(page.url())) return false
        val expectedViewNodeId = visit.expectedViewNodeId ?: return true
        // Provider dialogs can appear several seconds after the initial SPA shell.
        // Require the expected view to remain stable while dismissing only the
        // explicitly configured benign overlays; a one-shot identity check races
        // Slack hydration and falsely stops the crawl.
        if (!waitForStableViewNodeIdentity(expectedViewNodeId)) return false
        return true
    }.getOrDefault(false)

    private fun waitForWorkspaceUiReady(): Boolean {
        val timeoutMillis = options.restoreUiTimeoutMillis
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        val readinessScript = adapter.workspaceUiReadyScript() ?: WORKSPACE_UI_READY_SCRIPT
        while (System.nanoTime() < deadline) {
            if (page.isClosed() || !adapter.isWorkspaceUrlAllowed(page.url())) return false
            val ready = runCatching {
                page.evaluate(readinessScript) as? Boolean == true
            }.getOrDefault(false)
            if (ready) return true
            page.waitForTimeout(200.0)
        }
        return false
    }

    private fun waitForStableViewNodeIdentity(expectedViewNodeId: String): Boolean {
        val timeoutMillis = options.restoreUiTimeoutMillis
        val stabilityMillis = options.restoreIdentityStabilityMillis
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        var matchingSinceNanos: Long? = null
        while (System.nanoTime() < deadline) {
            if (page.isClosed() || !adapter.isWorkspaceUrlAllowed(page.url())) return false
            dismissConfiguredOverlays()
            val matches = runCatching {
                currentViewNodeIdentity().id == expectedViewNodeId
            }.getOrDefault(false)
            val now = System.nanoTime()
            if (matches) {
                val since = matchingSinceNanos ?: now.also { matchingSinceNanos = it }
                if ((now - since) / 1_000_000L >= stabilityMillis) return true
            } else {
                matchingSinceNanos = null
            }
            page.waitForTimeout(200.0)
        }
        return false
    }

    private fun currentViewNodeIdentity(): ViewNodeIdentity {
        // Inject provider-specific ambient overlay markers before computing identity.
        // These elements should not participate in view-key hashing since they may
        // appear/disappear without signaling a distinct navigation state.
        if (options.ambientOverlaySelectors.isNotEmpty()) {
            page.evaluate(
                "(markers) => window.sphinxAmbientOverlayMarkers = markers",
                options.ambientOverlaySelectors
            )
        }
        val descriptor = page.evaluate(VIEW_NODE_SCRIPT) as? Map<*, *>
        val route = descriptor?.get("route")?.toString()
            ?: runCatching { java.net.URI(page.url()).path }.getOrNull().orEmpty()
        val baseOverlayKey = descriptor?.get("overlayKey")?.toString().orEmpty()
        val selectedNavigationKey = selectedNavigationItemKeys().sorted().joinToString(",")
        val overlayKey = if (selectedNavigationKey.isBlank()) {
            baseOverlayKey
        } else {
            baseOverlayKey + "|provider-navigation=" + selectedNavigationKey
        }
        val idSource = route + "|" + overlayKey
        val id = MessageDigest.getInstance("SHA-256")
            .digest(idSource.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return ViewNodeIdentity(id = id, route = route, overlayKey = overlayKey)
    }

    private fun registerViewNode(stateLabel: String?): WorkspaceAutoCrawlerViewNode {
        val identity = currentViewNodeIdentity()
        val existing = viewNodes[identity.id]
        val node = if (existing == null) {
            WorkspaceAutoCrawlerViewNode(
                id = identity.id,
                route = identity.route,
                overlayKey = identity.overlayKey,
                firstStateLabel = stateLabel,
            )
        } else if (existing.firstStateLabel == null && stateLabel != null) {
            existing.copy(firstStateLabel = stateLabel)
        } else {
            existing
        }
        if (node != existing) {
            viewNodes[identity.id] = node
            emitGraph()
        }
        return node
    }

    private fun markViewNodeVisited(id: String) {
        val existing = viewNodes[id] ?: return
        if (!existing.visited) {
            viewNodes[id] = existing.copy(visited = true)
            emitGraph()
        }
    }

    private fun recordViewEdge(
        source: WorkspaceAutoCrawlerViewNode,
        target: WorkspaceAutoCrawlerViewNode,
        action: Target,
    ) {
        val edge = WorkspaceAutoCrawlerViewEdge(
            sourceNodeId = source.id,
            targetNodeId = target.id,
            targetKind = action.kind,
            targetTag = action.tag,
            targetRole = action.role.takeIf(String::isNotBlank),
            targetDataQa = action.dataQa.takeIf(String::isNotBlank),
            targetItemKey = action.dataItemKey.takeIf(String::isNotBlank),
            targetHrefPath = action.href?.let(::safeHrefPath),
        )
        val edgeKey = listOf(
            edge.sourceNodeId,
            edge.targetNodeId,
            edge.targetKind,
            edge.targetTag,
            edge.targetRole.orEmpty(),
            edge.targetDataQa.orEmpty(),
            edge.targetItemKey.orEmpty(),
            edge.targetHrefPath.orEmpty(),
        ).joinToString("|")
        if (viewEdges.putIfAbsent(edgeKey, edge) == null) emitGraph()
    }

    private fun graphSnapshot(): WorkspaceAutoCrawlerGraph = WorkspaceAutoCrawlerGraph(
        nodes = viewNodes.values.toList(),
        edges = viewEdges.values.toList(),
        duplicateViewVisitsSkipped = duplicateViewVisitsSkipped,
    )

    private fun emitGraph() {
        runCatching { onGraph(graphSnapshot()) }
    }

    private data class ViewNodeIdentity(
        val id: String,
        val route: String,
        val overlayKey: String,
    )

    @Suppress("UNCHECKED_CAST")
    private fun discoverTargets(): List<Target> {
        val raw = page.evaluate(DISCOVER_TARGETS_SCRIPT) as? List<Map<String, Any?>> ?: return emptyList()
        val occurrences = mutableMapOf<String, Int>()
        val targets = raw.mapNotNull { item ->
            val id = item["id"]?.toString() ?: return@mapNotNull null
            val tag = item["tag"]?.toString().orEmpty().lowercase()
            val role = item["role"]?.toString().orEmpty().lowercase()
            val label = item["label"]?.toString().orEmpty()
            val href = item["href"]?.toString()?.takeIf(String::isNotBlank)
            val type = item["type"]?.toString().orEmpty().lowercase()
            val placeholder = item["placeholder"]?.toString().orEmpty()
            val dataQa = item["dataQa"]?.toString().orEmpty()
            val dataItemKey = item["dataItemKey"]?.toString().orEmpty()
            if (dataQa in options.excludedTargetDataQa) return@mapNotNull null
            val title = item["title"]?.toString().orEmpty()
            val hasPopup = item["hasPopup"] == true
            val expanded = item["expanded"] == true
            val insideOverlay = item["insideOverlay"] == true
            val insideNavigationSidebar = item["insideNavigationSidebar"] == true
            val disabled = item["disabled"] == true
            val contentEditable = item["contentEditable"] == true
            val optionValues = (item["optionValues"] as? List<*>)?.mapNotNull { it?.toString() }.orEmpty()
            val kind = when {
                tag == "input" && type == "file" -> "file"
                tag == "select" -> "select"
                tag == "input" && type in setOf("checkbox", "radio") -> "toggle"
                tag in setOf("input", "textarea") || contentEditable -> {
                    if (type == "search" || role == "searchbox" ||
                        placeholder.contains("search", ignoreCase = true) ||
                        label.contains("search", ignoreCase = true)
                    ) "search" else "text"
                }
                tag == "a" -> "link"
                else -> "click"
            }
            val safeHref = href?.let(::resolveHref)
            if (tag == "a" && (safeHref == null || !adapter.isWorkspaceUrlAllowed(safeHref))) {
                return@mapNotNull null
            }
            // Do not include rendered text in element identity. Slack changes
            // message previews, unread labels and dynamic counters while the same
            // control remains present; identity is structural and occurrence-based.
            val key = listOf(
                tag, role, dataQa, dataItemKey, title, type, placeholder,
                safeHref.orEmpty(), hasPopup.toString(),
            ).joinToString("|")
            val occurrence = occurrences.getOrDefault(key, 0)
            occurrences[key] = occurrence + 1
            Target(
                id = id,
                key = key,
                occurrence = occurrence,
                tag = tag,
                role = role,
                dataQa = dataQa,
                dataItemKey = dataItemKey,
                label = label,
                type = type,
                placeholder = placeholder,
                kind = kind,
                disabled = disabled,
                contentEditable = contentEditable,
                href = safeHref,
                optionValues = optionValues,
                hasPopup = hasPopup,
                expanded = expanded,
                insideOverlay = insideOverlay,
                insideNavigationSidebar = insideNavigationSidebar,
            )
        }
        workspaceAppRailTargetsDiscovered += targets
            .map { it.dataQa }
            .filter { it.startsWith("tab_rail_") }
        return targets
    }

    private fun execute(target: Target, replay: Boolean, replayValue: String? = null) {
        val locatorSelector = "[data-sphinx-auto-crawl-id='" + target.id + "']"
        val locator = page.locator(locatorSelector).first()
        check(locator.count() > 0) { "The discovered UI control is no longer present." }
        check(locator.isVisible()) { "The discovered UI control is no longer visible." }

        when (target.kind) {
            "search" -> {
                locator.fill(replayValue ?: "sphinx crawler search")
                locator.press("Enter")
            }
            "text" -> {
                val fieldDescription = target.label + " " + target.placeholder
                val isComposer = fieldDescription.contains("message", ignoreCase = true) ||
                    fieldDescription.contains("reply", ignoreCase = true) ||
                    fieldDescription.contains("comment", ignoreCase = true) ||
                    target.role == "textbox" && fieldDescription.contains("send", ignoreCase = true)
                val value = replayValue ?: when {
                    target.type == "email" -> "sphinx-crawler-" + runId + "@example.invalid"
                    target.type == "url" -> "https://example.invalid/sphinx-crawler"
                    target.type == "tel" -> "0000000000"
                    target.type == "number" -> "1"
                    isComposer -> "[SPHINX CRAWL " + runId + "] Automated UI test message."
                    else -> "Sphinx crawler test " + runId
                }
                locator.fill(value)
                if (isComposer && !replay && options.allowStateChangingActions && sentTestMessages < 2) {
                    locator.press("Enter")
                    sentTestMessages++
                }
            }
            "toggle" -> locator.click(Locator.ClickOptions().setTimeout(4_000.0))
            "select" -> {
                val value = replayValue ?: target.optionValues.firstOrNull { it.isNotBlank() }
                if (value != null) locator.selectOption(value)
            }
            "file" -> {
                val file = Files.createTempFile("sphinx-crawler-" + runId + "-", ".txt")
                Files.writeString(file, "Sphinx automated test attachment " + runId + "\n")
                file.toFile().deleteOnExit()
                locator.setInputFiles(file)
            }
            "link", "click" -> {
                locator.click(Locator.ClickOptions().setTimeout(4_000.0).setNoWaitAfter(true))
                if (options.allowStateChangingActions &&
                    (target.label.contains("send", ignoreCase = true) ||
                        target.label.contains("submit message", ignoreCase = true) ||
                        target.label.contains("send reply", ignoreCase = true))
                ) {
                    sentTestMessages++
                }
            }
        }
    }

    private fun restoreAfterAction(
        visit: Visit,
        parentViewNodeId: String,
        beforeUrl: String,
    ): Boolean {
        clearMarkers()
        val navigatedBack = page.url() != beforeUrl
        if (navigatedBack) {
            runCatching { page.goBack() }
            settle()
            // Full-page history navigation can recreate configured provider dialogs.
            // Dismiss only explicitly configured benign overlays before verifying
            // that the original parent view has been restored.
            dismissConfiguredOverlays()
        }
        val ambientOverlayCloseButtonsDismissed = dismissAmbientOverlayCloseButtons()
        if (adapter.isWorkspaceUrlAllowed(page.url()) &&
            currentViewNodeIdentity().id == parentViewNodeId &&
            ambientOverlayCloseButtonsDismissed
        ) {
            // Only a history navigation can reload/reset the sidebar. Ordinary
            // in-place actions keep their live expanded state and need no repair.
            return !navigatedBack || ensureSidebarSectionsExpanded()
        }
        runCatching { page.keyboard().press("Escape") }
        settle()
        if (adapter.isWorkspaceUrlAllowed(page.url()) &&
            currentViewNodeIdentity().id == parentViewNodeId &&
            !hasVisibleAmbientOverlayCloseButton()
        ) {
            return true
        }
        // Slack profile/help panes can remain open after Escape and are not
        // represented by the workspace URL. Close only a pane that exposes
        // its explicit flexpane close control, and only when the parent view
        // did not itself contain one.
        dismissTransientFlexpanes(parentViewNodeId)
        settle()
        if (adapter.isWorkspaceUrlAllowed(page.url()) &&
            currentViewNodeIdentity().id == parentViewNodeId &&
            !hasVisibleAmbientOverlayCloseButton()
        ) {
            return true
        }
        return restore(visit, verifyFingerprint = false)
    }

    /**
     * Close explicitly configured ambient dialogs only after their post-action
     * state has been captured. This preserves the dialog's DOM/screenshot evidence
     * while removing it before the crawler resumes exploring the parent view.
     */
    private fun dismissAmbientOverlayCloseButtons(): Boolean {
        if (page.isClosed()) return false
        var allDismissed = true
        for (selector in options.dismissAmbientOverlayCloseButtonSelectors) {
            val closeButton = page.locator(selector).last()
            val visible = runCatching { closeButton.count() > 0 && closeButton.isVisible() }
                .getOrDefault(false)
            if (!visible) continue
            val dismissed = runCatching {
                closeButton.click(
                    Locator.ClickOptions().setTimeout(4_000.0).setNoWaitAfter(true),
                )
                settle()
                true
            }.getOrDefault(false)
            if (!dismissed) allDismissed = false
        }
        return allDismissed
    }

    private fun hasVisibleAmbientOverlayCloseButton(): Boolean =
        options.dismissAmbientOverlayCloseButtonSelectors.any { selector ->
            runCatching {
                val closeButton = page.locator(selector).last()
                closeButton.count() > 0 && closeButton.isVisible()
            }.getOrDefault(false)
        }

    private fun dismissTransientFlexpanes(parentViewNodeId: String): Boolean {
        val parentOverlayKey = viewNodes[parentViewNodeId]?.overlayKey.orEmpty()
        if (parentOverlayKey.contains("close_flexpane") || page.isClosed()) return false

        var dismissed = false
        var attempts = 0
        while (attempts < MAX_TRANSIENT_FLEXPANES_TO_DISMISS && !page.isClosed()) {
            attempts++
            val closeButton = page.locator(
                "[role='dialog'] button[data-qa='close_flexpane']",
            ).last()
            if (closeButton.count() == 0 || !closeButton.isVisible()) break

            val closed = runCatching {
                closeButton.click(
                    Locator.ClickOptions().setTimeout(4_000.0).setNoWaitAfter(true),
                )
                settle()
                true
            }.getOrDefault(false)
            if (!closed) break
            dismissed = true
        }
        return dismissed
    }

    /**
     * Sidebar expansion is intentionally excluded from view-node identity, but
     * Slack may reset it after a full navigation/history restore. Re-open only
     * section headings that are proven collapsed; never toggle an expanded group.
     */
    private fun ensureSidebarSectionsExpanded(): Boolean = runCatching {
        if (page.isClosed() || !adapter.isWorkspaceUrlAllowed(page.url())) return@runCatching false

        repeat(3) {
            clearMarkers()
            val collapsed = discoverTargets().filter {
                isChannelOrDmSectionHeading(it) && !it.expanded
            }
            if (collapsed.isEmpty()) {
                clearMarkers()
                return@runCatching true
            }

            for (heading in collapsed) {
                clearMarkers()
                val current = discoverTargets().firstOrNull {
                    stableTargetKey(it) == stableTargetKey(heading) &&
                        it.occurrence == heading.occurrence
                } ?: continue
                if (current.expanded) continue
                execute(current, replay = true)
                settle()
            }
        }

        clearMarkers()
        discoverTargets().none { isChannelOrDmSectionHeading(it) && !it.expanded }
            .also { clearMarkers() }
    }.getOrDefault(false)

    private fun skipReason(target: Target): String? {
        // Top-level app-rail tabs switch workspace sections (for example Home to
        // DMs), not an individual channel/DM. Slack may not retain a browser-history
        // entry for these transitions, so returning to the original URL cannot
        // reliably restore the previous parent view.
        if (target.dataQa.startsWith("tab_rail_")) {
            if (!options.allowWorkspaceAppRailNavigation) return "workspace-app-rail-navigation"
            if (target.dataQa in workspaceAppRailTargetsVisited) return "workspace-app-rail-already-visited"
            if (target.dataQa in workspaceAppRailTargetsAttempted) return "workspace-app-rail-already-attempted"
        }

        // Filtering the virtualized sidebar removes sibling channel/DM rows from
        // the DOM without changing the route-based view identity. The pending
        // targets then cannot be resolved after the filter action, so leave this
        // navigation filter untouched during unattended crawling.
        if (target.dataQa.startsWith("sidebar-text-filter")) {
            return "sidebar-filter-mutates-navigation-tree"
        }

        // Slack exposes date separators as keyed virtual-list items. They are
        // structural boundaries, not actionable rows, and a synthetic click only
        // times out waiting for an element action.
        if (target.dataItemKey.endsWith("divider", ignoreCase = true)) {
            return "non-interactive-list-divider"
        }

        // The channel/DM represented by the current route has already been
        // captured as the root (or parent) view. Clicking its selected sidebar row
        // is redundant and can open contextual profile UI in Slack.
        val currentRouteItemKey = runCatching {
            java.net.URI(page.url()).path.substringAfterLast('/')
        }.getOrDefault("")
        if ((target.dataItemKey.startsWith("C") || target.dataItemKey.startsWith("D") || target.dataItemKey.startsWith("G")) &&
            target.dataItemKey == currentRouteItemKey
        ) return "already-active-sidebar-item"

        // Provider adapters own the authoritative classification of known actions.
        // Apply it before the generic label heuristics so custom/translated Slack UI
        // controls cannot bypass provider-specific forbidden/state-changing rules.
        val providerClassifications = sequenceOf(target.dataQa, target.dataItemKey, target.label)
            .filter(String::isNotBlank)
            .mapNotNull { actionId -> runCatching { adapter.classifyAction(actionId) }.getOrNull() }
            .toList()
        if (providerClassifications.any { it == WorkspaceActionClassification.FORBIDDEN }) {
            return "provider-forbidden-action"
        }
        if (!options.allowStateChangingActions &&
            providerClassifications.any { it == WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE }
        ) {
            return "provider-state-changing-action"
        }
        if (!options.allowStateChangingActions && !options.allowReadStateChanges &&
            providerClassifications.any { it == WorkspaceActionClassification.MAY_CHANGE_READ_STATE }
        ) {
            return "provider-read-state-change-disabled"
        }
        // Explicitly disabled interactions are safe exclusions, not unknown navigation.
        // Apply these before strict provider classification so forms/composers and
        // controls inside menus/dialogs do not become false workspace-coverage blockers.
        if (!options.allowFormInteractions && target.kind in setOf("text", "toggle", "select", "file") &&
            target.kind != "search"
        ) {
            return "form-interaction-disabled"
        }
        if (!options.allowOverlayInteractions && target.insideOverlay &&
            target.kind in setOf("click", "toggle", "select", "file", "text")
        ) {
            return "overlay-control-not-activated"
        }

        val hasProviderClassification = providerClassifications.any {
            it != WorkspaceActionClassification.UNKNOWN
        }
        // aria-haspopup only says that a control opens some popup; it does not
        // establish that the action is useful or safe to activate. Under strict
        // provider classification, unknown popup openers must fail closed too.
        val safeGenericNavigation = target.kind == "link" || isSidebarSectionHeading(target)
        val isWorkspaceNavigationCandidate =
            target.insideNavigationSidebar ||
                target.role in setOf("tab", "treeitem", "link") ||
                target.dataQa.startsWith("tab_rail_") ||
                isSidebarSectionHeading(target)
        if (options.requireProviderClassification &&
            !hasProviderClassification &&
            !safeGenericNavigation
        ) {
            // Unknown semantic navigation controls can hide an undiscovered workspace
            // destination, so they remain a coverage blocker. Generic unknown buttons,
            // message controls, presence markers and other non-navigation affordances
            // are still skipped fail-closed, but should not make route coverage incomplete.
            return if (isWorkspaceNavigationCandidate) {
                "provider-action-unclassified"
            } else {
                "provider-action-unclassified-non-navigation"
            }
        }
        if (isRouteLessNavigationSelection(target) &&
            target.dataItemKey in selectedNavigationItemKeys()
        ) {
            if (!canReplayNavigationSelection(target)) return "provider-action-unclassified"
            return "already-active-navigation-selection"
        }

        // Slack section headings are toggles, not navigation destinations.
        // Clicking an already-expanded heading collapses the entire channel/DM list.
        if (isSidebarSectionHeading(target) && target.expanded) {
            return "sidebar-section-already-expanded"
        }
        if (target.disabled) return "disabled"
        if (target.type == "password") return "password-field"
        if (target.kind == "text" && target.tag == "input" && target.type !in TEXT_INPUT_TYPES) {
            return "unsupported-input-type"
        }
        if (target.kind == "file" && !options.allowStateChangingActions) return "file-upload-disabled"
        val label = target.label.lowercase()
        if (options.allowStateChangingActions &&
            sentTestMessages >= 2 &&
            (label.contains("send") || label.contains("submit message") || label.contains("send reply"))
        ) {
            return "synthetic-message-limit-reached"
        }
        if (HARD_STOP_LABELS.any(label::contains)) return "session-or-workspace-destructive-control"
        if (!options.allowStateChangingActions && STATE_CHANGING_LABELS.any(label::contains)) {
            return "state-changing-action-disabled"
        }
        return null
    }

    private fun isRouteLessNavigationTreeTarget(target: Target): Boolean {
        if (!target.insideNavigationSidebar || target.insideOverlay || target.role != "treeitem") return false
        val itemKey = target.dataItemKey
        if (itemKey.isBlank() || isSidebarSectionHeading(target) ||
            itemKey.endsWith("divider", ignoreCase = true)
        ) return false
        // Channel and DM rows have their own route and are already represented by
        // the normal parentPath + conversation replay step. Other navigation trees,
        // including Slack Files, can change the selected view without changing URL.
        return !itemKey.matches(Regex("^[CDG][A-Z0-9]{6,20}$"))
    }

    private fun isSidebarSectionHeading(target: Target): Boolean =
        target.dataItemKey.startsWith("sectionHeading-", ignoreCase = true)

    private fun isChannelOrDmSectionHeading(target: Target): Boolean =
        isSidebarSectionHeading(target) &&
            (target.dataItemKey.contains("CHANNEL", ignoreCase = true) ||
                target.dataItemKey.contains("DM", ignoreCase = true))

    private fun isReplayable(target: Target): Boolean {
        val label = target.label.lowercase()
        if (STATE_CHANGING_LABELS.any(label::contains)) return false
        return target.kind in setOf("link", "search", "select") ||
            target.kind == "click" ||
            (target.kind == "text" && !target.contentEditable && target.role != "textbox")
    }

    private fun stableTargetKey(target: Target): String = when {
        target.dataItemKey.isNotBlank() ->
            target.tag + "|" + target.role + "|item=" + target.dataItemKey
        target.href != null ->
            target.tag + "|" + target.role + "|href=" + target.href
        else -> target.key
    }

    private fun selectedNavigationItemKeys(): Set<String> {
        val script = adapter.selectedNavigationItemKeysScript() ?: return emptySet()
        return runCatching {
            (page.evaluate(script) as? List<*>)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                ?.toSet()
                .orEmpty()
        }.getOrDefault(emptySet())
    }

    /**
     * The browser URL is not sufficient for Slack's route-less sidebar destinations.
     * Carry the provider-reported active item into the replay path so a fresh page
     * can reconstruct the exact parent before the next sibling is explored.
     */
    private fun isRouteLessNavigationSelection(target: Target): Boolean =
        target.insideNavigationSidebar &&
            target.dataItemKey.isNotBlank() &&
            (target.role == "listitem" ||
                (target.role == "treeitem" &&
                    !target.dataItemKey.matches(Regex("^[CDG][A-Z0-9]{6,20}$"))))

    private fun canReplayNavigationSelection(target: Target): Boolean {
        val classifications = sequenceOf(target.dataQa, target.dataItemKey, target.label)
            .filter(String::isNotBlank)
            .mapNotNull { actionId -> runCatching { adapter.classifyAction(actionId) }.getOrNull() }
            .toList()
        if (classifications.any { it == WorkspaceActionClassification.FORBIDDEN }) return false
        if (!options.allowStateChangingActions &&
            classifications.any { it == WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE }
        ) return false
        if (!options.allowStateChangingActions && !options.allowReadStateChanges &&
            classifications.any { it == WorkspaceActionClassification.MAY_CHANGE_READ_STATE }
        ) return false
        return classifications.any { it != WorkspaceActionClassification.UNKNOWN }
    }

    private fun pathWithCurrentNavigationSelections(path: List<ReplayStep>): List<ReplayStep> {
        val selectedKeys = selectedNavigationItemKeys()
        if (selectedKeys.isEmpty()) return path
        val alreadyRepresented = path.mapNotNull { it.navigationSelectionKey }.toMutableSet()
        val missingKeys = selectedKeys.filterNot(alreadyRepresented::contains)
        if (missingKeys.isEmpty()) return path

        val targets = discoverTargets()
        val additions = missingKeys.mapNotNull { key ->
            targets.firstOrNull {
                it.dataItemKey == key &&
                    isRouteLessNavigationSelection(it) &&
                    canReplayNavigationSelection(it)
            }?.let(::replayStep)
        }
        return path + additions
    }

    private fun replayStep(target: Target): ReplayStep = ReplayStep(
        key = stableTargetKey(target),
        occurrence = target.occurrence,
        value = when (target.kind) {
            "search" -> "sphinx crawler search"
            "select" -> target.optionValues.firstOrNull { it.isNotBlank() }
            "text" -> "Sphinx crawler test " + runId
            else -> null
        },
        navigationSelectionKey = target.dataItemKey.takeIf { isRouteLessNavigationSelection(target) },
    )

    private fun captureUniqueState(prefix: String): String {
        dismissConfiguredOverlays()
        clearMarkers()
        val fingerprint = stateFingerprint()
        return visitedStates.getOrPut(fingerprint) {
            val label = "%s-%04d-%s".format(prefix, visitedStates.size + 1, fingerprint.take(10))
            captureState(label)
            label
        }
    }

    private fun stateFingerprint(): String {
        clearMarkers()
        val source = page.evaluate(STATE_FINGERPRINT_SCRIPT)?.toString().orEmpty()
        val bytes = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun resolveHref(rawHref: String): String? = runCatching {
        java.net.URI(page.url()).resolve(rawHref).toString().substringBefore('#')
    }.getOrNull()

    private fun safeHrefPath(rawHref: String): String? = runCatching {
        java.net.URI(rawHref).path
    }.getOrNull()

    private fun targetPriority(target: Target): Int = when {
        // App-rail navigation is workspace-global. Visit it before individual
        // conversations, whose read-state navigation can make the parent view
        // impossible to restore and abandon the remaining targets in that view.
        target.dataQa.startsWith("tab_rail_") -> -1
        target.dataItemKey == "Vall_threads" ||
            (target.role == "treeitem" && target.label.trim().equals("Threads", ignoreCase = true)) -> 0
        // Expand every sidebar group before spending the action budget on unrelated controls.
        isSidebarSectionHeading(target) -> 1
        target.dataItemKey.startsWith("C") -> 2
        target.dataItemKey.startsWith("D") -> 3
        target.dataItemKey.startsWith("G") -> 3
        target.role == "tab" && target.label.trim().equals("Threads", ignoreCase = true) -> 4
        target.kind == "link" && target.href?.contains("/archives/") == true -> 5
        else -> 10
    }

    /**
     * Close only explicitly configured, benign assistant dialogs. We click the
     * dialog's own Close control, never a promotional "No thanks" action which
     * can navigate into the assistant conversation instead of dismissing it.
     */
    private fun dismissConfiguredOverlays() {
        if ((options.dismissDialogAriaLabels.isEmpty() &&
                options.dismissOverlayCloseButtonDataQa.isEmpty()) || page.isClosed()
        ) return

        // Some Slack coachmarks are rendered in a ReactModal portal with a
        // transparent full-screen overlay. They intercept clicks outside the
        // coachmark even though aria-modal is false. Use only its explicit close
        // button; never click the backdrop or a promotional action.
        options.dismissOverlayCloseButtonDataQa.forEach { dataQa ->
            runCatching {
                val closeButton = page.locator(
                    "[role='dialog'] button[data-qa='" + dataQa + "']",
                ).last()
                if (closeButton.count() > 0 && closeButton.isVisible()) {
                    closeButton.click(Locator.ClickOptions().setTimeout(4_000.0).setNoWaitAfter(true))
                    settle()
                }
            }
        }

        options.dismissDialogAriaLabels.forEach { dialogLabel ->
            val selector = "[role='dialog'][aria-label=\"" + dialogLabel + "\"]"
            runCatching {
                val dialog = page.locator(selector).first()
                if (dialog.count() > 0 && dialog.isVisible()) {
                    val closeButton = dialog.locator("button[aria-label='Close']").first()
                    if (closeButton.count() > 0 && closeButton.isVisible()) {
                        closeButton.click(Locator.ClickOptions().setTimeout(4_000.0).setNoWaitAfter(true))
                        settle()
                    }
                }
            }
        }
        clearMarkers()
    }

    private fun clearMarkers() {
        runCatching {
            page.evaluate(
                "() => document.querySelectorAll('[data-sphinx-auto-crawl-id]').forEach(e => e.removeAttribute('data-sphinx-auto-crawl-id'))",
            )
        }
    }

    private data class ScrollSamplingPlan(
        val fractions: List<Double>,
        val truncated: Boolean,
        val requiredSamples: Int,
    )

    private fun scrollSamplingPlan(): ScrollSamplingPlan {
        if (!options.adaptiveScrollSampling) {
            return ScrollSamplingPlan(
                fractions = options.scrollFractions,
                truncated = false,
                requiredSamples = options.scrollFractions.size,
            )
        }
        val requiredSamples = runCatching {
            (page.evaluate(
                """
                (stepFraction) => {
                  const root = document.scrollingElement;
                  const nodes = Array.from(new Set([root, ...document.querySelectorAll('*')].filter(Boolean)));
                  let maxSamples = 1;
                  for (const el of nodes) {
                    const isRoot = el === root;
                    const rect = isRoot ? { width: window.innerWidth, height: window.innerHeight } : el.getBoundingClientRect();
                    const style = getComputedStyle(el);
                    if (rect.width <= 0 || rect.height < 80 ||
                        style.display === 'none' || style.visibility === 'hidden' ||
                        el.closest('[aria-hidden="true"]')) continue;
                    const maxScroll = Math.max(0, el.scrollHeight - el.clientHeight);
                    if (maxScroll < 120) continue;
                    const viewport = Math.max(1, isRoot ? window.innerHeight : el.clientHeight);
                    const step = Math.max(1, Math.floor(viewport * stepFraction));
                    maxSamples = Math.max(maxSamples, Math.ceil(maxScroll / step));
                  }
                  return maxSamples;
                }
                """.trimIndent(),
                options.scrollViewportStepFraction,
            ) as Number).toInt().coerceAtLeast(1)
        }.getOrElse { options.maxScrollSamplesPerView + 1 }
        val boundedSamples = requiredSamples.coerceAtMost(options.maxScrollSamplesPerView)
        val fractions = (1..boundedSamples).map { it.toDouble() / boundedSamples }
        return ScrollSamplingPlan(
            fractions = fractions,
            truncated = requiredSamples > options.maxScrollSamplesPerView,
            requiredSamples = requiredSamples,
        )
    }

    private fun scrollToFraction(fraction: Double) {
        val passes = if (fraction <= 0.0 || fraction >= 1.0) 3 else 1
        repeat(passes) {
            runCatching {
                page.evaluate(
                """
                (fraction) => {
                  const nodes = [document.scrollingElement, ...document.querySelectorAll('*')].filter(Boolean);
                  for (const el of nodes) {
                    if (el.scrollHeight > el.clientHeight + 120) {
                      el.scrollTop = Math.round((el.scrollHeight - el.clientHeight) * fraction);
                      el.dispatchEvent(new Event('scroll', { bubbles: true }));
                    }
                  }
                  const root = document.scrollingElement;
                  if (root) window.scrollTo(0, Math.round((root.scrollHeight - window.innerHeight) * fraction));
                }
                """.trimIndent(),
                    fraction,
                )
            }
            settle(options.scrollSettleMillis)
        }
    }

    private fun settle(delayMillis: Double = options.settleMillis) {
        // Clicks use noWaitAfter so a full-page navigation cannot block the
        // crawler's action loop. Explicitly wait for DOMContentLoaded here;
        // already-loaded SPA transitions return immediately and still receive
        // the configured settling window below.
        runCatching {
            page.waitForLoadState(
                LoadState.DOMCONTENTLOADED,
                Page.WaitForLoadStateOptions().setTimeout(5_000.0),
            )
        }
        if (delayMillis > 0) runCatching { page.waitForTimeout(delayMillis) }
    }

    private fun viewVisitKey(viewNodeId: String, scrollFraction: Double): String =
        viewNodeId + "|scroll=" + "%.2f".format(java.util.Locale.ROOT, scrollFraction)

    private data class Visit(
        val path: List<ReplayStep>,
        val depth: Int,
        val expectedFingerprint: String?,
        val scrollFraction: Double,
        val sweepScrollPositions: Boolean,
        val expectedViewNodeId: String? = null,
    )
    private data class ReplayStep(
        val key: String,
        val occurrence: Int,
        val value: String?,
        val navigationSelectionKey: String? = null,
    )
    private data class Target(
        val id: String,
        val key: String,
        val occurrence: Int,
        val tag: String,
        val role: String,
        val dataQa: String,
        val dataItemKey: String,
        val label: String,
        val type: String,
        val placeholder: String,
        val kind: String,
        val disabled: Boolean,
        val contentEditable: Boolean,
        val href: String?,
        val optionValues: List<String>,
        val hasPopup: Boolean,
        val expanded: Boolean,
        val insideOverlay: Boolean,
        val insideNavigationSidebar: Boolean,
    )

    private companion object {
        val TEXT_INPUT_TYPES = setOf("", "text", "search", "email", "url", "tel", "number")

        val WORKSPACE_UI_READY_SCRIPT = """
            () => {
              if (document.readyState === "loading" || !document.body) return false;
              const selector = [
                "a[href]", "button", "input:not([type=\"hidden\"])", "textarea", "select",
                "[role=\"button\"]", "[role=\"link\"]", "[role=\"tab\"]",
                "[role=\"menuitem\"]", "[role=\"textbox\"]", "[contenteditable=\"true\"]"
              ].join(",");
              const visibleCount = Array.from(document.querySelectorAll(selector)).filter(el => {
                const rect = el.getBoundingClientRect();
                const style = getComputedStyle(el);
                return rect.width > 0 && rect.height > 0 &&
                  style.display !== "none" && style.visibility !== "hidden" &&
                  style.pointerEvents !== "none" && !el.closest("[aria-hidden=\"true\"]");
              }).length;
              return visibleCount >= 5 && (document.body.innerText || "").trim().length >= 20;
            }
        """.trimIndent()

        val HARD_STOP_LABELS = listOf(
            "sign out", "log out", "logout", "delete workspace", "remove workspace",
            "close workspace", "leave workspace", "delete account", "deactivate account",
            "permanently delete workspace",
        )
        val STATE_CHANGING_LABELS = listOf(
            "send message", "send reply", "submit message", "send", "submit", "add reaction",
            "react", "remove reaction", "mark as read", "mark unread", "join channel",
            "leave channel", "invite people", "invite members", "upload file",
            "delete message", "delete file", "remove member", "pin message", "unpin message",
            "save message", "unsave message", "star message", "archive", "snooze", "mute",
            "create channel", "create group", "edit profile",
        )
        const val MAX_TRANSIENT_FLEXPANES_TO_DISMISS = 3
        const val MAX_SKIPPED_TARGET_SAMPLES = 200

        val REPLAYABLE_LABELS = listOf(
            "open", "show", "view", "more", "menu", "thread", "reply", "profile",
            "search", "emoji", "reaction", "attach", "format", "details", "tabs", "channel",
            "conversation", "sidebar", "browse", "directory", "add reaction", "create", "new",
        )

        val VIEW_NODE_SCRIPT = """
            () => {
              const visible = (el) => {
                const r = el.getBoundingClientRect();
                const s = getComputedStyle(el);
                return r.width > 0 && r.height > 0 &&
                  s.display !== 'none' && s.visibility !== 'hidden' &&
                  !el.closest('[aria-hidden="true"]');
              };
              const describe = (el) => [
                el.tagName.toLowerCase(),
                el.getAttribute('role') || '',
                el.getAttribute('data-qa') || '',
                el.getAttribute('data-item-key') || '',
                el.getAttribute('type') || ''
              ].join(':');
              const interactive = [
                'a[href]', 'button', 'input:not([type="hidden"])', 'textarea', 'select',
                '[role="button"]', '[role="link"]', '[role="tab"]', '[role="menuitem"]',
                '[role="option"]', '[role="checkbox"]', '[role="radio"]', '[role="switch"]',
                '[role="treeitem"]', '[contenteditable="true"]'
              ].join(',');
              const overlaySelector = [
                '[role="dialog"]', '[role="alertdialog"]', '[role="menu"]',
                '[role="listbox"]', '[role="tooltip"]',
                '[data-qa*="thread_panel"]', '[data-qa*="thread-view"]',
                '[data-qa*="thread_view"]', '[data-qa*="right_pane"]',
                '[data-qa*="modal"]', '[data-qa*="popover"]'
              ].join(',');
              // A configured ambient overlay and every nested overlay/control inside it
              // are excluded from view identity. Some Slack dialogs expose nested modal
              // content roots and selected tabs that would otherwise make the transient
              // dialog look like a separately replayable workspace route.
              const isAmbientOverlayElement = (el) => {
                if (typeof window.sphinxAmbientOverlayMarkers === 'undefined') return false;
                return Array.from(window.sphinxAmbientOverlayMarkers).some(sel => {
                  return el.matches(sel) || el.closest(sel) !== null || el.querySelector(sel) !== null;
                });
              };
              const overlays = Array.from(document.querySelectorAll(overlaySelector))
                .filter(visible)
                // Slack's floating member profile flexpane is an ephemeral popover,
                // not a restorable parent view. A click outside it closes the card, and
                // a full workspace reload cannot recreate it. Its controls are still
                // discovered/captured normally; exclude only its presence from the
                // navigation identity so losing the popover cannot abort the whole crawl.
                .filter(root => root.querySelector('[data-qa^="member_profile_"]') === null)
                // Slack's DMs page renders the selected conversation as a role=dialog
                // containing its own view header and composer. That is the page content,
                // not a transient overlay; the active recent-conversation key already
                // supplies its stable navigation identity.
                .filter(root => !(
                  location.pathname.split('/').filter(Boolean).some((part, index) =>
                    part === 'dms' && index === 2
                  ) &&
                  root.matches('[role="dialog"]') &&
                  root.querySelector('[data-qa="view_header"]') !== null &&
                  root.querySelector('[data-qa="texty_input"]') !== null
                ))
                // Provider-specific ambient overlays may appear briefly during SPA
                // transitions or notifications. They should not participate in view
                // identity since navigation can succeed without them. Adapter can
                // supply custom ambient markers via workspaceUiReadyScript().
                .filter(root => !isAmbientOverlayElement(root))
                .map(root => {
                  const controls = Array.from(root.querySelectorAll(interactive))
                    .filter(visible)
                    .slice(0, 40)
                    .map(el => describe(el) + ':' +
                      (el.getAttribute('aria-expanded') || '') + ':' +
                      (el.getAttribute('aria-selected') || ''));
                  return describe(root) + '{' + controls.join(',') + '}';
                }).sort();
              // The selected channel-sidebar destination is essential route state:
              // Threads, Directories and Drafts can share /client/{workspace} while
              // rendering different content and different sets of conversation rows.
              const selectedItems = Array.from(document.querySelectorAll(
                '[role="tab"][aria-selected="true"],' +
                '[aria-current="page"]'
              )).filter(visible).filter(el => !isAmbientOverlayElement(el)).map(describe).sort();
              // Selected items in secondary navigation trees (for example Files'
              // Browse / Deleted sidebar) are route state too, even though their URL
              // may remain /unified-files and they are not in the channel sidebar.
              const selectedTreeItems = Array.from(document.querySelectorAll('[role="treeitem"]'))
                .filter(visible)
                .filter(el => !isAmbientOverlayElement(el))
                .filter(el => el.getAttribute('aria-selected') === 'true' ||
                  el.getAttribute('aria-current') === 'page' ||
                  el.querySelector('[aria-selected="true"],[aria-current="page"],[class*="--selected"]') !== null)
                .map(describe).sort();
              const selectedSidebarItemId =
                document.querySelector('[data-qa="channel-sidebar"]')
                  ?.getAttribute('data-qa-channel-sidebar-selected-item-id') || '';
              const queryKeys = Array.from(new URLSearchParams(location.search).keys()).sort();
              return {
                route: location.pathname + (queryKeys.length ? '?' + queryKeys.join('&') : ''),
                overlayKey: JSON.stringify({
                  overlays,
                  selectedItems,
                  selectedTreeItems,
                  selectedSidebarItemId
                })
              };
            }
        """.trimIndent()

        val DISCOVER_TARGETS_SCRIPT = """
            () => {
              const selector = [
                'a[href]', 'button', 'input:not([type="hidden"])', 'textarea', 'select',
                '[data-item-key]', '[role="button"]', '[role="link"]', '[role="tab"]', '[role="menuitem"]',
                '[role="option"]', '[role="checkbox"]', '[role="radio"]', '[role="switch"]',
                '[role="treeitem"]',
                '[role="textbox"]', '[contenteditable="true"]',
                '[tabindex]:not([tabindex="-1"])',
                '[data-qa]', '[data-testid]', '[aria-haspopup]', '[aria-expanded]', '[onclick]'
              ].join(',');
              const visible = (el) => {
                const r = el.getBoundingClientRect();
                const s = getComputedStyle(el);
                return r.width > 0 && r.height > 0 &&
                  s.display !== 'none' && s.visibility !== 'hidden' &&
                  s.pointerEvents !== 'none' && !el.closest('[aria-hidden="true"]');
              };
              const rawElements = Array.from(document.querySelectorAll(selector))
                .filter(visible)
                .filter(el => {
                  const tag = el.tagName.toLowerCase();
                  const role = el.getAttribute('role');
                  const style = getComputedStyle(el);
                  const semantic = ['a','button','input','textarea','select','summary'].includes(tag) ||
                    ['button','link','tab','menuitem','option','checkbox','radio','switch','textbox','treeitem'].includes(role) ||
                    el.isContentEditable || el.hasAttribute('tabindex') ||
                    el.hasAttribute('aria-haspopup') || el.hasAttribute('aria-expanded') ||
                    (el.hasAttribute('data-item-key') &&
                      el.getAttribute('data-item-key').toLowerCase().startsWith('sectionheading-'));
                  return semantic || style.cursor === 'pointer' || el.hasAttribute('onclick');
                });
              // Slack sidebar controls are often nested inside a keyed row.
              // Normalize the section, channel, DM or Threads item to that row so
              // wrapper + child button cannot become two independent clicks.
              const elements = Array.from(new Set(rawElements.map(el => {
                const owner = el.closest('[data-item-key]');
                const key = owner?.getAttribute('data-item-key') || '';
                const normalizedKey = key.toLowerCase();
                const navigationTreeRow = owner?.getAttribute('role') === 'treeitem' &&
                  owner.closest(
                    '[data-qa="channel-sidebar"],[class*="p-channel_sidebar"],[class*="p-browse_sidebar"]'
                  ) !== null;
                const sidebarItem = navigationTreeRow ||
                  normalizedKey.startsWith('sectionheading-') ||
                  /^[cdg][a-z0-9-]{4,30}$/.test(normalizedKey) ||
                  key === 'Vall_threads';
                return sidebarItem ? owner : el;
              }))).filter(visible).slice(0, 3000);
              return elements.map((el, id) => {
                el.setAttribute('data-sphinx-auto-crawl-id', String(id));
                const text = (el.getAttribute('aria-label') || el.getAttribute('title') ||
                  el.innerText || el.value || el.getAttribute('data-qa') || '')
                  .replace(/\s+/g, ' ').trim().slice(0, 120);
                const options = el.tagName.toLowerCase() === 'select'
                  ? Array.from(el.options).filter(o => !o.disabled).map(o => o.value).slice(0, 20)
                  : [];
                const sectionKey = el.getAttribute('data-item-key') || '';
                const isSectionHeading = sectionKey.toLowerCase().startsWith('sectionheading-');
                const keyedRows = Array.from(document.querySelectorAll('[data-item-key]'));
                const sectionIndex = keyedRows.indexOf(el);
                const followingRows = (() => {
                  if (sectionIndex < 0) return [];
                  const rows = [];
                  for (const row of keyedRows.slice(sectionIndex + 1)) {
                    const key = row.getAttribute('data-item-key') || '';
                    if (key.toLowerCase().startsWith('sectionheading-')) break;
                    rows.push(row);
                  }
                  return rows;
                })();
                const visibleSectionChildren = isSectionHeading && followingRows.some(row => {
                  const key = row.getAttribute('data-item-key') || '';
                  const sectionType = sectionKey.toUpperCase();
                  const expectedPrefixes = sectionType.includes('CHANNEL')
                    ? ['C'] : sectionType.includes('DM') ? ['D', 'G'] : [];
                  return visible(row) &&
                    (expectedPrefixes.length === 0 || expectedPrefixes.some(prefix => key.startsWith(prefix)));
                });
                const expanded = el.getAttribute('aria-expanded') === 'true' ||
                  !!el.querySelector('[aria-expanded="true"]') ||
                  visibleSectionChildren;
                return {
                  id: String(id),
                  tag: el.tagName.toLowerCase(),
                  role: el.getAttribute('role') || '',
                  label: text,
                  href: el.getAttribute('href') || '',
                  type: el.getAttribute('type') || '',
                  placeholder: el.getAttribute('placeholder') || '',
                  dataQa: el.getAttribute('data-qa') || '',
                  dataItemKey: el.getAttribute('data-item-key') || '',
                  title: el.getAttribute('title') || '',
                  hasPopup: !!el.getAttribute('aria-haspopup'),
                  expanded,
                  insideOverlay: !!el.closest(
                    '[role="dialog"],[role="alertdialog"],[role="menu"],[role="listbox"],' +
                    '[data-qa*="thread_panel"],[data-qa*="thread-view"],[data-qa*="thread_view"]'
                  ),
                  // Do not match generic app-shell classes such as
                  // p-ia4_client--sidebar-wide: that wrapper also contains the
                  // top nav, Files grids and other non-navigation content.
                  insideNavigationSidebar: !!el.closest(
                    '[data-qa="channel-sidebar"],[class*="p-channel_sidebar"],' +
                    '[class*="p-browse_sidebar"],' +
                    '[role="tree"][aria-label="Channels and direct messages"],' +
                    '[role="list"][aria-label="Recent conversations"]'
                  ),
                  disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
                  contentEditable: !!el.isContentEditable,
                  optionValues: options
                };
              });
            }
        """.trimIndent()

        val STATE_FINGERPRINT_SCRIPT = """
            () => {
              const controls = Array.from(document.querySelectorAll(
                'a[href],button,input:not([type="hidden"]),textarea,select,[role="button"],' +
                '[role="tab"],[role="menuitem"],[role="option"],[role="treeitem"],[contenteditable="true"],' +
                '[aria-haspopup],[aria-expanded],[data-qa],[data-testid],[onclick]'
              )).filter(el => {
                const r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
              }).slice(0, 180).map(el => [
                el.tagName, el.getAttribute('role') || '', el.getAttribute('aria-label') || '',
                el.getAttribute('data-qa') || '', el.getAttribute('data-item-key') || '',
                el.getAttribute('href') || '', el.getAttribute('placeholder') || '',
                el.getAttribute('aria-expanded') || '', el.getAttribute('aria-selected') || '',
                el.getAttribute('aria-current') || '', el.value || '', el.innerText || ''
              ].join(':'));
              const selectedSidebarItemId =
                document.querySelector('[data-qa="channel-sidebar"]')
                  ?.getAttribute('data-qa-channel-sidebar-selected-item-id') || '';
              return location.pathname + '|' + document.title + '|sidebar=' + selectedSidebarItemId + '|' +
                (document.body?.innerText || '').replace(/\s+/g, ' ').slice(0, 9000) +
                '|' + controls.join('|');
            }
        """.trimIndent()
    }
}
