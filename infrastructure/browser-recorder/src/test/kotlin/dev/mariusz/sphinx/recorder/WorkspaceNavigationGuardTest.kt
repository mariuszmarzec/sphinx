package dev.mariusz.sphinx.recorder

import com.microsoft.playwright.Playwright
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceNavigationGuardTest {
    @Test
    fun blocksRedirectsToUnapprovedHostBeforeTheyLoad() {
        assertRedirectBlocked("https://evil.example.test/private")
    }

    @Test
    fun blocksRedirectsToUnapprovedPathOnAnOtherwiseAllowedHost() {
        assertRedirectBlocked("https://app.example.test/admin/private")
    }

    private fun assertRedirectBlocked(redirectTarget: String) {
        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val policy = WorkspaceUrlPolicy(
                    allowedHosts = setOf("app.example.test"),
                    allowedPathPrefixes = setOf("/workspace/123"),
                )
                val context = browser.newContext()
                WorkspaceNavigationGuard(policy).install(context)
                val page = context.newPage()
                val failedRequests = mutableListOf<String>()
                page.onRequestFailed { request -> failedRequests += request.url() }

                // Stub only the initial allowlisted document. The context guard
                // remains responsible for the redirected document request.
                page.route("https://app.example.test/workspace/123") { route ->
                    route.fulfill(
                        com.microsoft.playwright.Route.FulfillOptions()
                            .setStatus(302)
                            .setHeaders(mapOf("Location" to redirectTarget))
                            .setBody("Redirecting"),
                    )
                }

                runCatching { page.navigate("https://app.example.test/workspace/123") }

                assertTrue(
                    failedRequests.contains(redirectTarget),
                    "Expected the navigation guard to abort $redirectTarget before it loaded; failed=$failedRequests",
                )
                assertFalse(policy.isAllowedWorkspaceUrl(redirectTarget))
                context.close()
            } finally {
                browser.close()
            }
        }
    }
}
