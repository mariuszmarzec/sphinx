package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.recorder.BrowserWorkspaceRecorder
import dev.mariusz.sphinx.recorder.BrowserWorkspaceRecorderConfig
import dev.mariusz.sphinx.recorder.WorkspaceUrlPolicy
import dev.mariusz.sphinx.recorder.WorkspaceAutoCrawlerOptions
import java.nio.file.Path

/**
 * Automatic Slack workspace crawler using the provider-neutral browser recorder.
 *
 * The operator signs in once in a persistent profile. The crawler detects the
 * authenticated workspace and then explores the visible UI without manual prompts.
 */
object SlackWorkspaceRecorder {
    private const val DEFAULT_WORKSPACE_ID = "T0CJ373PAR1"
    private const val DEFAULT_WORKSPACE_URL = "https://app.slack.com/client/$DEFAULT_WORKSPACE_ID"

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        if (options.help) {
            printUsage()
            return
        }

        val profileDirectory = options.profileDirectory
        val outputDirectory = options.outputDirectory
        val configuredWorkspaceHost = requireNotNull(java.net.URI(options.workspaceUrl).host)
        val allowedHosts = setOf("app.slack.com", configuredWorkspaceHost)
        val policy = WorkspaceUrlPolicy(
            allowedHosts = allowedHosts,
            allowedPathPrefixes = setOf("/client/" + options.workspaceId),
            // Slack may serve its own sign-in form on app.slack.com outside /client/<workspace>.
            // This host is navigable for authentication but never accepted as a capture destination.
            allowedAuthenticationHosts = options.allowedAuthenticationHosts + configuredWorkspaceHost,
        )
        val adapter = SlackWorkspaceRecorderAdapter(
            workspaceId = options.workspaceId,
            allowedHosts = allowedHosts,
        )
        val recorder = BrowserWorkspaceRecorder.open(
            BrowserWorkspaceRecorderConfig(
                urlPolicy = policy,
                profileDirectory = profileDirectory,
                outputDirectory = outputDirectory,
                initialUrl = options.workspaceUrl,
                headless = false,
            ),
        )

