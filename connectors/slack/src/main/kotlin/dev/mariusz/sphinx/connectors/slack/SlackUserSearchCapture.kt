package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitUntilState
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Interactive, read-only capture of Slack global people-search results.
 *
 * The operator performs the search in a dedicated persistent Chromium profile.
 * Only DOM evidence around exact query matches is written; browser storage,
 * cookies, network traffic, screenshots and unrelated conversation content are excluded.
 */
object SlackUserSearchCapture {
    @JvmStatic
    fun main(args: Array<String>) {
        val options = parse(args)
        Files.createDirectories(options.profile)
        Files.createDirectories(options.output.parent)
        Playwright.create().use { playwright ->
            val context = playwright.chromium().launchPersistentContext(
                options.profile,
                BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(false)
                    .setViewportSize(1440, 1000)
                    .setAcceptDownloads(false)
                    .setArgs(listOf("--no-first-run", "--disable-session-crashed-bubble")),
            )
            try {
                val page = context.pages().firstOrNull() ?: context.newPage()
                page.setDefaultTimeout(10_000.0)
                page.navigate(options.workspaceUrl, PageNavigateOptions())
                println("Slack user-search capture")
                println("Workspace: ${options.workspaceId}")
                println("Dedicated profile: ${options.profile}")
                println("Sign in if needed. In Slack global search, search for: ${options.query}")
                println("Open the people results so the matching person rows are visible.")
                println("Do not open a profile or DM. Return here and type CAPTURE.")
                check(readLine()?.trim() == "CAPTURE") { "Capture cancelled." }
                require(page.url().contains(options.workspaceId)) {
                    "Browser is not on the expected workspace ${options.workspaceId}."
                }
                val json = page.locator("body").evaluate(
                    """(body, query) => {
                      const norm = s => (s || '').replace(/\\s+/g, ' ').trim();
                      const q = query.toLowerCase();
                      const visible = el => !!(el.getClientRects().length) &&
                        getComputedStyle(el).visibility !== 'hidden';
                      const candidates = [...body.querySelectorAll(
                        '[role="option"], [role="listitem"], [data-qa], [data-item-key], a[href]'
                      )].filter(el => visible(el) && norm(el.innerText || el.getAttribute('aria-label')).toLowerCase().includes(q));
                      const rows = candidates.filter(el => !candidates.some(other =>
                        other !== el && el.contains(other) && norm(other.innerText).length > 0
                      )).slice(0, 30);
                      const attrs = el => {
                        const out = {};
                        for (const a of el.attributes || []) {
                          if (/^(data-qa|data-item-key|data-member-id|data-user-id|data-entity-id|href|role|aria-label|aria-labelledby|id)$/.test(a.name))
                            out[a.name] = a.value;
                        }
                        return out;
                      };
                      return JSON.stringify({
                        capturedAt: new Date().toISOString(),
                        query,
                        pagePath: location.pathname,
                        matchCount: rows.length,
                        searchInput: (() => {
                          const input = body.querySelector('[data-qa="texty_input"]');
                          return input ? {attrs: attrs(input), text: norm(input.innerText)} : null;
                        })(),
                        suggestionList: (() => {
                          const input = body.querySelector('[data-qa="texty_input"]');
                          const id = input?.getAttribute('aria-controls');
                          const list = id ? document.getElementById(id) : null;
                          return list ? {id, attrs: attrs(list), text: norm(list.innerText).slice(0, 4000),
                            outerHTML: list.outerHTML.slice(0, 30000)} : null;
                        })(),
                        matches: rows.map(el => {
                          let node = el, ancestors = [];
                          for (let i=0; node && i<10; i++, node=node.parentElement) ancestors.push({
                            tag: node.tagName, attrs: attrs(node), text: norm(node.innerText).slice(0, 1000),
                            outerHTML: node.outerHTML.slice(0, 16000)
                          });
                          const actionable = el.closest('[role="option"], [role="button"], button, a[href], [data-qa*="member"]');
                          return {tag: el.tagName, attrs: attrs(el), text: norm(el.innerText).slice(0, 1000),
                            actionable: actionable ? {tag: actionable.tagName, attrs: attrs(actionable),
                              text: norm(actionable.innerText).slice(0, 1000),
                              outerHTML: actionable.outerHTML.slice(0, 16000)} : null,
                            ancestors, outerHTML: el.outerHTML.slice(0, 12000)};
                        })
                      }, null, 2);
                    }""",
                    options.query,
                ) as String
                require(json.contains("\"matchCount\": 0").not()) {
                    "No visible result contains the exact query. Keep the results open and retry."
                }
                Files.writeString(options.output, json)
                println("Saved ${options.output}")
                println("Review the file before sharing: it may contain names and Slack identifiers.")
            } finally {
                context.close()
            }
        }
    }

    private data class Options(
        val workspaceUrl: String,
        val workspaceId: String,
        val query: String,
        val profile: Path,
        val output: Path,
    )

    private fun parse(args: Array<String>): Options {
        val values = args.toList().chunked(2).associate { pair ->
            require(pair.size == 2 && pair[0].startsWith("--")) { "Expected --name value arguments." }
            pair[0] to pair[1]
        }
        fun required(name: String) = values[name] ?: error("Missing $name")
        val workspaceId = required("--workspace-id")
        require(workspaceId.matches(Regex("T[A-Z0-9]{8,30}")))
        val query = required("--query")
        require(query.isNotBlank() && query.length <= 100)
        return Options(
            required("--workspace-url"), workspaceId, query,
            Path.of(required("--profile-dir")), Path.of(required("--output")),
        )
    }

    private fun PageNavigateOptions() =
        com.microsoft.playwright.Page.NavigateOptions()
            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
            .setTimeout(90_000.0)
}
