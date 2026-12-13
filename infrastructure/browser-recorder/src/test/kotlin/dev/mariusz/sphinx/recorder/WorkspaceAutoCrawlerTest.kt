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
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader()
            .use { it.readText() }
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
            val captured = mutableListOf<String>()
            val actions = mutableListOf<WorkspaceRecorderAction>()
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
                recordAction = actions::add,
                options = WorkspaceAutoCrawlerOptions(
                    maxStates = 30,
                    maxActions = 60,
                    maxDepth = 3,
                    maxTargetsPerState = 50,
                    settleMillis = 0.0,
                    allowStateChangingActions = true,
                ),
            )

            val report = crawler.run()

            assertTrue(report.actionsAttempted > 0)
            assertTrue(report.statesCaptured > 1)
            assertEquals(report.actionsAttempted, actions.size)
            assertEquals(report.statesCaptured, captured.size)
            assertFalse(page.isClosed())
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
    }
}