        recorder.use { session ->
            println("Sphinx Slack automatic workspace crawler")
            println("Workspace: " + options.workspaceUrl)
            println("Dedicated Chromium profile: " + profileDirectory)
            println("Local raw capture: " + outputDirectory)
            println()
            println("Complete login/SSO/MFA in the visible Chromium window if needed.")
            println("The crawler starts automatically as soon as the authenticated workspace is ready.")
            waitForAuthenticatedWorkspace(session, policy, timeoutMillis = 10 * 60 * 1_000L)

            val visibleControls = session.waitForUiReady(
                minimumWaitMillis = 5_000L,
                timeoutMillis = 30_000L,
            )
            println("Slack workspace UI ready ($visibleControls visible controls).")

            val report = session.automaticCrawl(
                adapter = adapter,
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 750,
                    maxActions = 8_000,
                    maxDepth = 8,
                    maxTargetsPerState = 300,
                    settleMillis = 900.0,
                    maxRuntimeMillis = 30 * 60 * 1_000L,
                    progressIntervalMillis = 30 * 1_000L,
                    // Slack hydrates its SPA shell progressively. Route-specific readiness
                    // checks now wait for the correct surface; keep a bounded timeout so a
                    // genuinely unreplayable view does not stall the queue for 45 seconds.
                    restoreUiTimeoutMillis = 20_000L,
                    restoreIdentityStabilityMillis = 3_500L,
                    // This run is an evidence capture, not a synthetic interaction test.
                    // Never send messages, submit forms, change toggles or upload test files.
                    allowStateChangingActions = false,
                    // Opening a conversation/thread can mark it read in Slack. This dedicated
                    // Sphinx Lab capture explicitly accepts that read-state side effect so the
                    // crawler can inspect all discovered conversations; message mutations remain blocked.
                    allowReadStateChanges = true,
                    // Unknown controls must be classified by the Slack adapter or be skipped.
                    requireProviderClassification = true,
                    // Attempt visible app-rail sections. Home can be an idempotent no-op
                    // while the current channel route already belongs to the Home section.
                    allowWorkspaceAppRailNavigation = true,
                    workspaceAppRailTargetsSatisfiedByCurrentView = setOf(
                        "tab_rail_home_button",
                        "tab_rail_dms_button",
                        "tab_rail_files_button",
                    ),
                    allowFormInteractions = false,
                    // Open menus/popovers to capture their DOM, but never activate
                    // items inside them (reaction choices, message actions, etc.).
                    allowOverlayInteractions = false,
                    // Slack virtualizes long lists. Sample ten positions instead of
                    // four so longer sidebars and message panes expose more rows.
                    // Scroll every visible virtualized pane in overlapping viewport-sized steps.
                    // If a pane needs more than the per-view budget, the final report stays incomplete.
                    adaptiveScrollSampling = true,
                    maxScrollSamplesPerView = 40,
                    scrollViewportStepFraction = 0.8,
                    scrollSettleMillis = 450.0,
                    // Keep non-replayable entry points out of the unattended crawl.
                    // The assistant launcher and invite card can open flows that do not restore the parent view.
                    // Account switcher and team icon can cause navigation issues that break parent restoration.
                    // Scroll states (auto-00006, etc.) are transient and should not be enqueued.
                    excludedTargetDataQa = setOf(
                        "slackbot-ai-button", "action_card_invite",
                        "account_switcher_team_icon",
                        // These global menus/search surfaces do not contribute conversation
                        // history and can replace the active view or hide the workspace sidebar.
                        "top-nav-history-menu", "top_nav_search",
                        // This global Help Center input submits to slack.com/help/search,
                        // outside the Sphinx workspace and unrelated to workspace capture.
                        "search-help-center-input_input",
                        "activity-more-actions-button", "page_controls_toggle_button_grid",
                        "workspace_actions_button", "sweeper_button", "composer_button",
                        // This is a recipient picker, not a search field. Filling and Enter
                        // could start a new DM flow rather than capture existing conversations.
                        "dms_tab_page__destination-input",
                    ),
                    // Close only explicit, benign provider overlays through their own Close controls.
                    // Slack coachmarks are ReactModal portals whose transparent backdrop intercepts
                    // clicks across the entire page; the close button is safe and does not mutate data.
                    dismissDialogAriaLabels = setOf("Slackbot AI"),
                    dismissOverlayCloseButtonDataQa = setOf("coachmark-close-button"),
                    // Help and coachmark surfaces are transient onboarding chrome, not workspace views.
                    // Exclude them from view identity as a second line of defense if a close attempt
                    // races with Slack hydration.
                    ambientOverlaySelectors = listOf(
                        "[data-qa='whats-new-help-flexpane']",
                        "[data-qa='coachmark']",
                        // Slack's Help flexpane is global chrome, not part of the current
                        // workspace content view. It can disappear during restore.
                        "[role='dialog'][aria-label='Help']",
                        // Channel details is a transient metadata dialog opened from a
                        // channel header, not a separate message/history route. Capture
                        // its post-click DOM/screenshot, then use its explicit Close button
                        // to return to the underlying channel before continuing.
                        "[data-qa='channel_details_modal']",
                    ),
                    dismissAmbientOverlayCloseButtonSelectors = listOf(
                        // A Help flexpane may already be open when the capture starts.
                        // It is ambient workspace chrome and should not obscure the root view.
                        "[role='dialog'][aria-label='Help'] button[data-qa='close_flexpane']",
                        "[data-qa='channel_details_modal'] [data-qa='sk_close_modal_button']",
                    ),
                ),
                onProgress = { progress ->
                    val elapsedSeconds = progress.elapsedMillis / 1_000L
                    val elapsed = "%02d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60)
                    println(
                        "Crawl progress [$elapsed]: states=${progress.statesCaptured}, " +
                            "actions=${progress.actionsAttempted}, skipped=${progress.actionsSkipped}, " +
                            "failures=${progress.actionFailures}, queued=${progress.queuedViews}, " +
                            "visitedViews=${progress.visitedViewNodes}, unvisitedNodes=${progress.unvisitedViewNodes}, " +
                            "unvisitedVisits=${progress.unvisitedViewVisits}, " +
                            "scrollLimitedViews=${progress.scrollSamplingLimitedViews}, " +
                            "maxRequiredScrollSamples=${progress.maxRequiredScrollSamples}, " +
                            "appRail=${progress.workspaceAppRailTargetsVisited}/${progress.workspaceAppRailTargetsDiscovered}",
                    )
                },
            )
            println()
            println("Automatic crawl finished.")
            println("Distinct UI states captured: " + report.statesCaptured)
            println("UI interactions attempted: " + report.actionsAttempted)
            println("Controls skipped: " + report.actionsSkipped)
            if (report.skippedByReason.isNotEmpty()) {
                println("Skipped by reason:")
                report.skippedByReason.toSortedMap().forEach { (reason, count) ->
                    println("  " + reason + ": " + count)
                }
            }
            println("Interaction failures: " + report.actionFailures)
            println("Discovered view visits: " + report.queuedViews)
            println("Visited view nodes: " + report.visitedViewNodes)
            println("View graph edges: " + report.viewEdges)
            println("Duplicate view visits skipped: " + report.duplicateViewVisitsSkipped)
            println("Unvisited view nodes: " + report.unvisitedViewNodes)
            println("Unvisited queued view visits: " + report.unvisitedViewVisits)
            println("Discovered-visit queue complete: " + report.coverageComplete)
            println("Workspace coverage complete: " + report.workspaceCoverageComplete)
            if (report.workspaceCoverageBlockers.isNotEmpty()) {
                println("Workspace coverage blockers:")
                report.workspaceCoverageBlockers.sorted().forEach { println("  " + it) }
            }
            println("Read-state changes allowed: " + report.readStateChangesAllowed)
            println("Scroll-sampling-limited views: " + report.scrollSamplingLimitedViews)
            println("Maximum required scroll samples: " + report.maxRequiredScrollSamples)
            println("App-rail targets discovered: " + report.workspaceAppRailTargetsDiscovered.sorted())
            println("App-rail targets visited: " + report.workspaceAppRailTargetsVisited.sorted())
            println("Safety/size/runtime limit reached: " + report.limitReached)
            println("Stop reason: " + report.stopReason)
            println("Elapsed seconds: " + (report.elapsedMillis / 1_000.0))
        }
        println("Recorder closed. Review the local manifest before sanitizing fixtures.")
    }

    private fun waitForAuthenticatedWorkspace(
        recorder: BrowserWorkspaceRecorder,
        policy: WorkspaceUrlPolicy,
        timeoutMillis: Long,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var lastNotice = 0L
        while (System.currentTimeMillis() < deadline) {
            val currentUrl = recorder.currentUrl
            val path = runCatching { java.net.URI(currentUrl).path.orEmpty().lowercase() }.getOrDefault("")
            val title = recorder.currentTitle.lowercase()
            val loginRoute = path.contains("signin") || path.contains("sign_in") || path.contains("login")
            val authenticated = policy.isAllowedWorkspaceUrl(currentUrl) &&
                !loginRoute &&
                !title.contains("sign in") &&
                !title.contains("log in") &&
                !recorder.hasPasswordField
            if (authenticated) return

            if (System.currentTimeMillis() - lastNotice >= 10_000L) {
                println("Waiting for authenticated Slack workspace... finish login in Chromium; crawling will start automatically.")
                lastNotice = System.currentTimeMillis()
            }
            Thread.sleep(1_000L)
        }
        error(
            "Timed out waiting for an authenticated Slack workspace. " +
                "Complete login in the visible Chromium window and rerun the crawler.",
        )
    }

    private fun parseArgs(args: Array<String>): Options {
        var workspaceId = DEFAULT_WORKSPACE_ID
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        val dataDirectory = defaultDataDirectory()
        var profileDirectory = dataDirectory.resolve("slack-workspace-recorder-profile")
        var outputDirectory = dataDirectory.resolve("slack-workspace-recorder")
        var allowedAuthenticationHosts = emptySet<String>()
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--workspace-id" -> workspaceId = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-id")
                "--workspace-url" -> workspaceUrl = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-url")
                "--profile-dir" -> profileDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --profile-dir"))
                "--output-dir" -> outputDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --output-dir"))
                "--auth-hosts" -> {
                    val rawHosts = args.getOrNull(++index) ?: error("Missing value for --auth-hosts")
                    allowedAuthenticationHosts = rawHosts.split(',')
                        .map { it.trim() }
                        .filter(String::isNotBlank)
                        .toSet()
                }
                else -> error("Unknown argument: " + argument)
            }
            index++
        }
        require(workspaceId.matches(Regex("T[A-Z0-9]{6,20}"))) {
            "Workspace ID must look like a Slack workspace ID (T...)."
        }
        val expectedPath = "/client/" + workspaceId
        val uri = java.net.URI(workspaceUrl)
        require(
            uri.scheme == "https" &&
                uri.host?.lowercase()?.endsWith(".slack.com") == true &&
                uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443) &&
                uri.path == expectedPath &&
                uri.rawQuery == null &&
                uri.rawFragment == null,
        ) {
            "--workspace-url must be an HTTPS Slack workspace URL for the configured workspace ID."
        }
        return Options(
            workspaceId = workspaceId,
            workspaceUrl = workspaceUrl,
            profileDirectory = profileDirectory.toAbsolutePath().normalize(),
            outputDirectory = outputDirectory.toAbsolutePath().normalize(),
            allowedAuthenticationHosts = allowedAuthenticationHosts,
            help = help,
        )
    }

    private fun defaultDataDirectory(): Path {
        val windows = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
        return if (windows != null) {
            Path.of(windows).resolve("Sphinx")
        } else {
            Path.of(System.getProperty("user.home"), ".local", "share", "sphinx")
        }
    }

    private fun printUsage() {
        println(
            """
            Usage:
              gradle :connectors:slack:crawlSlackWorkspace
                [-PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1]
                [-PslackRecorderWorkspaceId=T0CJ373PAR1]
                [-PslackRecorderProfile=/path/to/dedicated-profile]
                [-PslackRecorderOutput=/path/to/local-capture]
                [-PslackRecorderAuthHosts=accounts.example.com,login.identity.example.com]

            Sign in once in the visible Chromium window when needed. The crawler
            starts automatically after the authenticated workspace is detected.
            It opens approved navigation and menu controls, but does not fill forms,
            send/edit/delete messages, react, upload files, invite, join or leave.
            Opening conversations/threads may mark them read; this is explicitly
            enabled for the dedicated Sphinx Lab capture. Unknown controls are skipped.
            Sign-out and workspace/account destruction controls are never activated.
            Raw HTML, screenshots and Playwright traces may contain private content.
            """.trimIndent(),
        )
    }

    private data class Options(
        val workspaceId: String,
        val workspaceUrl: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val allowedAuthenticationHosts: Set<String>,
        val help: Boolean,
    )
}
