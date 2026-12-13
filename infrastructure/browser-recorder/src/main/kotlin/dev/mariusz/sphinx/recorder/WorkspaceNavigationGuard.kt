package dev.mariusz.sphinx.recorder

import com.microsoft.playwright.BrowserContext

/**
 * Installs a request interception rule before the first page navigation.
 * Disallowed top-level and frame navigations are aborted before the browser
 * follows redirects or loads a destination outside the workspace/auth allowlist.
 *
 * Non-navigation subresources are left to the provider page; the manifest
 * records only bounded, allowlisted origin metadata for those requests.
 */
class WorkspaceNavigationGuard(
    private val urlPolicy: WorkspaceUrlPolicy,
) {
    fun install(context: BrowserContext) {
        context.route("**/*") { route ->
            val request = route.request()
            if (request.isNavigationRequest() && !urlPolicy.isAllowedNavigationUrl(request.url())) {
                route.abort()
            } else {
                route.resume()
            }
        }
    }
}
