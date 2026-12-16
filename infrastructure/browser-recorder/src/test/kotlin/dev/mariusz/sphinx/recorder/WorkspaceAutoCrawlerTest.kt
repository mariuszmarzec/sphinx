package dev.mariusz.sphinx.recorder

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class WorkspaceAutoCrawlerTest {
    @Test
    fun crawlerCapturesInteractiveStatesAndReplaysMenuPathsWithoutManualPrompts() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack</title></head>
            <body>
              <button role="tab" type="button" disabled data-qa="mock-channel-tab" aria-selected="true">Channel view</button>
              <button role="tab" type="button" disabled data-qa="mock-home-tab" aria-selected="true">Home view</button>
              <button data-qa="restore-trigger"
                onclick="document.getElementById('temporary-panel').hidden = false">Open temporary panel</button>
              <div id="temporary-panel" role="dialog" aria-label="Temporary panel" hidden>
                <button>Temporary panel control</button>
              </div>
              <button id="menu-trigger" data-qa="menu-trigger" aria-label="More actions"
                onclick="document.getElementById('menu').hidden = false">More actions</button>
              <div id="menu" role="menu" hidden>
                <button role="menuitem" aria-label="Menu option"
                  onclick="document.getElementById('result').textContent = 'menu-selected';
                           document.getElementById('menu').hidden = true">Select option</button>
              </div>
              <a href="/client/T-MOCK/next" aria-label="Open another view">Open another view</a>
              <button data-qa="tab_rail_dms_button"
                onclick="window.location.href = '/client/T-MOCK/dms'">Direct Messages app rail</button>
              <input type="date" data-qa="mock-date-input" aria-label="Date filter">
              <input type="search" aria-label="Search" placeholder="Search"
                onkeydown="if(event.key === 'Enter') document.getElementById('result').textContent = this.value">
              <input type="search" data-qa="sidebar-text-filter-input_input"
                aria-label="Filter sidebar" placeholder="Filter channels">
              <div contenteditable="true" role="textbox" aria-label="Message"></div>
              <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                data-item-key="C-ACTIVE" aria-current="true">Current channel</div>
              <div role="treeitem" tabindex="-1" data-qa="virtual-list-item"
                data-item-key="Vall_threads"
                onclick="document.getElementById('result').textContent = 'threads-opened'">Threads</div>
              <div id="channel-group" tabindex="0"
                data-qa="virtual-list-item" data-item-key="sectionHeading-LCHANNELS"
                aria-expanded="false"
                onclick="this.setAttribute('aria-expanded', 'true');
                         document.getElementById('sample-channel').hidden = false">
                <button aria-expanded="false">Channels</button>
              </div>
              <div id="sample-channel" role="treeitem" tabindex="0" hidden
                data-qa="virtual-list-item" data-item-key="C-MOCK"
                onclick="this.setAttribute('aria-selected', 'true');
                         document.getElementById('result').textContent = 'channel-opened'">#sample-channel</div>
              <div id="dm-group" tabindex="0"
                data-qa="virtual-list-item" data-item-key="sectionHeading-LDM"
                aria-expanded="false"
                onclick="this.setAttribute('aria-expanded', 'true');
                         document.getElementById('sample-dm').hidden = false">
                <button aria-expanded="false">Direct Messages</button>
              </div>
              <div id="sample-dm" role="treeitem" tabindex="0" hidden
                data-qa="virtual-list-item" data-item-key="D-MOCK"
                onclick="this.setAttribute('aria-selected', 'true');
                         document.getElementById('result').textContent = 'dm-opened'">Test DM</div>
              <div id="archive-dm-group" role="button" tabindex="0"
                data-qa="virtual-list-item" data-item-key="sectionHeading-LDMARCHIVE"
                onclick="this.setAttribute('aria-expanded', 'false');
                         document.getElementById('archive-dm').hidden = true">Archived Direct Messages</div>
              <div id="archive-dm" role="treeitem" tabindex="0"
                data-qa="virtual-list-item" data-item-key="D-ARCHIVE"
                onclick="this.setAttribute('aria-selected', 'true');
                         document.getElementById('result').textContent = 'archive-dm-opened'">Archived DM</div>
              <div id="group-dm-group" tabindex="0"
                data-qa="virtual-list-item" data-item-key="sectionHeading-LGDM"
                onclick="localStorage.setItem('group-dm-section-clicks',
                         String(Number(localStorage.getItem('group-dm-section-clicks') || '0') + 1));
                         document.getElementById('sample-group-dm').hidden = true">Group DMs</div>
              <div id="sample-group-dm" role="treeitem" tabindex="0"
                data-qa="virtual-list-item" data-item-key="G12345678"
                onclick="localStorage.setItem('group-dm-row-clicks',
                         String(Number(localStorage.getItem('group-dm-row-clicks') || '0') + 1))">
                <button data-qa="group-dm-open-button">Group conversation</button>
              </div>
              <div id="scrollbox" style="height: 40px; overflow: auto">
                <div style="height: 600px">Virtualized Slack list</div>
              </div>
              <output id="scroll-output">idle</output>
              <script>
                document.getElementById('scrollbox').addEventListener('scroll', () => {
                  document.getElementById('scroll-output').textContent =
                    'scroll-' + document.getElementById('scrollbox').scrollTop;
                });
              </script>
              <output id="result"></output>
              <div role="listitem" tabindex="0" data-qa="virtual-list-item"
                data-item-key="123divider">Message date separator</div>
              <button data-qa="dynamic-counter"
                onclick="const next = Number(localStorage.getItem('dynamic-counter') || '0') + 1;
                         localStorage.setItem('dynamic-counter', String(next));
                         this.textContent = 'Dynamic button ' + next;
                         document.getElementById('dynamic-output').textContent = 'dynamic-' + next">
                Change rendered text without changing the view</button>
              <output id="dynamic-output"></output>
              <script>
                // Background controls are intentionally crawled once per route.
                // Keep this counter control on the root fixture view only so the
                // text-only identity assertion measures repeated work in one view,
                // not the expected attempt on the separate /next route.
                if (window.location.pathname.endsWith('/next')) {
                  document.querySelector('[data-qa="dynamic-counter"]').hidden = true;
                }
              </script>
              <script>window.slackbotLauncherClicks = 0;</script>
              <script>window.inviteCardClicks = 0;</script>
              <script>window.slackbotCloseClicks = 0;</script>
              <button data-qa="action_card_invite" onclick="window.inviteCardClicks++">Invite teammates</button>
              <button data-qa="slackbot-ai-button"
                onclick="window.slackbotLauncherClicks++">Open Slackbot</button>
              <div id="slackbot-dialog" role="dialog" aria-label="Slackbot AI" hidden>
                <button aria-label="Close"
                  onclick="window.slackbotCloseClicks++; document.getElementById('slackbot-dialog').hidden = true">×</button>
                <button>No thanks, take me to basic Slackbot</button>
              </div>
              <script>
                // Reproduce Slack hydration: on a later document load, the active
                // tab and provider dialog appear only after a short asynchronous delay.
                const loadCount = Number(sessionStorage.getItem("mock-load-count") || "0") + 1;
                sessionStorage.setItem("mock-load-count", String(loadCount));
                if (loadCount >= 2) {
                  document.querySelector("[data-qa='mock-channel-tab']")
                    .setAttribute("aria-selected", "false");
                  setTimeout(() => {
                    document.querySelector("[data-qa='mock-channel-tab']")
                      .setAttribute("aria-selected", "true");
                    document.getElementById("slackbot-dialog").hidden = false;
                  }, 900);
                }
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C-ACTIVE")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val captured = mutableListOf<String>()
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val progressEvents = mutableListOf<WorkspaceAutoCrawlerProgress>()
            val graphSnapshots = mutableListOf<WorkspaceAutoCrawlerGraph>()
            val crawler = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    assertEquals(0, page.locator("[data-sphinx-auto-crawl-id]").count())
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { action -> actions.add(action) },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 500, // Match the crawler default; maxActions below still bounds fixture work.
                    maxActions = 60,
                    maxDepth = 3,
                    maxTargetsPerState = 50,
                    settleMillis = 0.0,
                    allowStateChangingActions = true,
                    excludedTargetDataQa = setOf("slackbot-ai-button", "action_card_invite"),
                    dismissDialogAriaLabels = setOf("Slackbot AI"),
                    progressIntervalMillis = 1_000L,
                ),
                onProgress = { progressEvents += it },
                onGraph = { graphSnapshots += it },
            )

            val report = crawler.run()

            assertTrue(report.actionsAttempted > 0)
            assertTrue(report.statesCaptured > 1)
            assertEquals(report.actionsAttempted, actions.size)
            assertEquals(report.statesCaptured, captured.size)
            assertTrue(page.locator("#slackbot-dialog").isHidden())
            assertEquals(0, (page.evaluate("window.slackbotLauncherClicks") as Number).toInt())
            assertEquals(0, (page.evaluate("window.inviteCardClicks") as Number).toInt())
            assertTrue((page.evaluate("window.slackbotCloseClicks") as Number).toInt() > 0)
            assertTrue(actions.none { it.targetDataQa == "action_card_invite" })
            assertTrue(actions.none { it.targetDataQa == "slackbot-ai-button" })
            assertTrue(actions.none { it.targetDataQa == "tab_rail_dms_button" })
            assertEquals(1, report.skippedByReason["workspace-app-rail-navigation"])
            assertTrue(actions.any { it.targetDataQa == "menu-trigger" })
            assertEquals(1, report.skippedByReason["sidebar-filter-mutates-navigation-tree"])
            assertTrue(actions.none { it.targetDataQa == "sidebar-text-filter-input_input" })
            assertTrue(
                actions.any { it.targetHrefPath == "/client/T-MOCK/next" },
                "The full-navigation action must run so the test covers sidebar restoration after history navigation.",
            )
            assertTrue(actions.any { it.targetItemKey == "Vall_threads" })
            assertTrue(actions.none { it.targetItemKey == "C-ACTIVE" })
            assertEquals(1, report.skippedByReason["already-active-sidebar-item"])
            assertTrue((report.skippedByReason["non-interactive-list-divider"] ?: 0) >= 1)
            assertTrue((report.skippedByReason["unsupported-input-type"] ?: 0) >= 1)
            assertTrue(actions.any { it.targetDataQa == "restore-trigger" })
            assertTrue(actions.any { it.targetItemKey == "sectionHeading-LCHANNELS" })
            assertTrue(actions.any { it.targetItemKey == "C-MOCK" })
            assertTrue(actions.any { it.targetItemKey == "sectionHeading-LDM" })
            assertTrue(actions.any { it.targetItemKey == "D-MOCK" })
            assertTrue(actions.none { it.targetItemKey == "sectionHeading-LDMARCHIVE" })
            assertTrue(actions.any { it.targetItemKey == "D-ARCHIVE" })
            assertEquals(
                0,
                (page.evaluate("Number(localStorage.getItem('group-dm-section-clicks') || '0')") as Number).toInt(),
                "A section with a visible G-prefixed child must not be mistaken for collapsed.",
            )
            assertEquals(
                1,
                (page.evaluate("Number(localStorage.getItem('group-dm-row-clicks') || '0')") as Number).toInt(),
                "The group-DM row must be activated exactly once, including across fixture reloads.",
            )
            assertEquals(1, actions.count { it.targetItemKey == "G12345678" },
                "The group-DM row and its nested control must normalize to one target.")
            assertTrue(actions.none { it.targetDataQa == "group-dm-open-button" },
                "A nested control must not become a duplicate click target for the group-DM row.")
            assertTrue((report.skippedByReason["sidebar-section-already-expanded"] ?: 0) >= 1)
            assertTrue(
                actions.indexOfFirst { it.targetItemKey == "sectionHeading-LCHANNELS" } <
                    actions.indexOfFirst { it.targetDataQa == "dynamic-counter" },
                "The crawler must expand sidebar groups before exploring generic controls.",
            )
            assertTrue(
                actions.indexOfFirst { it.targetItemKey == "C-MOCK" } <
                    actions.indexOfFirst { it.targetDataQa == "dynamic-counter" },
                "Newly revealed channel rows must jump ahead of generic controls.",
            )
            assertEquals(
                "1",
                page.evaluate("localStorage.getItem('dynamic-counter')")?.toString(),
                "A text-only DOM change must not cause the same view/control to be crawled repeatedly.",
            )
            assertTrue(report.visitedViewNodes > 0)
            assertTrue(report.viewEdges > 0)
            assertTrue(graphSnapshots.isNotEmpty())
            assertEquals(
                report.visitedViewNodes,
                graphSnapshots.last().nodes.count { it.visited },
                "The report must count only graph nodes that were actually explored.",
            )
            assertEquals(report.viewEdges, graphSnapshots.last().edges.size)
            assertTrue(report.actionsAttempted > 1, "Crawler should continue after virtualized scroll changes the DOM.")
            assertEquals(report.actionsSkipped, report.skippedByReason.values.sum())
            assertTrue(progressEvents.isNotEmpty(), "Crawler must emit a final progress snapshot.")
            assertEquals(report.statesCaptured, progressEvents.last().statesCaptured)
            assertEquals(report.actionsAttempted, progressEvents.last().actionsAttempted)
            assertFalse(page.locator("#sample-channel").isHidden(), "The Channels section must remain expanded.")
            assertFalse(page.locator("#sample-dm").isHidden(), "The Direct Messages section must be expanded.")
            assertFalse(page.locator("#archive-dm").isHidden(), "Already-visible DM child must remain visible.")
            assertEquals(
                "queue-drained-incomplete",
                report.stopReason,
                "A drained queue with an unrestorable queued visit must not be reported as complete.",
            )
            assertFalse(report.coverageComplete)
            assertFalse(report.workspaceCoverageComplete)
            assertTrue(report.unvisitedViewVisits >= 1)
            assertTrue("discovered-view-visits-incomplete" in report.workspaceCoverageBlockers)
            assertTrue("workspace-app-rail-navigation" in report.workspaceCoverageBlockers)
            assertEquals(0, report.actionFailures)
            assertFalse(report.limitReached, "A drained queue must not be reported as a configured limit.")
            assertFalse(page.isClosed())
        } finally {
            browser.close()
            playwright.close()
        }
    }


    @Test
    fun providerReadinessWaitsForTheWorkspaceSurfaceInsteadOfGlobalChrome() {
        val fixture = """
            <!doctype html>
            <html><head><title>Delayed workspace fixture</title></head>
            <body>
              <div id="help-panel">Help and documentation for this workspace while it is loading.</div>
              <button disabled data-qa="global-control-1">History</button>
              <button disabled data-qa="global-control-2">Search</button>
              <button disabled data-qa="global-control-3">Help</button>
              <button disabled data-qa="global-control-4">Profile</button>
              <button disabled data-qa="global-control-5">Settings</button>
              <div id="workspace-surface" data-qa="mock-workspace-surface">
                <a id="open-child" href="/client/T-MOCK/next"
                  onclick="sessionStorage.setItem('child-opened', 'true')">Open child view</a>
                <button id="child-control" data-qa="child-control" hidden>Inspect child view</button>
              </div>
              <script>
                const isChild = location.pathname.endsWith('/next');
                const surface = document.getElementById('workspace-surface');
                if (isChild) {
                  document.getElementById('open-child').hidden = true;
                  document.getElementById('child-control').hidden = false;
                } else if (sessionStorage.getItem('child-opened') === 'true') {
                  // Simulate Slack's global chrome appearing before its virtualized
                  // workspace navigation and content surface are mounted.
                  surface.hidden = true;
                  setTimeout(() => { surface.hidden = false; }, 700);
                }
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
                override fun workspaceUiReadyScript(): String = """
                    () => {
                      const el = document.querySelector('[data-qa="mock-workspace-surface"]');
                      if (!el) return false;
                      const rect = el.getBoundingClientRect();
                      const style = getComputedStyle(el);
                      return rect.width > 0 && rect.height > 0 &&
                        style.display !== "none" && style.visibility !== "hidden";
                    }
                """.trimIndent()
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 2,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertEquals("queue-drained", report.stopReason)
            assertEquals(2, report.visitedViewNodes)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertTrue(actions.any { it.targetDataQa == "child-control" })
            assertEquals(0, report.actionFailures)
            assertFalse(report.limitReached)
            assertEquals(report.statesCaptured, captured.size)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun memberProfilePopoverContentChangesDoNotChangeWorkspaceViewIdentity() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack profile popover</title></head>
            <body>
              <div role="tab" aria-selected="true" aria-disabled="true" data-qa="channel-tab">Channel</div>
              <div id="profile-card" role="dialog">
                <button disabled data-qa="member_profile_status_btn">Status</button>
                <button disabled data-qa="member_profile_preview_btn">Preview</button>
                <button disabled data-qa="member_profile_more_btn">More</button>
              </div>
              <button data-qa="switch-profile" onclick="switchProfile()">Switch profile card</button>
              <script>
                function switchProfile() {
                  const panel = document.getElementById("profile-card");
                  panel.innerHTML = "";
                  for (const [qa, label] of [
                    ["member_profile_message_btn", "Message"],
                    ["member_profile_huddle_btn", "Huddle"],
                    ["member_profile_vip_btn", "VIP"],
                    ["member_profile_more_btn", "More"]
                  ]) {
                    const button = document.createElement("button");
                    button.disabled = true;
                    button.setAttribute("data-qa", qa);
                    button.textContent = label;
                    panel.appendChild(button);
                  }
                }
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 2,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertEquals(2, report.statesCaptured)
            assertEquals(1, report.visitedViewNodes)
            assertEquals(1, report.viewEdges)
            assertEquals(1, actions.count { it.targetDataQa == "switch-profile" && it.completed })
            assertEquals(0, report.actionFailures)
            assertEquals("queue-drained", report.stopReason)
            assertFalse(report.limitReached)
            assertEquals(report.statesCaptured, captured.size)
        } finally {
            browser.close()
            playwright.close()
        }
    }


    @Test
    fun configuredAmbientModalIsCapturedThenDismissedWithoutBecomingAViewNode() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock channel details</title></head>
            <body>
              <main id="channel-content">
                <button role="tab" type="button" data-qa="channel-tab" aria-selected="true">Channel</button>
                <span>Channel history</span>
                <button type="button" data-qa="channel_name" id="open-details">Channel details</button>
              </main>
              <div data-qa="channel_details_modal" role="dialog" aria-modal="false" hidden>
                <div data-qa="sk-modal-content">
                  <div data-qa="modal-content-inner">
                    <button type="button" role="tab" data-qa="channel-details-about-tab"
                      aria-selected="true">About</button>
                    <p>Channel metadata</p>
                    <button type="button" data-qa="sk_close_modal_button" id="close-details">Close</button>
                  </div>
                </div>
              </div>
              <script>
                const dialog = document.querySelector('[data-qa="channel_details_modal"]');
                document.getElementById('open-details').addEventListener('click', () => {
                  dialog.hidden = false;
                  document.getElementById('channel-content').style.pointerEvents = 'none';
                });
                document.getElementById('close-details').addEventListener('click', () => {
                  dialog.hidden = true;
                  document.getElementById('channel-content').style.pointerEvents = '';
                });
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C-MOCK")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            var modalWasVisibleWhenCaptured = false
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    if (label.startsWith("crawl-")) {
                        modalWasVisibleWhenCaptured =
                            page.locator("[data-qa='channel_details_modal']").isVisible()
                    }
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 2,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    allowOverlayInteractions = false,
                    ambientOverlaySelectors = listOf("[data-qa='channel_details_modal']"),
                    dismissAmbientOverlayCloseButtonSelectors = listOf(
                        "[data-qa='channel_details_modal'] [data-qa='sk_close_modal_button']",
                    ),
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertTrue(actions.any { it.targetDataQa == "channel_name" && it.completed })
            assertTrue(captured.any { it.startsWith("crawl-") }, "The opened modal must be captured before it is closed.")
            assertTrue(modalWasVisibleWhenCaptured, "The post-click capture must include the visible channel-details modal.")
            assertTrue(actions.none { it.targetDataQa == "channel-details-about-tab" })
            assertEquals(1, report.visitedViewNodes)
            assertEquals(0, report.unvisitedViewNodes)
            assertEquals(0, report.unvisitedViewVisits)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertEquals(0, report.skippedByReason["parent-view-restore-failed"] ?: 0)
            assertTrue(report.coverageComplete)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
            assertFalse(page.locator("[data-qa='channel_details_modal']").isVisible())
            assertEquals(report.statesCaptured, captured.size)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun transientMemberProfilePopoverCanCloseWithoutBreakingParentRestore() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack transient profile popover</title></head>
            <body>
              <div role="tab" aria-selected="true" aria-disabled="true" data-qa="channel-tab">Channel</div>
              <div id="profile-card" role="dialog">
                <button disabled data-qa="member_profile_more_btn">More</button>
              </div>
              <button data-qa="dismiss-profile"
                onclick="document.getElementById('profile-card').remove()">Dismiss profile</button>
              <button data-qa="continue-control"
                onclick="document.getElementById('result').textContent = 'continued'">Continue</button>
              <output id="result"></output>
              <script>
                // Slack does not recreate a transient profile popover from the
                // workspace URL after a full navigation. Keep it on the first load
                // only so the test catches regressions to URL-based parent restore.
                if (sessionStorage.getItem('profile-popover-initialized') === 'true') {
                  document.getElementById('profile-card').remove();
                } else {
                  sessionStorage.setItem('profile-popover-initialized', 'true');
                }
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 2,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertEquals(2, report.actionsAttempted)
            assertEquals(2, actions.count { it.completed })
            assertTrue(actions.any { it.targetDataQa == "dismiss-profile" })
            assertTrue(actions.any { it.targetDataQa == "continue-control" })
            assertEquals(0, report.actionFailures)
            assertEquals("queue-drained", report.stopReason)
            assertEquals(1, report.visitedViewNodes)
            assertEquals(2, report.viewEdges)
            assertFalse(report.limitReached)
            assertEquals(0, page.locator("#profile-card").count())
            assertEquals("continued", page.locator("#result").innerText())
            assertEquals(report.statesCaptured, captured.size)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun transientFlexpaneWithExplicitCloseControlDoesNotAbortParentExploration() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack flexpane restore</title></head>
            <body>
              <button data-qa="open-profile-pane" onclick="openProfilePane()">Open profile pane</button>
              <button data-qa="continue-after-profile">Continue exploration</button>
              <button disabled data-qa="disabled-fixture-control-1">Disabled fixture control</button>
              <button disabled data-qa="disabled-fixture-control-2">Disabled fixture control</button>
              <button disabled data-qa="disabled-fixture-control-3">Disabled fixture control</button>
              <output id="result"></output>
              <script>
                if (sessionStorage.getItem('continued-after-profile') === 'true') {
                  document.getElementById('result').textContent = 'continued';
                }
                window.addEventListener('keydown', event => {
                  if (event.key === 'Escape') event.preventDefault();
                });
                function openProfilePane() {
                  const pane = document.createElement('div');
                  pane.id = 'profile-flexpane';
                  pane.setAttribute('role', 'dialog');
                  const close = document.createElement('button');
                  close.setAttribute('data-qa', 'close_flexpane');
                  close.textContent = 'Close profile pane';
                  close.addEventListener('click', () => pane.remove());
                  const tab = document.createElement('button');
                  tab.setAttribute('role', 'tab');
                  tab.setAttribute('data-qa', 'tabs_item');
                  tab.setAttribute('aria-selected', 'true');
                  tab.textContent = 'Profile tab';
                  pane.append(close, tab);
                  document.body.append(pane);
                }
                document.querySelector('[data-qa="continue-after-profile"]')
                  .addEventListener('click', () => {
                    sessionStorage.setItem('continued-after-profile', 'true');
                    document.getElementById('result').textContent = 'continued';
                  });
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 2,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertTrue(report.actionsAttempted >= 3)
            assertEquals(report.actionsAttempted, actions.count { it.completed })
            assertTrue(actions.any { it.targetDataQa == "open-profile-pane" })
            assertTrue(actions.any { it.targetDataQa == "continue-after-profile" })
            assertTrue(actions.any { it.targetDataQa == "close_flexpane" })
            assertEquals(0, report.actionFailures)
            assertEquals("queue-drained", report.stopReason)
            assertFalse(report.limitReached)
            assertEquals(1, page.locator("#profile-flexpane").count())
            assertEquals("continued", page.locator("#result").innerText())
            assertEquals(report.statesCaptured, captured.size)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun failedParentRestoreAbandonsOnlyCurrentVisitAndContinuesQueuedViews() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock route-less workspace navigation</title></head>
            <body>
              <button id="route-less-tab" role="tab" aria-selected="false"
                data-qa="route-less-tab">Open route-less view</button>
              <a href="/client/T-MOCK/next" data-qa="next-route">Open next route</a>
              <button disabled>Fixture control one</button>
              <button disabled>Fixture control two</button>
              <button disabled>Fixture control three</button>
              <button disabled>Fixture control four</button>
              <button disabled>Fixture control five</button>
              <output id="result"></output>
              <script>
                const tab = document.getElementById('route-less-tab');
                const selected = sessionStorage.getItem('route-less-view') === 'true';
                tab.setAttribute('aria-selected', String(selected));
                tab.addEventListener('click', () => {
                  sessionStorage.setItem('route-less-view', 'true');
                  tab.setAttribute('aria-selected', 'true');
                });
                window.addEventListener('keydown', event => {
                  if (event.key === 'Escape') event.preventDefault();
                });
                if (window.location.pathname.endsWith('/next')) {
                  document.getElementById('result').textContent = 'next-route-restored';
                  tab.hidden = true;
                  document.querySelector('[data-qa="next-route"]').hidden = true;
                }
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val graphSnapshots = mutableListOf<WorkspaceAutoCrawlerGraph>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 30,
                    maxActions = 30,
                    maxDepth = 4,
                    maxTargetsPerState = 30,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    progressIntervalMillis = 1_000L,
                ),
                onGraph = { graphSnapshots += it },
            ).run()

            assertEquals(2, actions.count { it.targetDataQa == "route-less-tab" || it.targetDataQa == "next-route" })
            assertTrue(actions.any { it.targetDataQa == "route-less-tab" && it.completed })
            assertTrue(actions.any { it.targetDataQa == "next-route" && it.completed })
            assertEquals(0, report.actionFailures)
            assertEquals(1, report.skippedByReason["parent-view-restore-failed"])
            assertTrue(report.visitedViewNodes >= 3, "The BFS must continue to queued child views after one parent restore failure.")
            assertEquals("queue-drained", report.stopReason)
            assertFalse(report.limitReached)
            assertTrue(captured.any { it.startsWith("crawl-") })
            assertTrue(graphSnapshots.isNotEmpty())
            assertEquals(report.visitedViewNodes, graphSnapshots.last().nodes.count { it.visited })
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun crawlerOptionsRejectUnboundedOrInvalidLimits() {
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(maxActions = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(maxDepth = 21)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(settleMillis = -1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(maxRuntimeMillis = 999L)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(progressIntervalMillis = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(restoreUiTimeoutMillis = 1_000L)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(restoreIdentityStabilityMillis = 100L)
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(ambientOverlaySelectors = listOf("   "))
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(scrollFractions = emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(scrollFractions = listOf(0.2, 0.1))
        }
        assertFailsWith<IllegalArgumentException> {
            WorkspaceAutoCrawlerOptions(scrollFractions = listOf(0.0, 0.5, 1.0))
        }
    }

    @Test
    fun crawlerOptionsAcceptCustomRestoreTimeoutsAndAmbientOverlaySelectors() {
        val options = WorkspaceAutoCrawlerOptions(
            restoreUiTimeoutMillis = 45_000L,
            restoreIdentityStabilityMillis = 5_000L,
            ambientOverlaySelectors = listOf("[data-qa='whats-new-help-flexpane']"),
            allowFormInteractions = false,
            allowOverlayInteractions = false,
            scrollFractions = listOf(0.1, 0.5, 1.0),
        )
        assertEquals(45_000L, options.restoreUiTimeoutMillis)
        assertEquals(5_000L, options.restoreIdentityStabilityMillis)
        assertEquals(listOf("[data-qa='whats-new-help-flexpane']"), options.ambientOverlaySelectors)
        assertFalse(options.allowFormInteractions)
        assertFalse(options.allowOverlayInteractions)
        assertEquals(listOf(0.1, 0.5, 1.0), options.scrollFractions)
    }

    @Test
    fun readOnlyCrawlObservesFormsAndMenusWithoutActivatingTheirControls() {
        val fixture = """
            <!doctype html>
            <html><body>
              <script>window.crawlerMutations = 0;</script>
              <button data-qa="menu-trigger" onclick="document.getElementById('menu').hidden = false">More actions</button>
              <div id="menu" role="menu" hidden>
                <button role="menuitem" aria-label="Archive message"
                  onclick="window.crawlerMutations++">Archive message</button>
              </div>
              <input data-qa="profile-name" type="text" aria-label="Profile name">
              <input data-qa="search" type="search" aria-label="Search"
                onkeydown="if(event.key === 'Enter') document.getElementById('search-result').textContent = this.value">
              <input data-qa="toggle" type="checkbox" aria-label="Enable option">
              <select data-qa="select"><option value="first">First</option><option value="second">Second</option></select>
              <div data-qa="composer" contenteditable="true" role="textbox" aria-label="Message"></div>
              <output id="search-result"></output>
              <script>
                window.addEventListener('keydown', event => {
                  if (event.key === 'Escape') document.getElementById('menu').hidden = true;
                });
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String =
                    "() => !location.pathname.endsWith('/broken')"
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId in setOf("menu-trigger", "search")) {
                        WorkspaceActionClassification.READ_ONLY
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 30,
                    maxActions = 30,
                    maxDepth = 3,
                    maxTargetsPerState = 30,
                    settleMillis = 0.0,
                    allowStateChangingActions = false,
                    requireProviderClassification = true,
                    allowFormInteractions = false,
                    allowOverlayInteractions = false,
                    scrollFractions = listOf(1.0),
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertTrue(actions.any { it.targetDataQa == "menu-trigger" && it.completed })
            assertTrue(actions.none { it.targetDataQa == "profile-name" || it.targetDataQa == "toggle" ||
                it.targetDataQa == "select" || it.targetDataQa == "composer" })
            assertTrue(actions.none { it.targetRole == "menuitem" })
            assertEquals(0, (page.evaluate("window.crawlerMutations") as Number).toInt())
            assertEquals("", page.locator("[data-qa='profile-name']").inputValue())
            assertFalse(page.locator("[data-qa='toggle']").isChecked())
            assertEquals("first", page.locator("[data-qa='select']").inputValue())
            assertEquals("", page.locator("[data-qa='composer']").innerText())
            assertTrue(actions.any { it.targetKind == "search" && it.completed })
            assertTrue((report.skippedByReason["form-interaction-disabled"] ?: 0) >= 4)
            assertTrue((report.skippedByReason["overlay-control-not-activated"] ?: 0) >= 1)
            assertEquals(
                0,
                report.skippedByReason["provider-action-unclassified"] ?: 0,
                "Controls intentionally excluded by the capture profile are not missing provider navigation classifications.",
            )
        } finally {
            browser.close()
            playwright.close()
        }
    }





    @Test
    fun appRailDestinationIsVisitedOnlyAfterDistinctReplayableViewIsObserved() {
        val fixture = """
            <!doctype html>
            <html><body>
              <button data-qa="tab_rail_dms_button"
                onclick="history.pushState({}, '', '/client/T-MOCK/dms');
                         document.body.dataset.activeView = 'dms'">Direct Messages</button>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                // This fixture intentionally contains only the app-rail target.
                // Keep readiness strict but scoped to that single known control.
                override fun workspaceUiReadyScript(): String =
                    "() => document.querySelector('[data-qa=\\\"tab_rail_dms_button\\\"]') !== null"
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "tab_rail_dms_button") {
                        WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 2,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    allowReadStateChanges = true,
                    allowWorkspaceAppRailNavigation = true,
                    scrollSettleMillis = 0.0,
                ),
            ).run()

            assertEquals(setOf("tab_rail_dms_button"), report.workspaceAppRailTargetsDiscovered)
            assertEquals(setOf("tab_rail_dms_button"), report.workspaceAppRailTargetsVisited)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
            assertEquals(0, report.skippedByReason["workspace-app-rail-no-view-transition"] ?: 0)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun appRailNavigationIsPrioritizedBeforeConversationRows() {
        val fixture = """
            <!doctype html>
            <html><body>
              <button data-qa="tab_rail_activity_button"
                onclick="history.pushState({}, '', '/client/T-MOCK/activity-inbox');
                         document.body.dataset.activeView = 'activity'">Activity</button>
              <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                data-item-key="D12345678"
                onclick="window.dmClicks++; history.pushState({}, '', '/client/T-MOCK/dms/D12345678')">
                Test DM
              </div>
              <script>window.dmClicks = 0;</script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String =
                    "() => document.querySelector('[data-qa=\"tab_rail_activity_button\"]') !== null"
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "tab_rail_activity_button" || actionId == "D12345678") {
                        WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }

            WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 1,
                    maxDepth = 2,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    allowReadStateChanges = true,
                    allowWorkspaceAppRailNavigation = true,
                    scrollSettleMillis = 0.0,
                ),
            ).run()

            assertEquals(1, actions.size)
            assertEquals("tab_rail_activity_button", actions.single().targetDataQa)
            assertEquals(0, (page.evaluate("window.dmClicks") as Number).toInt())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun routeLessSelectedNavigationIsReplayedAndAlreadyActiveRowsAreNotClickedAgain() {
        val fixture = """
            <!doctype html>
            <html><head><title>Route-less navigation fixture</title></head>
            <body>
              <div class="sidebar" data-qa="channel-sidebar"
                data-qa-channel-sidebar-selected-item-id="UnifiedDirectory">
                <div role="tree">
                  <div id="unified_directory" role="treeitem" tabindex="0"
                    data-qa="virtual-list-item" data-item-key="unified_directory"
                    aria-current="true" onclick="selectNavigationItem('unified_directory')">
                    Directories
                  </div>
                  <div id="Vall_threads" role="treeitem" tabindex="-1"
                    data-qa="virtual-list-item" data-item-key="Vall_threads"
                    onclick="selectNavigationItem('Vall_threads')">
                    Threads
                  </div>
                </div>
              </div>
              <output id="active-view">unified_directory</output>
              <script>
                window.redundantSelectedClicks = Number(
                  sessionStorage.getItem('mock-redundant-selected-clicks') || '0'
                );
                function selectNavigationItem(key, countRedundant = true) {
                  const current = document.querySelector(
                    '[role="treeitem"][aria-current="true"]'
                  )?.getAttribute('data-item-key') || '';
                  if (current === key && countRedundant) {
                    window.redundantSelectedClicks++;
                    sessionStorage.setItem(
                      'mock-redundant-selected-clicks',
                      String(window.redundantSelectedClicks)
                    );
                  }
                  sessionStorage.setItem('mock-selected-navigation', key);
                  const sidebar = document.querySelector('[data-qa="channel-sidebar"]');
                  sidebar.setAttribute(
                    'data-qa-channel-sidebar-selected-item-id',
                    key === 'unified_directory' ? 'UnifiedDirectory' : key
                  );
                  document.querySelectorAll('[role="treeitem"]').forEach((item) => {
                    const selected = item.getAttribute('data-item-key') === key;
                    item.setAttribute('aria-current', selected ? 'true' : 'false');
                    item.setAttribute('aria-selected', selected ? 'true' : 'false');
                    item.setAttribute('tabindex', selected ? '0' : '-1');
                  });
                  document.getElementById('active-view').textContent = key;
                }
                const initial = sessionStorage.getItem('mock-selected-navigation') ||
                  'unified_directory';
                selectNavigationItem(initial, false);
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String = "() => true"
                override fun selectedNavigationItemKeysScript(): String = """
                    () => {
                      const selected = document.querySelector(
                        '[role="treeitem"][aria-current="true"][data-item-key]'
                      )?.getAttribute('data-item-key');
                      return selected ? [selected] : [];
                    }
                """.trimIndent()
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "unified_directory" || actionId == "Vall_threads") {
                        WorkspaceActionClassification.READ_ONLY
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 3,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    requireProviderClassification = true,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertEquals(0, (page.evaluate("window.redundantSelectedClicks") as Number).toInt())
            assertEquals(0, report.skippedByReason["parent-view-restore-failed"] ?: 0)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertEquals(0, report.unvisitedViewVisits)
            assertTrue((report.skippedByReason["already-active-navigation-selection"] ?: 0) > 0)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun activeDmSelectionIsPartOfViewIdentityAndIsReplayedAfterReload() {
        val fixture = """
            <!doctype html>
            <html><head><title>DM navigation fixture</title></head>
            <body>
              <div class="sidebar" data-qa="dms-sidebar">
                <div role="list" aria-label="Recent conversations">
                  <div role="listitem" tabindex="0" data-item-key="D0CJBB1SMAM"
                    onclick="selectDm('D0CJBB1SMAM')">Active DM A</div>
                  <div role="listitem" tabindex="-1" data-item-key="D0CJD7Y6YKW"
                    onclick="selectDm('D0CJD7Y6YKW')">DM B</div>
                </div>
              </div>
              <output id="active-dm">D0CJBB1SMAM</output>
              <script>
                window.redundantSelectedClicks = Number(
                  sessionStorage.getItem('mock-dm-redundant-clicks') || '0'
                );
                function selectDm(key, countRedundant = true) {
                  const current = document.querySelector(
                    '[role="listitem"][tabindex="0"][data-item-key]'
                  )?.getAttribute('data-item-key') || '';
                  if (current === key && countRedundant) {
                    window.redundantSelectedClicks++;
                    sessionStorage.setItem(
                      'mock-dm-redundant-clicks',
                      String(window.redundantSelectedClicks)
                    );
                  }
                  sessionStorage.setItem('mock-selected-dm', key);
                  document.querySelectorAll('[role="listitem"][data-item-key]').forEach((row) => {
                    row.setAttribute('tabindex', row.getAttribute('data-item-key') === key ? '0' : '-1');
                  });
                  document.getElementById('active-dm').textContent = key;
                }
                selectDm(
                  sessionStorage.getItem('mock-selected-dm') || 'D0CJBB1SMAM',
                  false
                );
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/dms")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String = "() => true"
                override fun selectedNavigationItemKeysScript(): String = """
                    () => {
                      const row = document.querySelector(
                        '[role="list"][aria-label="Recent conversations"] ' +
                        '[role="listitem"][tabindex="0"][data-item-key]'
                      );
                      const key = row?.getAttribute('data-item-key');
                      return key ? [key] : [];
                    }
                """.trimIndent()
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "D0CJBB1SMAM" || actionId == "D0CJD7Y6YKW") {
                        WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 3,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    allowReadStateChanges = true,
                    requireProviderClassification = true,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertEquals(0, (page.evaluate("window.redundantSelectedClicks") as Number).toInt())
            assertEquals(0, report.skippedByReason["parent-view-restore-failed"] ?: 0)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertEquals(0, report.unvisitedViewVisits)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun mainContentGridIsNotHashedAsTransientOverlay() {
        val fixture = """
            <!doctype html>
            <html><body>
              <main>
                <div role="grid" data-qa="grid-container">
                  <div role="row">
                    <div role="gridcell">
                      <button data-qa="browse_page_member_card_entity_edit_btn">Edit card</button>
                    </div>
                  </div>
                </div>
              </main>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.UNKNOWN
            }
            val graphSnapshots = mutableListOf<WorkspaceAutoCrawlerGraph>()
            WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 5,
                    maxActions = 5,
                    maxDepth = 0,
                    maxTargetsPerState = 5,
                    settleMillis = 0.0,
                    requireProviderClassification = true,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
                onGraph = { graphSnapshots += it },
            ).run()

            val rootNode = graphSnapshots.first().nodes.single()
            assertFalse(
                rootNode.overlayKey.contains("grid-container"),
                "A Slack directory/content grid is a page surface, not a transient overlay.",
            )
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun primaryDmConversationDialogIsNotHashedAsTransientOverlay() {
        val fixture = """
            <!doctype html>
            <html><body>
              <div role="list" aria-label="Recent conversations">
                <div role="listitem" tabindex="0" data-item-key="D12345678">Active DM</div>
              </div>
              <div role="dialog" aria-label="Conversation">
                <div data-qa="view_header">Conversation header</div>
                <div data-qa="message_pane">Message history</div>
                <div data-qa="message_input_container">
                  <div data-qa="texty_input" contenteditable="true" role="textbox"></div>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/dms")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun selectedNavigationItemKeysScript(): String = """
                    () => {
                      const row = document.querySelector(
                        '[role="list"][aria-label="Recent conversations"] ' +
                        '[role="listitem"][tabindex="0"][data-item-key]'
                      );
                      const key = row?.getAttribute("data-item-key");
                      return key ? [key] : [];
                    }
                """.trimIndent()
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.UNKNOWN
            }
            val graphSnapshots = mutableListOf<WorkspaceAutoCrawlerGraph>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 5,
                    maxActions = 5,
                    maxDepth = 0,
                    maxTargetsPerState = 5,
                    settleMillis = 0.0,
                    requireProviderClassification = true,
                    allowReadStateChanges = true,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
                onGraph = { graphSnapshots += it },
            ).run()

            val rootNode = graphSnapshots.first().nodes.single()
            assertTrue(rootNode.overlayKey.contains("provider-navigation=D12345678"))
            assertFalse(
                rootNode.overlayKey.contains("div:dialog"),
                "The active DMs conversation shell is identified by its selected row, not volatile dialog controls.",
            )
            assertEquals(1, report.visitedViewNodes)
            assertEquals(0, report.unvisitedViewVisits)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun adaptiveScrollSamplingUsesViewportOverlapAndReportsTruncatedViews() {
        fun crawl(maxSamples: Int): WorkspaceAutoCrawlerReport {
            val fixture = """
                <!doctype html>
                <html><body>
                  <div id="history" style="height: 100px; overflow-y: auto;">
                    <div style="height: 1100px;">Virtualized history fixture</div>
                  </div>
                  <output id="scroll-position">0</output>
                  <script>
                    const history = document.getElementById('history');
                    history.addEventListener('scroll', () => {
                      document.getElementById('scroll-position').textContent =
                        String(Math.round(history.scrollTop));
                    });
                  </script>
                </body></html>
            """.trimIndent()
            val playwright = Playwright.create()
            val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
            try {
                val page = browser.newPage()
                page.route("https://mock.invalid/**") { route ->
                    route.fulfill(
                        com.microsoft.playwright.Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("text/html; charset=utf-8")
                            .setBody(fixture),
                    )
                }
                page.navigate("https://mock.invalid/client/T-MOCK")
                val adapter = object : WorkspaceRecorderAdapter {
                    override val providerId: String = "test"
                    override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                    override fun isWorkspaceUrlAllowed(url: String): Boolean =
                        url.startsWith("https://mock.invalid/client/T-MOCK")
                    override fun classifyAction(actionId: String): WorkspaceActionClassification =
                        WorkspaceActionClassification.UNKNOWN
                }
                return WorkspaceAutoCrawler(
                    page = page,
                    adapter = adapter,
                    captureState = { label ->
                        CapturedWorkspaceState(
                            label = label,
                            safeUrl = page.url(),
                            capturedAt = "test",
                            htmlFile = label + ".html",
                            screenshotFile = label + ".png",
                        )
                    },
                    recordAction = {},
                    options = WorkspaceAutoCrawlerOptions(
                        maxStates = 100,
                        maxActions = 10,
                        maxDepth = 1,
                        maxTargetsPerState = 10,
                        settleMillis = 0.0,
                        adaptiveScrollSampling = true,
                        maxScrollSamplesPerView = maxSamples,
                        scrollViewportStepFraction = 0.8,
                        scrollSettleMillis = 0.0,
                    ),
                ).run()
            } finally {
                browser.close()
                playwright.close()
            }
        }

        val complete = crawl(maxSamples = 40)
        assertEquals(0, complete.scrollSamplingLimitedViews)
        assertEquals(13, complete.maxRequiredScrollSamples)
        assertTrue(complete.workspaceCoverageComplete)

        val capped = crawl(maxSamples = 6)
        assertEquals(1, capped.scrollSamplingLimitedViews)
        assertEquals(13, capped.maxRequiredScrollSamples)
        assertTrue(capped.workspaceCoverageBlockers.contains("scroll-sampling-budget-exceeded"))
        assertFalse(capped.workspaceCoverageComplete)
    }

    @Test
    fun readStateChangingNavigationRequiresExplicitOptIn() {
        fun runCapture(allowReadStateChanges: Boolean): Pair<Int, WorkspaceAutoCrawlerReport> {
            val fixture = """
                <!doctype html>
                <html><body>
                  <script>window.openCount = 0;</script>
                  <button data-qa="channel-sidebar-channel"
                    onclick="window.openCount++">Open test channel</button>
                </body></html>
            """.trimIndent()
            val playwright = Playwright.create()
            val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
            try {
                val page = browser.newPage()
                page.route("https://mock.invalid/**") { route ->
                    route.fulfill(
                        com.microsoft.playwright.Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("text/html; charset=utf-8")
                            .setBody(fixture),
                    )
                }
                page.navigate("https://mock.invalid/client/T-MOCK")
                val adapter = object : WorkspaceRecorderAdapter {
                    override val providerId: String = "test"
                    override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                    override fun isWorkspaceUrlAllowed(url: String): Boolean =
                        url.startsWith("https://mock.invalid/client/T-MOCK")
                    override fun classifyAction(actionId: String): WorkspaceActionClassification =
                        if (actionId == "channel-sidebar-channel") {
                            WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                        } else {
                            WorkspaceActionClassification.UNKNOWN
                        }
                }
                val report = WorkspaceAutoCrawler(
                    page = page,
                    adapter = adapter,
                    captureState = { label ->
                        CapturedWorkspaceState(
                            label = label,
                            safeUrl = page.url(),
                            capturedAt = "test",
                            htmlFile = label + ".html",
                            screenshotFile = label + ".png",
                        )
                    },
                    recordAction = {},
                    options = WorkspaceAutoCrawlerOptions(
                        maxStates = 10,
                        maxActions = 10,
                        maxDepth = 1,
                        maxTargetsPerState = 10,
                        settleMillis = 0.0,
                        allowReadStateChanges = allowReadStateChanges,
                        requireProviderClassification = true,
                        scrollFractions = listOf(1.0),
                    ),
                ).run()
                return (page.evaluate("window.openCount") as Number).toInt() to report
            } finally {
                browser.close()
                playwright.close()
            }
        }

        val blocked = runCapture(allowReadStateChanges = false)
        assertEquals(0, blocked.first)
        assertEquals(1, blocked.second.skippedByReason["provider-read-state-change-disabled"])

        val allowed = runCapture(allowReadStateChanges = true)
        assertEquals(1, allowed.first)
        assertTrue(allowed.second.readStateChangesAllowed)
    }

    @Test
    fun unclassifiedInteractiveControlsAreSkippedInStrictProviderCaptureMode() {
        val fixture = """
            <!doctype html>
            <html><body>
              <script>window.sideEffectCount = 0;</script>
              <button data-qa="future-huddle-control"
                onclick="window.sideEffectCount++">Start huddle</button>
              <button role="tab" data-qa="future-navigation-tab"
                onclick="window.sideEffectCount++">Future navigation tab</button>
              <input data-qa="search-help-center-input_input" type="search"
                aria-label="Search help center"
                onkeydown="if(event.key === 'Enter') window.sideEffectCount++">
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.UNKNOWN
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 1,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    requireProviderClassification = true,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertTrue(actions.none { it.targetDataQa == "future-huddle-control" ||
                it.targetDataQa == "search-help-center-input_input" })
            assertEquals(0, (page.evaluate("window.sideEffectCount") as Number).toInt())
            assertEquals("", page.locator("[data-qa='search-help-center-input_input']").inputValue())
            assertEquals(1, report.skippedByReason["provider-action-unclassified"])
            assertEquals(2, report.skippedByReason["provider-action-unclassified-non-navigation"])
            assertTrue(report.skippedTargetSamples.any {
                it.targetDataQa == "future-navigation-tab" &&
                    it.reason == "provider-action-unclassified"
            })
            assertTrue(report.skippedTargetSamples.any {
                it.targetDataQa == "search-help-center-input_input" &&
                    it.reason == "provider-action-unclassified-non-navigation"
            })
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun drainedQueueWithUnrestorableDiscoveredViewIsReportedAsIncomplete() {
        val fixture = """
            <!doctype html>
            <html><body>
              <a href="/client/T-MOCK/broken" data-qa="broken-view">Open broken view</a>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String =
                    "() => !location.pathname.endsWith('/broken')"
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 10,
                    maxDepth = 2,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    scrollFractions = listOf(1.0),
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertEquals("queue-drained-incomplete", report.stopReason)
            assertFalse(report.coverageComplete)
            assertTrue(report.unvisitedViewVisits >= 1)
            assertEquals(1, report.skippedByReason["visit-state-restore-failed"])
        } finally {
            browser.close()
            playwright.close()
        }
    }


    @Test
    fun providerForbiddenClassificationOverridesBroadCrawlerActionPermission() {
        val fixture = """
            <!doctype html>
            <html><body>
              <script>window.sideEffectCount = 0;</script>
              <button data-qa="danger-control" aria-label="Launch"
                onclick="window.sideEffectCount++">Launch</button>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "danger-control") {
                        WorkspaceActionClassification.FORBIDDEN
                    } else {
                        WorkspaceActionClassification.READ_ONLY
                    }
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 1,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    allowStateChangingActions = true,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertTrue(actions.none { it.targetDataQa == "danger-control" })
            assertEquals(0, (page.evaluate("window.sideEffectCount") as Number).toInt())
            assertEquals(1, report.skippedByReason["provider-forbidden-action"])
        } finally {
            browser.close()
            playwright.close()
        }
    }


 
    @Test
    fun routeLessSidebarSelectionIsCapturedAndReplayedAsPartOfTheViewPath() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack route-less sidebar</title></head>
            <body>
              <div data-qa="channel-sidebar"
                data-qa-channel-sidebar-selected-item-id="Vall_threads">
                <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                  data-item-key="Vall_threads"
                  onclick="selectSidebarItem('Vall_threads')">Threads</div>
                <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                  data-item-key="unified_directory"
                  onclick="selectSidebarItem('unified_directory')">Directories</div>
              </div>
              <main id="content">Threads conversation list loaded.</main>
              <button disabled>Fixture control one</button>
              <button disabled>Fixture control two</button>
              <button disabled>Fixture control three</button>
              <button disabled>Fixture control four</button>
              <button disabled>Fixture control five</button>
              <script>
                const sidebar = document.querySelector('[data-qa="channel-sidebar"]');
                const content = document.getElementById('content');
                function selectSidebarItem(itemKey) {
                  localStorage.setItem('selected-sidebar-item', itemKey);
                  sidebar.setAttribute('data-qa-channel-sidebar-selected-item-id', itemKey);
                  content.textContent = itemKey + ' content loaded.';
                }
                selectSidebarItem(localStorage.getItem('selected-sidebar-item') || 'Vall_threads');
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(
            BrowserType.LaunchOptions().setHeadless(true),
        )
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val captured = mutableListOf<String>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    captured += label
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 3,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertTrue(actions.any { it.targetItemKey == "Vall_threads" && it.completed })
            assertTrue(actions.any { it.targetItemKey == "unified_directory" && it.completed })
            assertEquals(2, report.visitedViewNodes)
            assertEquals(0, report.unvisitedViewVisits)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertTrue(report.coverageComplete)
            assertTrue(captured.size >= 2)
        } finally {
            browser.close()
            playwright.close()
        }
    }



    @Test
    fun configuredCoachmarkCloseControlIsDismissedBeforeRootCaptureAndCrawling() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock blocking Slack coachmark</title></head>
            <body>
              <div id="coachmark" role="dialog" aria-modal="false" data-qa="coachmark">
                <div>View and save draft messages</div>
                <button data-qa="coachmark-close-button" aria-label="Close"
                  onclick="document.getElementById('coachmark').hidden = true">Close</button>
              </div>
              <button data-qa="safe-control" aria-label="Safe control"
                onclick="window.safeControlClicks++">Safe control</button>
              <button disabled>Fixture control one</button>
              <button disabled>Fixture control two</button>
              <button disabled>Fixture control three</button>
              <button disabled>Fixture control four</button>
              <button disabled>Fixture control five</button>
              <script>window.safeControlClicks = 0;</script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "safe-control") WorkspaceActionClassification.READ_ONLY
                    else WorkspaceActionClassification.UNKNOWN
            }
            var capturesWithoutCoachmark = 0
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    assertTrue(page.locator("[data-qa='coachmark']").isHidden())
                    capturesWithoutCoachmark++
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 1,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    requireProviderClassification = true,
                    dismissOverlayCloseButtonDataQa = setOf("coachmark-close-button"),
                    ambientOverlaySelectors = listOf("[data-qa='coachmark']"),
                    allowOverlayInteractions = false,
                    progressIntervalMillis = 1_000L,
                ),
            ).run()

            assertTrue(capturesWithoutCoachmark >= 1)
            assertTrue(page.locator("[data-qa='coachmark']").isHidden())
            assertEquals(1, (page.evaluate("window.safeControlClicks") as Number).toInt())
            assertTrue(actions.any { it.targetDataQa == "safe-control" && it.completed })
            assertEquals(0, report.actionFailures)
            assertTrue(report.coverageComplete)
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun unclassifiedPopupTriggerIsNotAllowedByStrictProviderClassification() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock unclassified popup trigger</title></head>
            <body>
              <script>window.popupClicks = 0;</script>
              <button data-qa="unknown-popup-trigger" aria-haspopup="menu"
                onclick="window.popupClicks++">Open popup</button>
              <button disabled>Fixture control one</button>
              <button disabled>Fixture control two</button>
              <button disabled>Fixture control three</button>
              <button disabled>Fixture control four</button>
              <button disabled>Fixture control five</button>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.UNKNOWN
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 1,
                    maxTargetsPerState = 1,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    requireProviderClassification = true,
                ),
            ).run()

            assertTrue(actions.isEmpty())
            assertEquals(0, (page.evaluate("window.popupClicks") as Number).toInt())
            assertEquals(1, report.skippedByReason["provider-action-unclassified-non-navigation"])
            assertEquals(0, report.actionFailures)
            assertEquals(1, report.skippedTargetSamples.size)
            assertEquals("unknown-popup-trigger", report.skippedTargetSamples.single().targetDataQa)
            assertEquals(
                "provider-action-unclassified-non-navigation",
                report.skippedTargetSamples.single().reason,
            )
            assertFalse(report.workspaceCoverageBlockers.contains("provider-action-unclassified"))
            assertEquals(1, report.skippedTargetSamples.single().occurrences)
            assertEquals(0, report.skippedTargetSamplesTruncated)
        } finally {
            browser.close()
            playwright.close()
        }
    }



    @Test
    fun routeLessFilesSidebarSelectionIsCapturedAndReplayedWithHelpFlexpaneOpen() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack Files sidebar</title></head>
            <body>
              <nav class="p-browse_sidebar__list">
                <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                  data-item-key="BrowseUnifiedFiles">
                  <span class="p-browse_sidebar__item--selected">All files</span>
                </div>
                <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                  data-item-key="DeletedUnifiedFiles">
                  <span>Deleted</span>
                </div>
              </nav>
              <main id="content">BrowseUnifiedFiles content</main>
              <div role="dialog" aria-label="Help" class="p-help_flexpane">
                <p>Global Slack help content</p>
              </div>
              <script>
                const items = Array.from(document.querySelectorAll('[role="treeitem"]'));
                function selectItem(key) {
                  items.forEach(item => {
                    const selected = item.getAttribute('data-item-key') === key;
                    item.querySelector('span').classList.toggle('p-browse_sidebar__item--selected', selected);
                  });
                  document.getElementById('content').textContent = key + ' content loaded';
                }
                items.forEach(item => item.addEventListener('click', () =>
                  selectItem(item.getAttribute('data-item-key'))));
                selectItem('BrowseUnifiedFiles');
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/unified-files")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String =
                    "() => document.querySelector('[role=treeitem]') !== null"
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 3,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    progressIntervalMillis = 1_000L,
                    ambientOverlaySelectors = listOf("[role='dialog'][aria-label='Help']"),
                    allowOverlayInteractions = false,
                ),
            ).run()

            assertTrue(actions.any { it.targetItemKey == "DeletedUnifiedFiles" && it.completed })
            assertEquals(2, report.visitedViewNodes)
            assertEquals(0, report.unvisitedViewNodes)
            assertEquals(0, report.unvisitedViewVisits)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertTrue(report.coverageComplete, report.workspaceCoverageBlockers.toString())
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun configuredAppRailHomeNoOpIsSatisfiedByCurrentHomeRoute() {
        val fixture = """
            <!doctype html>
            <html><head><title>Mock Slack Home route</title></head>
            <body>
              <button data-qa="tab_rail_home_button"
                onclick="window.homeClicks++">Home</button>
              <script>window.homeClicks = 0;</script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK/C12345678")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String =
                    "() => document.querySelector('button[data-qa=tab_rail_home_button]') !== null"
                override fun isAppRailDestinationSatisfiedByCurrentView(
                    dataQa: String,
                    currentUrl: String,
                ): Boolean = dataQa == "tab_rail_home_button" && currentUrl.endsWith("/C12345678")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.MAY_CHANGE_READ_STATE
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 2,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    allowReadStateChanges = true,
                    requireProviderClassification = true,
                    allowWorkspaceAppRailNavigation = true,
                    workspaceAppRailTargetsSatisfiedByCurrentView = setOf("tab_rail_home_button"),
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertEquals(setOf("tab_rail_home_button"), report.workspaceAppRailTargetsDiscovered)
            assertEquals(setOf("tab_rail_home_button"), report.workspaceAppRailTargetsVisited)
            assertEquals(0, report.skippedByReason["workspace-app-rail-already-in-current-area"] ?: 0)
            assertEquals(0, report.skippedByReason["workspace-app-rail-no-view-transition"] ?: 0)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
            assertEquals(1, (page.evaluate("window.homeClicks") as Number).toInt())
        } finally {
            browser.close()
            playwright.close()
        }
    }


    @Test
    fun childDmSelectionIsAddedToReplayPathWhenReachedThroughAppRail() {
        val fixture = """
            <!doctype html>
            <html><head><title>Cross-route DMs replay fixture</title></head>
            <body>
              <button data-qa="tab_rail_dms_button" onclick="openDms()">Direct Messages</button>
              <main id="home-view">Home workspace view</main>
              <aside class="dms-sidebar" hidden>
                <div role="list" aria-label="Recent conversations">
                  <div role="listitem" tabindex="0" data-item-key="D0CJAAAAAAA"
                    onclick="selectDm('D0CJAAAAAAA')">Conversation A</div>
                  <div role="listitem" tabindex="-1" data-item-key="D0CJBBBBBBB"
                    onclick="selectDm('D0CJBBBBBBB')">Conversation B</div>
                </div>
              </aside>
              <main id="dms-view" hidden>
                <output id="active-dm"></output>
              </main>
              <script>
                function selectDm(key) {
                  sessionStorage.setItem('mock-selected-dm', key);
                  document.querySelectorAll('[role="listitem"][data-item-key]').forEach((row) => {
                    row.setAttribute('tabindex', row.getAttribute('data-item-key') === key ? '0' : '-1');
                  });
                  document.getElementById('active-dm').textContent = key;
                }
                function renderRoute() {
                  const isDms = location.pathname.endsWith('/dms');
                  document.getElementById('home-view').hidden = isDms;
                  document.querySelector('.dms-sidebar').hidden = !isDms;
                  document.getElementById('dms-view').hidden = !isDms;
                  if (isDms) {
                    const selected = sessionStorage.getItem('mock-selected-dm') || 'D0CJAAAAAAA';
                    selectDm(selected);
                  }
                }
                function openDms() {
                  history.pushState({}, '', '/client/T-MOCK/dms');
                  renderRoute();
                }
                window.addEventListener('popstate', renderRoute);
                renderRoute();
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            page.setDefaultTimeout(2_000.0)

            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun workspaceUiReadyScript(): String = "() => true"
                override fun selectedNavigationItemKeysScript(): String = """
                    () => {
                      if (!location.pathname.endsWith('/dms')) return [];
                      const active = document.querySelector(
                        '[role="list"][aria-label="Recent conversations"] ' +
                        '[role="listitem"][tabindex="0"][data-item-key]'
                      );
                      const key = active?.getAttribute('data-item-key');
                      return key ? [key] : [];
                    }
                """.trimIndent()
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "tab_rail_dms_button" ||
                        actionId == "D0CJAAAAAAA" ||
                        actionId == "D0CJBBBBBBB"
                    ) {
                        WorkspaceActionClassification.MAY_CHANGE_READ_STATE
                    } else {
                        WorkspaceActionClassification.UNKNOWN
                    }
            }

            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 20,
                    maxActions = 20,
                    maxDepth = 3,
                    maxTargetsPerState = 20,
                    settleMillis = 0.0,
                    allowReadStateChanges = true,
                    requireProviderClassification = true,
                    allowWorkspaceAppRailNavigation = true,
                    restoreUiTimeoutMillis = 5_000L,
                    restoreIdentityStabilityMillis = 500L,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertTrue(actions.any {
                it.targetItemKey == "D0CJBBBBBBB" && it.completed
            }, "The sibling DM must be explored after reaching DMs through the app rail.")
            assertEquals(0, report.skippedByReason["parent-view-restore-failed"] ?: 0)
            assertEquals(0, report.skippedByReason["visit-state-restore-failed"] ?: 0)
            assertEquals(0, report.unvisitedViewVisits)
            assertTrue(report.coverageComplete, report.workspaceCoverageBlockers.toString())
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun ambientHelpFlexpaneIsClosedBeforeRootCapture() {
        val fixture = """
            <!doctype html>
            <html><head><title>Ambient Help flexpane fixture</title></head>
            <body>
              <div role="dialog" aria-label="Help">
                <button data-qa="close_flexpane" aria-label="Close"
                  onclick="this.closest('[role=dialog]').hidden = true">Close Help</button>
                <p>Global Help content</p>
              </div>
              <button data-qa="safe-control">Safe workspace control</button>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    WorkspaceActionClassification.READ_ONLY
            }
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    assertTrue(page.locator("[role='dialog'][aria-label='Help']").isHidden(),
                        "The ambient Help panel must be closed before root evidence is captured.")
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = {},
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 1,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                    dismissAmbientOverlayCloseButtonSelectors = listOf(
                        "[role='dialog'][aria-label='Help'] button[data-qa='close_flexpane']",
                    ),
                ),
            ).run()

            assertTrue(report.statesCaptured >= 1)
            assertTrue(page.locator("[role='dialog'][aria-label='Help']").isHidden())
            assertEquals(0, report.actionFailures)
        } finally {
            browser.close()
            playwright.close()
        }
    }



    @Test
    fun genericWorkspaceSidebarShellDoesNotClassifyTopControlsAsNavigationAndNormalizesTreeRows() {
        val fixture = """
            <!doctype html>
            <html><head><title>Navigation scope fixture</title></head>
            <body>
              <div class="p-ia4_client--sidebar-wide">
                <button data-qa="unknown-top-control"
                  onclick="window.topControlClicks++">Top navigation control</button>
                <div data-qa="channel-sidebar">
                  <div role="tree" aria-label="Channels and direct messages">
                    <div role="treeitem" tabindex="0" data-qa="virtual-list-item"
                      data-item-key="Pbrowse-huddles"
                      onclick="window.sidebarRowClicks++">
                      Huddles
                      <span role="button" tabindex="0" data-qa="nested-sidebar-icon">Icon</span>
                    </div>
                  </div>
                </div>
              </div>
              <script>
                window.topControlClicks = 0;
                window.sidebarRowClicks = 0;
              </script>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            page.navigate("https://mock.invalid/client/T-MOCK")
            val adapter = object : WorkspaceRecorderAdapter {
                override val providerId: String = "test"
                override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()
                override fun isWorkspaceUrlAllowed(url: String): Boolean =
                    url.startsWith("https://mock.invalid/client/T-MOCK")
                override fun classifyAction(actionId: String): WorkspaceActionClassification =
                    if (actionId == "Pbrowse-huddles") WorkspaceActionClassification.READ_ONLY
                    else WorkspaceActionClassification.UNKNOWN
            }
            val actions = mutableListOf<WorkspaceRecorderAction>()
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = { label ->
                    CapturedWorkspaceState(
                        label = label,
                        safeUrl = page.url(),
                        capturedAt = "test",
                        htmlFile = label + ".html",
                        screenshotFile = label + ".png",
                    )
                },
                recordAction = { actions += it },
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 10,
                    maxActions = 10,
                    maxDepth = 0,
                    maxTargetsPerState = 10,
                    settleMillis = 0.0,
                    requireProviderClassification = true,
                    scrollSettleMillis = 0.0,
                    scrollFractions = listOf(1.0),
                ),
            ).run()

            assertEquals(1, actions.count { it.targetItemKey == "Pbrowse-huddles" })
            assertEquals("virtual-list-item", actions.single().targetDataQa)
            assertEquals(1, (page.evaluate("window.sidebarRowClicks") as Number).toInt())
            assertTrue(actions.none { it.targetDataQa == "nested-sidebar-icon" })
            assertEquals(0, (page.evaluate("window.topControlClicks") as Number).toInt())
            assertEquals(1, report.skippedByReason["provider-action-unclassified-non-navigation"])
            assertEquals(0, report.skippedByReason["provider-action-unclassified"] ?: 0)
            assertEquals(0, report.actionFailures)
            assertTrue(report.workspaceCoverageComplete, report.workspaceCoverageBlockers.toString())
        } finally {
            browser.close()
            playwright.close()
        }
    }


}