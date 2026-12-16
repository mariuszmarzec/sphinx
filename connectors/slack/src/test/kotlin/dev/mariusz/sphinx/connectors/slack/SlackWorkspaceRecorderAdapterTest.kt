package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import dev.mariusz.sphinx.recorder.WorkspaceActionClassification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackWorkspaceRecorderAdapterTest {
    private val adapter = SlackWorkspaceRecorderAdapter(
        workspaceId = "T0CJ373PAR1",
        allowedHosts = setOf("app.slack.com", "sphinx-lab.slack.com"),
    )

    @Test
    fun discoversTheSlackScenarioCatalogThroughTheGenericContract() {
        assertEquals("slack", adapter.providerId)
        assertEquals(
            SlackWorkspaceScenarioCatalog.scenarios.map { it.id },
            adapter.discoverScenarios().map { it.id },
        )
    }

    @Test
    fun rejectsUrlsOutsideTheConfiguredWorkspaceBoundary() {
        assertTrue(adapter.isWorkspaceUrlAllowed("https://app.slack.com/client/T0CJ373PAR1"))
        assertTrue(adapter.isWorkspaceUrlAllowed("https://sphinx-lab.slack.com/client/T0CJ373PAR1/C12345678"))
        assertFalse(adapter.isWorkspaceUrlAllowed("https://app.slack.com/client/TOTHER123/C12345678"))
        assertFalse(adapter.isWorkspaceUrlAllowed("https://evil-slack.com/client/T0CJ373PAR1"))
        assertFalse(adapter.isWorkspaceUrlAllowed("http://app.slack.com/client/T0CJ373PAR1"))
    }

    @Test
    fun homeAppRailNoOpIsSatisfiedOnlyByHomeAndChannelRoutes() {
        assertTrue(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_home_button",
                "https://app.slack.com/client/T0CJ373PAR1/C0CJ468BZLM",
            ),
        )
        assertTrue(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_home_button",
                "https://app.slack.com/client/T0CJ373PAR1",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_home_button",
                "https://app.slack.com/client/T0CJ373PAR1/activity-inbox",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_home_button",
                "https://app.slack.com/client/T0CJ373PAR1/dms",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/C0CJ468BZLM",
            ),
        )
    }

    @Test
    fun filesAppRailNoOpIsSatisfiedOnlyByFilesRoutes() {
        assertTrue(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/unified-files",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/C0CJ468BZLM",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/dms",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/activity-inbox",
            ),
        )
    }

    @Test
    fun dmsAppRailNoOpIsSatisfiedOnlyByDmsRoutes() {
        assertTrue(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_dms_button",
                "https://app.slack.com/client/T0CJ373PAR1/dms",
            ),
        )
        assertTrue(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_dms_button",
                "https://app.slack.com/client/T0CJ373PAR1/dms/D12345678",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_dms_button",
                "https://app.slack.com/client/T0CJ373PAR1/activity-inbox",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_dms_button",
                "https://app.slack.com/client/T0CJ373PAR1/C12345678",
            ),
        )
        assertFalse(
            adapter.isAppRailDestinationSatisfiedByCurrentView(
                "tab_rail_files_button",
                "https://app.slack.com/client/T0CJ373PAR1/dms",
            ),
        )
    }

    @Test
    fun workspaceReadinessRecognizesSlackPageSpecificContentSurfaces() {
        val script = adapter.workspaceUiReadyScript() ?: error("Slack readiness script must be provided")
        assertTrue(script.contains("data-qa=\"channel-sidebar\""))
        assertTrue(script.contains("data-qa=\"view_header\""))
        assertTrue(script.contains("data-qa=\"dms_tab_page__destination-input\""))
        assertTrue(script.contains("data-qa=\"dms_channel\""))
        assertTrue(script.contains("data-qa^=\"unfied_files_browser_\""))
        assertTrue(script.contains("data-qa=\"agent_browser_tabbed_view_header_title\""))
        assertTrue(script.contains("route.endsWith(\"/activity-inbox\")"))
        assertTrue(script.contains("route.endsWith(\"/dms\")"))
        assertTrue(script.contains("route.endsWith(\"/unified-files\")"))
        assertTrue(script.contains("route.endsWith(\"/platform\")"))
        assertTrue(script.contains("[role=\"tablist\"]"))
        assertTrue(script.contains("[role=\"tab\"]"))
        assertTrue(script.contains("data-qa^=\"activity-saved-view-tab-\""))
        assertTrue(script.contains("visibleActivityTabs.length >= 1"))
        assertTrue(script.contains("routeSegments.length === 2"))
        assertFalse(script.contains("activity-inbox-sidebar-header-title"))
        // Home's route-less Directories view has a sidebar but no view_header.
        assertFalse(script.contains("hasVisible('[data-qa=\"channel-sidebar\"]') &&"))
    }

    @Test
    fun workspaceReadinessAcceptsDeletedFilesEmptyStateWithoutBrowserResultsRoot() {
        val fixture = """
            <!doctype html>
            <html><head><title>Deleted files</title></head>
            <body>
              <div class="p-view_contents p-view_contents--primary" role="group">
                <div>
                  <h3>Nothing to see here</h3>
                  <p>You haven't deleted any canvases or lists recently.</p>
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
            page.navigate("https://mock.invalid/client/T0CJ373PAR1/unified-files")
            val script = adapter.workspaceUiReadyScript() ?: error("Slack readiness script must be provided")
            val ready = page.evaluate("($script)()") as Boolean

            assertEquals(0, page.locator("[data-qa^='unfied_files_browser_']").count())
            assertTrue(ready, "The Deleted empty state is a ready Files view even without the browser results root.")
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun selectedNavigationScriptFindsActiveItemsOnHomeFilesAndDmsRoutes() {
        val homeFixture = """
            <!doctype html>
            <html><body>
              <div class="sidebar" data-qa="channel-sidebar"
                data-qa-channel-sidebar-selected-item-id="UnifiedDirectory">
                <div role="tree">
                  <div id="unified_directory" role="treeitem" data-item-key="unified_directory"
                    aria-current="true">Directories</div>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val filesFixture = """
            <!doctype html>
            <html><body>
              <div class="p-browse_sidebar">
                <div role="tree">
                  <div id="BrowseUnifiedFiles" role="treeitem" data-item-key="BrowseUnifiedFiles">
                    <button class="p-browse_sidebar__item--selected">Browse</button>
                  </div>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val dmsFixture = """
            <!doctype html>
            <html><body>
              <div role="list" aria-label="Recent conversations">
                <div role="listitem" tabindex="0" data-item-key="D0CJBB1SMAM">Active DM</div>
                <div role="listitem" tabindex="-1" data-item-key="D0CJD7Y6YKW">Other DM</div>
              </div>
            </body></html>
        """.trimIndent()
        val playwright = Playwright.create()
        val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
        try {
            val page = browser.newPage()
            page.route("https://mock.invalid/**") { route ->
                val path = route.request().url().substringAfter("https://mock.invalid")
                val fixture = when {
                    path.endsWith("/unified-files") -> filesFixture
                    path.endsWith("/dms") -> dmsFixture
                    else -> homeFixture
                }
                route.fulfill(
                    com.microsoft.playwright.Route.FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/html; charset=utf-8")
                        .setBody(fixture),
                )
            }
            val script = adapter.selectedNavigationItemKeysScript()
            fun selectedKeys(): Set<String> =
                (page.evaluate("($script)()") as List<*>)
                    .mapNotNull { it?.toString() }
                    .toSet()

            page.navigate("https://mock.invalid/client/T0CJ373PAR1")
            assertEquals(setOf("unified_directory"), selectedKeys())

            page.navigate("https://mock.invalid/client/T0CJ373PAR1/unified-files")
            assertEquals(setOf("BrowseUnifiedFiles"), selectedKeys())

            page.navigate("https://mock.invalid/client/T0CJ373PAR1/dms")
            assertEquals(setOf("D0CJBB1SMAM"), selectedKeys())
        } finally {
            browser.close()
            playwright.close()
        }
    }

    @Test
    fun classifiesMutatingAndReadStateSensitiveActionsFailClosed() {
        assertEquals(WorkspaceActionClassification.FORBIDDEN, adapter.classifyAction("send-message"))
        assertEquals(WorkspaceActionClassification.FORBIDDEN, adapter.classifyAction("delete_message"))
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("thread-panel"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("open-thread"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("thread-reply-composer"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("global-threads"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("message-hover-actions"),
        )
        listOf("threads", "all", "dms", "mentions").forEach { tab ->
            assertEquals(
                WorkspaceActionClassification.READ_ONLY,
                adapter.classifyAction("activity-saved-view-tab-" + tab),
            )
        }
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("channel-sidebar-channel"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("C12345678"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("G12345678"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("Reply in thread"),
        )
        assertEquals(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            adapter.classifyAction("Vall_threads"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("sectionHeading-LCHANNELS"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("unified_directory"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("channel_sidebar_directories_link"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("Pbrowse-huddles"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("Pdrafts"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("BrowseUnifiedFiles"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("BrowseUnifiedFilesMedia"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("DeletedUnifiedFiles"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("Fs0CJCNX7QKD"),
        )
        assertEquals(
            WorkspaceActionClassification.READ_ONLY,
            adapter.classifyAction("empty-collection-Fs0CJCNX7QKD"),
        )
        assertEquals(
            WorkspaceActionClassification.UNKNOWN,
            adapter.classifyAction("addMoreChannels"),
        )
        assertEquals(
            WorkspaceActionClassification.UNKNOWN,
            adapter.classifyAction("more-actions"),
        )
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction("emoji"))
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction("user-button"))
        assertEquals(
            WorkspaceActionClassification.UNKNOWN,
            adapter.classifyAction("shortcuts-menu-trigger-channel"),
        )
        assertEquals(
            WorkspaceActionClassification.UNKNOWN,
            adapter.classifyAction("entity-header-star-button"),
        )
        assertEquals(
            WorkspaceActionClassification.UNKNOWN,
            adapter.classifyAction("huddle-channel-header-button"),
        )
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction("search-help-center-input_input"))
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction("future-action"))
        assertEquals(WorkspaceActionClassification.UNKNOWN, adapter.classifyAction(" "))
    }
}
