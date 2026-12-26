package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Passive, operator-annotated evidence capture for Slack READ/UNREAD discovery.
 *
 * It inspects the already-visible global Threads list and exports visible message
 * text and metadata for operator analysis. It never clicks, hovers, scrolls, opens
 * an entry, or changes read state. The artifact can contain confidential workspace content.
 */
object SlackReadStateEvidenceCapture {
    private const val DEFAULT_WORKSPACE_URL = "https://sphinx-lab.slack.com"
    private const val DEFAULT_WORKSPACE_ID = "T0CJ373PAR1"
    private val json = Json { prettyPrint = true }

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        if (options.help) {
            println(
                "Usage: captureSlackReadStateEvidence " +
                    "[--workspace-url URL] [--workspace-id T...] " +
                    "[--profile-dir PATH] [--output-dir PATH]"
            )
            return
        }
        run(options)
    }

    private fun run(options: Options) {
        validate(options)
        Files.createDirectories(options.profileDirectory)
        Files.createDirectories(options.outputDirectory)

        println("Sphinx Slack READ/UNREAD evidence capture")
        println("Workspace: ${options.workspaceUrl} (${options.workspaceId})")
        println("Dedicated browser profile: ${options.profileDirectory}")
        println("Output directory: ${options.outputDirectory}")
        println()
        println("Capture: visible thread/message content, authors, timestamps, links, attachments and reactions.")
        println("The evidence may contain confidential workspace content. Review it before sharing.")
        println("Do not share passwords, one-time codes, browser profiles, cookies or tokens.")

        val playwright = Playwright.create()
        try {
            val context = playwright.chromium().launchPersistentContext(
                options.profileDirectory,
                BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(false)
                    .setViewportSize(1440, 1000)
                    .setAcceptDownloads(false)
                    .setArgs(listOf("--no-first-run", "--disable-session-crashed-bubble")),
            )
            try {
                val page = context.pages().firstOrNull() ?: context.newPage()
                page.setDefaultTimeout(8_000.0)
                page.navigate(
                    canonicalWorkspaceUrl(options),
                    Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                        .setTimeout(90_000.0),
                )
                page.waitForTimeout(2_000.0)

                println()
                println("Sign in in the opened dedicated Chromium window if necessary.")
                if (!confirm("When the expected Sphinx Lab workspace is visible", "READY")) {
                    println("Capture cancelled.")
                    return
                }
                normalizeWorkspacePage(page, options)
                require(isWorkspacePage(page.url(), options.workspaceId)) {
                    "Browser is not in the expected Slack workspace: ${safeLocation(page.url())}"
                }

                println()
                println("Manually select the global Threads view in Slack.")
                println("Do not open a thread, click a row, hover, or scroll.")
                if (!confirm("When the Threads list is already visible and unchanged", "CAPTURE")) {
                    println("Capture cancelled.")
                    return
                }
                require(isWorkspacePage(page.url(), options.workspaceId)) {
                    "The page left the expected Slack workspace."
                }

                println("Waiting up to 15 seconds for the visible Threads list to finish rendering.")
                val captured = captureVisibleThreads(
                    page = page,
                    workspacePageUrl = page.url(),
                    configuredWorkspaceUrl = options.workspaceUrl,
                    waitTimeoutMillis = 15_000,
                )
                val markerCount = captured.threadsMarkerCount
                val listCount = captured.candidateListCount
                val rows = captured.rows
                val threads = captured.threads
                val annotationIndexes = visibleThreadRootRowIndexes(rows)
                require(annotationIndexes.isNotEmpty()) {
                    "No visible Threads root-heading rows are available for READ/UNREAD annotation. " +
                        "The capture found the list, but only visible root headings can be labelled. " +
                        "No evidence saved."
                }

                println()
                val messageCount = threads.sumOf { thread ->
                    (thread.jsonObject["messages"] as? JsonArray)?.size ?: 0
                }
                println("Captured ${threads.size} visible thread(s), $messageCount visible message(s), across ${rows.size} DOM row(s).")
                println("Message text, sender names, timestamps, links, attachment names and reactions are included in the evidence.")
                println("Only thread root headings are annotated; message rows and reply composers are not annotation targets.")
                println("For each thread, use R = known READ, U = known UNREAD, ? = unknown/not sure.")
                println("Do not infer a state from boldness, color, badges, or this capture's output.")
                println()

                val promptContextByRow = threads.mapIndexedNotNull { threadIndex, thread ->
                    val threadObject = thread.jsonObject
                    val visibleRootRow = threadObject["rootVisibleRowIndex"]
                        ?.jsonPrimitive?.content?.toIntOrNull() ?: return@mapIndexedNotNull null
                    visibleRootRow to (threadIndex + 1 to threadPromptContext(threadObject))
                }.toMap()
                val annotations = mutableMapOf<Int, String>()
                annotationIndexes.forEach { index ->
                    val visibleRow = rows[index].jsonObject["visibleIndex"]?.jsonPrimitive?.content?.toIntOrNull()
                        ?: index + 1
                    val (threadNumber, context) = promptContextByRow[visibleRow]
                        ?: (index + 1 to "thread preview unavailable")
                    annotations[index] = promptState(threadNumber, context)
                }

                val annotatedRows = kotlinx.serialization.json.buildJsonArray {
                    rows.forEachIndexed { index, element ->
                        val row = element.jsonObject.toMutableMap()
                        annotations[index]?.let { state ->
                            row["operatorKnownThreadState"] = JsonPrimitive(state)
                        }
                        add(JsonObject(row))
                    }
                }
                val annotatedThreads = kotlinx.serialization.json.buildJsonArray {
                    threads.forEach { thread ->
                        val threadObject = thread.jsonObject.toMutableMap()
                        val rootRow = threadObject["rootVisibleRowIndex"]?.jsonPrimitive?.content?.toIntOrNull()
                        val rowIndex = rows.indexOfFirst { row ->
                            row.jsonObject["visibleIndex"]?.jsonPrimitive?.content?.toIntOrNull() == rootRow
                        }
                        if (rowIndex >= 0) {
                            annotations[rowIndex]?.let { state ->
                                threadObject["operatorKnownThreadState"] = JsonPrimitive(state)
                            }
                        }
                        add(JsonObject(threadObject))
                    }
                }
                val evidence = buildJsonObject {
                    put("schemaVersion", 3)
                    put("capturedAt", Instant.now().toString())
                    put("workspaceId", options.workspaceId)
                    put("currentRoute", "global-threads-view")
                    put("captureMode", "passive-visible-global-threads-dom")
                    put("contentExportMode", "visible-thread-messages-with-metadata")
                    put("messageTextExported", true)
                    put("senderNamesExported", true)
                    put("userFacingLabelsExported", true)
                    put("linksExported", true)
                    put("attachmentNamesExported", true)
                    put("reactionsExported", true)
                    put("screenshotsCaptured", false)
                    put("networkRequestsInspected", false)
                    put("slackActionsPerformed", false)
                    put("clicked", false)
                    put("hovered", false)
                    put("scrolled", false)
                    put("openedThreads", false)
                    put("readStateMutated", false)
                    put("threadsMarkerCount", JsonPrimitive(markerCount))
                    put("candidateListCount", JsonPrimitive(listCount))
                    put("annotationUnit", "visible-thread-root-heading")
                    put("annotationTargetCount", JsonPrimitive(annotationIndexes.size))
                    put("rows", annotatedRows)
                    put("threads", annotatedThreads)
                    put("domDiagnostics", captured.diagnostics)
                    put("interpretationWarning", JsonPrimitive(
                        "Operator labels are independent annotations, not DOM-derived truth. " +
                            "UNKNOWN must remain unknown. Styling and generic badges are not proof."
                    ))
                }
                val output = options.outputDirectory.resolve("read-state-evidence.json")
                Files.writeString(output, json.encodeToString(evidence))
                println()
                println("Evidence saved: $output")
                println("The JSON includes visible Slack message content. Do not share the browser profile.")
            } finally {
                context.close()
            }
        } finally {
            playwright.close()
        }
    }

    /**
     * Extracts the structural representation and visible message content from the
     * currently visible Threads list. Kept separate from the interactive runner so
     * the browser capture contract can be exercised against offline DOM fixtures.
     */
    internal fun captureVisibleThreads(
        page: Page,
        workspacePageUrl: String,
        configuredWorkspaceUrl: String = workspacePageUrl,
        waitTimeoutMillis: Long = 0,
    ): VisibleThreadsCapture {
        require(waitTimeoutMillis in 0..30_000) {
            "Threads DOM wait timeout must be between 0 and 30000 milliseconds."
        }
        val deadline = System.nanoTime() + waitTimeoutMillis * 1_000_000L
        var captured: JsonObject
        var markerCount: Int
        var listCount: Int
        var rows: kotlinx.serialization.json.JsonArray
        var diagnostics: JsonObject
        do {
            val raw = page.evaluate(
                CAPTURE_SCRIPT,
                mapOf(
                    "workspacePageUrl" to workspacePageUrl,
                    "configuredWorkspaceUrl" to configuredWorkspaceUrl,
                ),
            ) as? String
                ?: error("Slack DOM capture did not return JSON.")
            captured = json.parseToJsonElement(raw).jsonObject
            markerCount = captured["threadsMarkerCount"]?.toString()?.toIntOrNull() ?: 0
            listCount = captured["candidateListCount"]?.toString()?.toIntOrNull() ?: 0
            rows = captured["rows"] as? kotlinx.serialization.json.JsonArray
                ?: error("Capture did not return a row array.")
            diagnostics = captured["diagnostics"] as? JsonObject
                ?: buildJsonObject {}
            val ready = markerCount == 1 && listCount == 1 && rows.isNotEmpty()
            val remainingNanos = deadline - System.nanoTime()
            if (ready || remainingNanos <= 0) break
            page.waitForTimeout(minOf(250.0, remainingNanos / 1_000_000.0))
        } while (true)

        fun diagnosticCount(name: String): Int =
            diagnostics[name]?.toString()?.toIntOrNull() ?: 0
        val diagnosticSummary =
            "DOM counts: visibleLists=${diagnosticCount("visibleListCount")}, " +
                "renderedLists=${diagnosticCount("renderedListCount")}, " +
                "allLists=${diagnosticCount("totalListCount")}, " +
                "visibleListItems=${diagnosticCount("visibleListItemCount")}, " +
                "renderedListItems=${diagnosticCount("renderedListItemCount")}, " +
                "rootHeadingRows=${diagnosticCount("rootHeadingCandidateCount")}, " +
                "visibleRootHeadingRows=${diagnosticCount("visibleRootHeadingCandidateCount")}, " +
                "archiveLinkRows=${diagnosticCount("archiveLinkRowCount")}, " +
                "visibleThreads=${diagnosticCount("visibleThreadCount")}, " +
                "visibleMessages=${diagnosticCount("visibleMessageCount")}."
        require(markerCount == 1) {
            "Expected exactly one visible global Threads marker; found $markerCount. $diagnosticSummary"
        }
        require(listCount == 1) {
            "Expected exactly one candidate Threads list; found $listCount. $diagnosticSummary"
        }
        require(rows.isNotEmpty()) {
            "No visible Threads rows were found. $diagnosticSummary"
        }
        val threads = captured["threads"] as? JsonArray
            ?: error("Capture did not return grouped visible thread content.")
        return VisibleThreadsCapture(
            threadsMarkerCount = markerCount,
            candidateListCount = listCount,
            rows = rows,
            threads = threads,
            diagnostics = diagnostics,
        )
    }

    /**
     * Returns indexes of visible virtual rows that represent thread root headings.
     * Message rows and reply composers are deliberately excluded from operator
     * READ/UNREAD annotation; they remain in the artifact as structural context.
     */
    internal fun visibleThreadRootRowIndexes(
        rows: kotlinx.serialization.json.JsonArray,
    ): List<Int> = rows.mapIndexedNotNull { index, element ->
        index.takeIf {
            element.jsonObject["threadRootHeading"]?.toString() == "true"
        }
    }

    internal data class VisibleThreadsCapture(
        val threadsMarkerCount: Int,
        val candidateListCount: Int,
        val rows: JsonArray,
        val threads: JsonArray,
        val diagnostics: JsonObject,
    )

    internal fun threadPromptContext(thread: JsonObject): String {
        val heading = (thread["headingText"] as? JsonPrimitive)?.contentOrNull
            .orEmpty()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(100)
        val messages = (thread["messages"] as? JsonArray).orEmpty().mapNotNull { element ->
            val message = element.jsonObject
            val sender = (message["sender"] as? JsonPrimitive)?.contentOrNull
                .orEmpty()
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(48)
            val timestamp = (message["timestampText"] as? JsonPrimitive)?.contentOrNull
                .orEmpty()
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(32)
            val body = (message["text"] as? JsonPrimitive)?.contentOrNull
                .orEmpty()
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(120)
            val attachments = (message["attachmentNames"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .map { it.replace(Regex("\\s+"), " ").trim() }
                .filter(String::isNotBlank)
                .take(2)
            val bodyWithAttachments = listOf(
                body,
                attachments.takeIf { it.isNotEmpty() }?.joinToString(
                    prefix = " [",
                    postfix = "]",
                ),
            ).filterNotNull().filter { it.isNotBlank() }.joinToString("")
            val content = listOf(sender, timestamp).filter(String::isNotBlank).joinToString(" · ")
            val line = listOf(content, bodyWithAttachments).filter(String::isNotBlank).joinToString(": ")
            line.takeIf(String::isNotBlank)
        }
        val visibleConversation = when {
            messages.size <= 2 -> messages
            else -> listOf(messages.first(), messages.last())
        }
        return (listOf(heading).filter(String::isNotBlank) + visibleConversation.map { "  $it" })
            .joinToString("\n")
    }

    private fun promptState(threadNumber: Int, context: String): String {
        while (true) {
            println("Thread #$threadNumber")
            if (context.isNotBlank()) println(context)
            print("Known state R / U / ? (Enter = ?): ")
            when (readlnOrNull()?.trim()?.uppercase()) {
                null, "", "?" -> return "UNKNOWN"
                "R" -> return "READ"
                "U" -> return "UNREAD"
                else -> println("Enter R, U, or ?.")
            }
        }
    }

    private fun confirm(prompt: String, expected: String): Boolean {
        print("$prompt (type $expected): ")
        return readlnOrNull()?.trim() == expected
    }

    private fun validate(options: Options) {
        require(options.workspaceId.matches(Regex("^T[A-Z0-9]{6,20}$"))) {
            "Workspace ID must look like a Slack workspace ID (T...)."
        }
        val uri = URI(options.workspaceUrl)
        require(uri.scheme == "https" && isSlackHost(uri.host.orEmpty())) {
            "Workspace URL must be an HTTPS Slack workspace URL."
        }
        require(uri.userInfo == null && (uri.port == -1 || uri.port == 443)) {
            "Workspace URL must not include user information or a non-standard port."
        }
        require(uri.rawQuery == null && uri.rawFragment == null) {
            "Workspace URL must not contain a query string or fragment."
        }
    }

    /**
     * Slack's vanity workspace host can render an application-level glitch page
     * even when the persistent browser profile is authenticated. Enter through
     * Slack's canonical client route so the app shell and workspace are resolved
     * by the same host used by Slack's own navigation.
     */
    private fun canonicalWorkspaceUrl(options: Options): String =
        "https://app.slack.com/client/" + options.workspaceId

    private fun normalizeWorkspacePage(page: Page, options: Options) {
        val current = runCatching { URI(page.url()) }.getOrNull() ?: return
        val configuredHost = runCatching { URI(options.workspaceUrl).host }.getOrNull()
        val workspaceRoot = current.scheme == "https" &&
            current.host.equals(configuredHost, ignoreCase = true) &&
            current.userInfo == null && (current.port == -1 || current.port == 443) &&
            current.path.orEmpty().trimEnd('/').isEmpty()
        if (workspaceRoot) {
            page.navigate(
                "https://app.slack.com/client/" + options.workspaceId,
                Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                    .setTimeout(45_000.0),
            )
            page.waitForTimeout(1_500.0)
        }
    }

    private fun isWorkspacePage(url: String, workspaceId: String): Boolean = runCatching {
        val uri = URI(url)
        val path = uri.path.orEmpty()
        uri.scheme == "https" && isSlackHost(uri.host.orEmpty()) &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            (path == "/client/$workspaceId" || path.startsWith("/client/$workspaceId/"))
    }.getOrDefault(false)

    private fun isSlackHost(host: String): Boolean {
        val value = host.lowercase()
        return value == "slack.com" || value.endsWith(".slack.com")
    }

    private fun safeLocation(url: String): String = runCatching {
        val uri = URI(url)
        uri.scheme + "://" + uri.host + uri.path.orEmpty()
    }.getOrDefault("<unavailable>")

    private fun parseArgs(args: Array<String>): Options {
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        var workspaceId = DEFAULT_WORKSPACE_ID
        val dataDirectory = defaultDataDirectory()
        var profileDirectory = dataDirectory.resolve("slack-read-state-profile")
        var outputDirectory = dataDirectory.resolve("slack-read-state-evidence")
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--workspace-url" -> workspaceUrl = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-url")
                "--workspace-id" -> workspaceId = args.getOrNull(++index)
                    ?: error("Missing value for --workspace-id")
                "--profile-dir" -> profileDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --profile-dir"))
                "--output-dir" -> outputDirectory = Path.of(args.getOrNull(++index)
                    ?: error("Missing value for --output-dir"))
                else -> error("Unknown argument: $argument")
            }
            index++
        }
        return Options(
            workspaceUrl.trimEnd('/'),
            workspaceId,
            profileDirectory.toAbsolutePath().normalize(),
            outputDirectory.toAbsolutePath().normalize(),
            help,
        )
    }

    private fun defaultDataDirectory(): Path {
        val windows = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
        return if (windows != null) Path.of(windows).resolve("Sphinx")
        else Path.of(System.getProperty("user.home"), ".local", "share", "sphinx")
    }

    private data class Options(
        val workspaceUrl: String,
        val workspaceId: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val help: Boolean,
    )

    private const val CAPTURE_SCRIPT = """
        (options) => {
          const workspaceUrl = new URL(options.workspacePageUrl);
          const configuredUrl = new URL(options.configuredWorkspaceUrl);
          const workspaceHost = workspaceUrl.hostname.toLowerCase();
          const configuredWorkspaceHost = configuredUrl.hostname.toLowerCase();
          const isSlackHost = host =>
            host === 'slack.com' || host.endsWith('.slack.com');
          // Match the inventory's rendered-element test for DOM discovery.
          // A virtualized list item can have a real layout box while lying outside
          // the window viewport; use the stricter viewport test only for rows
          // that the operator can annotate on screen.
          const rendered = element => {
            const rect = element.getBoundingClientRect();
            const style = getComputedStyle(element);
            return rect.width > 0 && rect.height > 0 &&
              style.display !== 'none' && style.visibility !== 'hidden';
          };
          const visible = element => {
            if (!rendered(element)) return false;
            const rect = element.getBoundingClientRect();
            return rect.bottom > 0 && rect.top < window.innerHeight &&
              rect.right > 0 && rect.left < window.innerWidth;
          };
          const marker = [...document.querySelectorAll('[role="group"][aria-label="Threads"]')]
            .filter(visible);
          const listItemSelector = '[role="listitem"][data-qa="virtual-list-item"]';
          const replyComposerSelector =
            '[data-qa="reply_container"] [data-qa="message_input"][data-thread-ts]';
          const archiveIdentity = rawHref => {
            if (!rawHref || rawHref !== rawHref.trim()) return null;
            try {
              // Slack exposes both relative archive paths and absolute
              // app.slack.com links. Resolve both against the validated workspace.
              const url = new URL(rawHref, workspaceUrl);
              const host = url.hostname.toLowerCase();
              const sameWorkspaceHost = host === workspaceHost ||
                host === configuredWorkspaceHost || host === 'app.slack.com';
              if (url.protocol !== 'https:' || !isSlackHost(host) || !sameWorkspaceHost ||
                  url.username || url.password || (url.port && url.port !== '443')) return null;
              const match = url.pathname.match(
                new RegExp('^/archives/([CDG][A-Z0-9]{4,30})/p([0-9]{11,20})$')
              );
              if (!match) return null;
              return { conversationId: match[1], timestamp: match[2] };
            } catch (_) {
              return null;
            }
          };
          const hasThreadsRootHeading = row => {
            // A Threads root is a dedicated heading row: its archive permalink and
            // data-channel-id identify the same conversation. Ordinary channel
            // message rows and per-message thread-pane rows are never headings.
            if (row.querySelector('[data-qa="message_container"]') ||
                row.querySelector(replyComposerSelector)) return false;
            const channelIds = [...row.querySelectorAll('[data-channel-id]')]
              .map(node => node.getAttribute('data-channel-id'))
              .filter(Boolean);
            const archiveLinks = [...row.querySelectorAll('a[href]')];
            return archiveLinks.some(link => {
              const identity = archiveIdentity(link.getAttribute('href') || '');
              return identity !== null && channelIds.includes(identity.conversationId);
            });
          };
          const allLists = [...document.querySelectorAll('[role="list"]')];
          const renderedLists = allLists.filter(rendered);
          const visibleLists = allLists.filter(visible);
          const listDetails = renderedLists.map(list => {
            const allRows = [...list.querySelectorAll(listItemSelector)];
            const renderedRows = allRows.filter(rendered);
            const visibleRows = renderedRows.filter(visible);
            const renderedRootRows = renderedRows.filter(hasThreadsRootHeading);
            const visibleRootRows = visibleRows.filter(hasThreadsRootHeading);
            const archiveLinkRows = renderedRows.filter(row =>
              [...row.querySelectorAll('a[href]')].some(link =>
                archiveIdentity(link.getAttribute('href') || '') !== null
              )
            );
            return { list, renderedRows, visibleRows, renderedRootRows, visibleRootRows, archiveLinkRows };
          });
          // Identify the correct virtualized Threads list from all rendered
          // rows, not just rows currently intersecting the browser viewport.
          // Only visible rows are emitted for operator annotation below.
          const lists = listDetails.filter(detail => detail.renderedRootRows.length > 0);
          // Keep the READ/UNREAD evidence aligned with the production Threads
          // reader. Inspect the same privacy-safe marker sources, but export only
          // booleans and row indexes - never class names, labels or message text.
          const unreadPattern =
            /(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/;
          const isUnreadMarker = element => {
            for (let current = element, depth = 0;
                 current && depth < 5;
                 current = current.parentElement, depth += 1) {
              const marker = [
                current.getAttribute('aria-label') || '',
                current.getAttribute('data-qa') || '',
                current.getAttribute('data-testid') || '',
                typeof current.className === 'string' ? current.className : ''
              ].join(' ').toLowerCase();
              if (unreadPattern.test(marker)) return true;
            }
            return false;
          };
          const isBefore = (left, right) =>
            Boolean(left.compareDocumentPosition(right) & Node.DOCUMENT_POSITION_FOLLOWING);
          const unreadMarkerRowIndexes = new Set();
          let explicitUnreadMarkerInSelectedList = false;
          if (lists.length === 1 && lists[0].renderedRows.length > 0) {
            const selectedRows = lists[0].renderedRows;
            const first = selectedRows[0];
            const last = selectedRows[selectedRows.length - 1];
            const markers = [...document.querySelectorAll('body *')]
              .filter(element => rendered(element) && isUnreadMarker(element));
            for (const marker of markers) {
              const containingRow = selectedRows.findIndex(
                row => row === marker || row.contains(marker)
              );
              if (containingRow >= 0) {
                explicitUnreadMarkerInSelectedList = true;
                unreadMarkerRowIndexes.add(containingRow);
                continue;
              }
              // Match the production reader's document-order boundary: markers
              // between the first and last list rows belong to the first row after it.
              if (!isBefore(first, marker) || !isBefore(marker, last)) continue;
              explicitUnreadMarkerInSelectedList = true;
              const followingRow = selectedRows.findIndex(row => isBefore(marker, row));
              if (followingRow >= 0) unreadMarkerRowIndexes.add(followingRow);
            }
          }
          const renderedListItemCount = listDetails.reduce(
            (total, detail) => total + detail.renderedRows.length, 0
          );
          const visibleListItemCount = listDetails.reduce(
            (total, detail) => total + detail.visibleRows.length, 0
          );
          const rootHeadingCandidateCount = listDetails.reduce(
            (total, detail) => total + detail.renderedRootRows.length, 0
          );
          const visibleRootHeadingCandidateCount = listDetails.reduce(
            (total, detail) => total + detail.visibleRootRows.length, 0
          );
          const archiveLinkRowCount = listDetails.reduce(
            (total, detail) => total + detail.archiveLinkRows.length, 0
          );
          const hash = value => {
            let result = 2166136261;
            for (let i = 0; i < value.length; i++) {
              result ^= value.charCodeAt(i);
              result = Math.imul(result, 16777619);
            }
            return (result >>> 0).toString(16).padStart(8, '0');
          };
          const classifyLabel = value => {
            const normalized = (value || '').toLowerCase();
            if (/(^|\W)unread(\W|$)/.test(normalized)) return 'contains-unread';
            if (/(^|\W)read(\W|$)/.test(normalized)) return 'contains-read';
            return 'other-or-absent';
          };
          // Match the strict structural-token allowlist used by the general UI
          // inventory. A syntactically valid data-qa/test-id value is not
          // necessarily structural and may encode a user- or message-derived name.
          const structuralWords = new Set([
            'workspace','sidebar','channel','conversation','message','thread','search',
            'notification','list','item','button','input','composer','header','panel',
            'dialog','modal','toolbar','menu','nav','content','scroll','container',
            'member','user','mention','attachment','reaction','unread','history',
            'row','section','tab','link','icon','avatar','virtual','view','listbox',
            'badge','pane','root','reply','replies','group','direct','dm','field',
            'sender','author','name','timestamp','date','time','permalink',
            'file','emoji','broadcast','count','download','metadata','send','submit'
          ]);
          const safeStructuralToken = value => {
            if (!value || value.length > 64 || !/^[A-Za-z][A-Za-z0-9_-]*$/.test(value)) return null;
            const parts = value.toLowerCase().split(/[-_]/);
            return parts.length <= 5 && parts.every(part => structuralWords.has(part))
              ? value
              : null;
          };
          const safeRoles = new Set([
            'alert','alertdialog','application','article','banner','button','cell','checkbox',
            'columnheader','combobox','complementary','contentinfo','definition','dialog',
            'directory','document','feed','figure','form','grid','gridcell','group','heading',
            'img','link','list','listbox','listitem','log','main','marquee','math','menu',
            'menubar','menuitem','menuitemcheckbox','menuitemradio','navigation','none','note',
            'option','presentation','progressbar','radio','radiogroup','region','row','rowgroup',
            'rowheader','scrollbar','search','searchbox','separator','slider','spinbutton','status',
            'switch','tab','table','tablist','tabpanel','term','textbox','timer','toolbar','tooltip',
            'tree','treegrid','treeitem'
          ]);
          const allowedAttributeName = name =>
            name.length <= 64 &&
            /^(?:id|href|datetime|role|type|tabindex|contenteditable|data-[a-z0-9_-]+|aria-[a-z0-9_-]+)$/.test(name);
          const cleanText = element => (element?.innerText ?? element?.textContent ?? '')
            .replace(/\u00a0/g, ' ')
            .replace(/[ \t]+\n/g, '\n')
            .replace(/\n{3,}/g, '\n\n')
            .trim();
          const safeMessageLink = link => {
            const rawHref = link.getAttribute('href');
            if (!rawHref) return null;
            try {
              const url = new URL(rawHref, workspaceUrl);
              if (!['https:', 'http:', 'mailto:'].includes(url.protocol)) return null;
              return { text: cleanText(link), url: url.href };
            } catch (_) {
              return null;
            }
          };
          const extractMessage = container => {
            const senderNode = container.querySelector(
              '[data-qa="message_sender_name"], [data-qa="message_sender"]'
            );
            const contentNode = container.querySelector('[data-qa="message_content"]');
            const timestampNode = container.querySelector(
              '[data-qa*="timestamp"], time[datetime], time, [data-ts]'
            );
            const messageChromeSelector = [
              '[data-qa="message_sender"]',
              '[data-qa="message_sender_name"]',
              '[data-qa*="timestamp" i]',
              'time',
              'a[data-ts]',
              '[data-qa="file_name"]',
              '[data-qa*="reaction" i]',
              '[data-testid*="reaction" i]',
              'button[aria-label*="reaction" i]'
            ].join(', ');
            const bodyNode = contentNode?.cloneNode(true) || null;
            if (bodyNode) {
              bodyNode.querySelectorAll(messageChromeSelector).forEach(node => node.remove());
              if (bodyNode.matches(messageChromeSelector)) bodyNode.remove();
            }
            const links = [...(contentNode || container).querySelectorAll('a[href]')]
              .filter(link => !link.matches('a[data-ts]'))
              .filter(link => !link.closest(
                '[data-qa*="reaction" i], [data-testid*="reaction" i], button[aria-label*="reaction" i]'
              ))
              .map(safeMessageLink)
              .filter(link => link && (link.text || !link.url.includes('/files-pri/')));
            const attachmentNames = [...container.querySelectorAll(
              '[data-qa="file_name"], [data-qa*="attachment_name"], [data-qa*="file_name"]'
            )].map(cleanText).filter(Boolean);
            const images = [...container.querySelectorAll('img[alt], img[title]')]
              .map(image => ({
                alt: image.getAttribute('alt') || null,
                title: image.getAttribute('title') || null
              }))
              .filter(image => image.alt || image.title);
            const reactionNodes = [...container.querySelectorAll(
              '[data-qa*="reaction" i], [data-testid*="reaction" i], button[aria-label*="reaction" i]'
            )];
            const reactions = reactionNodes.map(node => ({
              text: cleanText(node),
              label: node.getAttribute('aria-label'),
              title: node.getAttribute('title')
            })).filter(reaction => reaction.text || reaction.label || reaction.title);
            return {
              timestamp: container.getAttribute('data-msg-ts'),
              channelId: container.getAttribute('data-msg-channel-id'),
              timestampText: cleanText(timestampNode) || null,
              timestampDateTime: timestampNode?.getAttribute('datetime') || null,
              sender: cleanText(senderNode) || senderNode?.getAttribute('data-message-sender') || null,
              text: cleanText(bodyNode),
              links,
              attachmentNames: [...new Set(attachmentNames)],
              images,
              reactions
            };
          };
          const rows = lists.length === 1
            ? lists[0].visibleRows.map((row, index) => {
                const nodes = [row, ...row.querySelectorAll('*')].filter(visible).slice(0, 100);
                const structuralNodes = nodes.map(node => {
                  const attrs = [...node.attributes]
                    .map(attribute => attribute.name.toLowerCase())
                    .filter(allowedAttributeName)
                    .sort();
                  const dataQa = safeStructuralToken(node.getAttribute('data-qa'));
                  const dataTestId = safeStructuralToken(node.getAttribute('data-testid'));
                  const classNames = typeof node.className === 'string'
                    ? node.className.split(/\s+/).map(safeStructuralToken).filter(Boolean).slice(0, 8)
                    : [];
                  const rawRole = (node.getAttribute('role') || '').toLowerCase();
                  const role = safeRoles.has(rawRole) ? rawRole : null;
                  const style = getComputedStyle(node);
                  return {
                    tag: node.tagName.toLowerCase(),
                    role,
                    dataQa,
                    dataTestId,
                    attributeNames: attrs,
                    ariaSelected: ['true', 'false'].includes(node.getAttribute('aria-selected'))
                      ? node.getAttribute('aria-selected') : null,
                    ariaCurrent: ['true', 'false', 'page', 'step', 'location', 'date', 'time']
                      .includes(node.getAttribute('aria-current'))
                      ? node.getAttribute('aria-current') : null,
                    ariaPressed: ['true', 'false'].includes(node.getAttribute('aria-pressed'))
                      ? node.getAttribute('aria-pressed') : null,
                    ariaLabelKind: classifyLabel(node.getAttribute('aria-label')),
                    classFingerprints: classNames.map(hash).sort(),
                    fontWeight: style.fontWeight,
                    color: style.color,
                    backgroundColor: style.backgroundColor
                  };
                });
                const renderedRowIndex = lists[0].renderedRows.indexOf(row);
                const threadRootHeading = hasThreadsRootHeading(row);
                const messages = [...row.querySelectorAll('[data-qa="message_container"]')]
                  .filter(rendered).map(extractMessage);
                const rootLink = threadRootHeading
                  ? [...row.querySelectorAll('a[href]')].find(link =>
                      archiveIdentity(link.getAttribute('href') || '') !== null)
                  : null;
                return {
                  visibleIndex: index + 1,
                  threadRootHeading,
                  rootHeadingText: threadRootHeading ? cleanText(row) : null,
                  rootPermalink: rootLink?.href || null,
                  unreadMarkerDetected: unreadMarkerRowIndexes.has(renderedRowIndex),
                  messageContainerCount: messages.length,
                  archiveLinkCount: row.querySelectorAll('a[href*="/archives/"]').length,
                  messages,
                  structuralNodes
                };
              })
            : [];
          const threads = [];
          let currentThread = null;
          for (const row of rows) {
            if (row.threadRootHeading) {
              currentThread = {
                rootVisibleRowIndex: row.visibleIndex,
                headingText: row.rootHeadingText,
                rootPermalink: row.rootPermalink,
                unreadMarkerDetected: Boolean(row.unreadMarkerDetected),
                messages: []
              };
              threads.push(currentThread);
            } else if (currentThread) {
              currentThread.unreadMarkerDetected =
                currentThread.unreadMarkerDetected || Boolean(row.unreadMarkerDetected);
              currentThread.messages.push(...row.messages.map(message => ({
                ...message,
                visibleRowIndex: row.visibleIndex
              })));
            }
          }
          const structuralRows = rows.map(({messages, rootHeadingText, rootPermalink, ...row}) => ({
            ...row,
            messageCount: messages.length
          }));
          const visibleMessageCount = threads.reduce(
            (total, thread) => total + thread.messages.length, 0
          );
          return JSON.stringify({
            threadsMarkerCount: marker.length,
            candidateListCount: lists.length,
            rows: structuralRows,
            threads,
            diagnostics: {
              totalListCount: allLists.length,
              renderedListCount: renderedLists.length,
              visibleListCount: visibleLists.length,
              renderedListItemCount,
              visibleListItemCount,
              rootHeadingCandidateCount,
              visibleRootHeadingCandidateCount,
              archiveLinkRowCount,
              unreadMarkerRowCount: unreadMarkerRowIndexes.size,
              explicitUnreadMarkerInSelectedList,
              visibleThreadCount: threads.length,
              visibleMessageCount
            }
          });
        }
    """
}
