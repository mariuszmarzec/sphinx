package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Read-only structural inventory of the visible Slack web application.
 *
 * The collector deliberately does not export element text, form values, message
 * bodies, user-facing names, cookies, browser storage, network traffic or auth
 * material. It uses the visible UI only and requires a human to sign in.
 * It never clicks, hovers, opens conversations/notifications or scrolls history.
 */
object SlackUiInventoryCapture {
    private const val DEFAULT_WORKSPACE_URL = "https://sphinx-lab.slack.com"
    private const val DEFAULT_WORKSPACE_ID = "T0CJ373PAR1"
    private val json = Json { prettyPrint = true }

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        if (options.help) {
            printUsage()
            return
        }
        run(options)
    }

    private fun run(options: Options) {
        validateOptions(options)
        Files.createDirectories(options.profileDirectory)
        Files.createDirectories(options.outputDirectory)

        println("Sphinx Slack UI inventory")
        println("Workspace: " + options.workspaceUrl + " (" + options.workspaceId + ")")
        println("Dedicated browser profile: " + options.profileDirectory)
        println("Output directory: " + options.outputDirectory)
        println()
        println("Do not share passwords, one-time codes, browser profiles, cookies or tokens.")

        val startedAt = Instant.now()
        val records = mutableListOf<SnapshotRecord>()
        val skipped = mutableListOf<SkippedRoute>()
        val warnings = mutableListOf<String>()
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
                    options.workspaceUrl,
                    Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                        .setTimeout(90_000.0),
                )
                page.waitForTimeout(2_000.0)

                println("A dedicated Chromium window is open. Complete Slack/Google sign-in there if needed.")
                println("The tool will not ask you to enter passwords or one-time codes in the terminal.")
                if (!confirm("After sign-in, when the target Sphinx Lab workspace is visible", "READY")) {
                    println("Capture cancelled.")
                    return
                }
                normalizeWorkspacePage(page, options)
                if (!isAllowedWorkspacePage(page.url(), options.workspaceId)) {
                    throw IllegalStateException(
                        "The browser is not on the expected Sphinx Lab workspace. " +
                            "Current page: " + safeLocation(page.url()) + ". " +
                            "Open the Sphinx Lab workspace and type READY again."
                    )
                }
                println("For thread-reply evidence, manually open the global Threads view and leave the target test thread's reply composer visible and empty.")
                println("Do not type a draft, click Send, open a message action, or scroll history.")
                if (!confirm("When the exact target view is visible and unchanged", "CAPTURE")) {
                    println("Capture cancelled.")
                    return
                }

                val initialSnapshot = SlackUiInventorySnapshot.capture(page, options.workspaceId)
                val currentPath = safePath(page.url(), options.workspaceId)
                saveSnapshot(
                    options,
                    records,
                    kind = "workspace-shell",
                    routePath = currentPath,
                    snapshot = initialSnapshot,
                )
                warnings += "Notification items were not opened because opening them may change notification read state."

                val routes = discoverRoutes(initialSnapshot, options.workspaceId)
                    .distinctBy { it.path }
                    .filter { it.path != currentPath }
                    .take(options.maxConversations)
                val sidebarItemCount = page.locator("[data-qa='channel-sidebar-channel']").count()

                println(
                    "Discovered " + routes.size + " visible conversation links and " +
                        sidebarItemCount + " sidebar conversation items."
                )
                routes.forEach { route ->
                    val reason = if (route.unread) "unread-indicator-detected" else "passive-capture-only"
                    skipped += SkippedRoute(route.id, route.kind, reason)
                    println("  SKIP " + reason + "  " + route.kind + "  " + route.id)
                }
                if (sidebarItemCount > 0) {
                    warnings += sidebarItemCount.toString() +
                        " sidebar conversation items were observed but never opened by the passive collector."
                }
                warnings += "Only the manually selected visible Slack view was captured; no conversation was opened or scrolled."
                writeManifest(
                    options, startedAt, records, skipped, warnings,
                    preview = true,
                )
                println()
                println("Passive capture complete: " + records.size + " snapshots, " + skipped.size + " conversations skipped.")
                println("Review the JSON files before sharing them: " + options.outputDirectory)
                return
            } finally {
                context.close()
            }
        } finally {
            playwright.close()
        }
    }

    /**
     * Slack Lab currently renders sidebar conversation rows as non-anchor
     * elements. Any unread marker or generic badge in the row/subtree is treated
     * conservatively as unread, because the badge's meaning is not exported.
     */
    private fun hasUnreadOrBadgeMarker(item: Locator): Boolean = runCatching {
        item.evaluate(
            """
            element => {
              const candidates = [element, ...element.querySelectorAll('*')];
              for (let parent = element.parentElement, depth = 0;
                   parent && depth < 4; parent = parent.parentElement, depth += 1) {
                candidates.push(parent);
              }
              return candidates.some(node => {
                const marker = [
                  node.getAttribute('aria-label') || '',
                  node.getAttribute('data-qa') || '',
                  node.getAttribute('data-testid') || '',
                  typeof node.className === 'string' ? node.className : ''
                ].join(' ').toLowerCase();
                return /(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/.test(marker);
              }) || Boolean(element.querySelector('[data-qa="badge"]'));
            }
            """.trimIndent(),
        ) as? Boolean ?: true
    }.getOrDefault(true)

    internal fun isConversationRoute(url: String, workspaceId: String): Boolean =
        currentConversationRoute(url, workspaceId) != null

    private fun currentConversationRoute(url: String, workspaceId: String): RouteCandidate? = runCatching {
        val uri = URI(url)
        if (uri.scheme != "https" || !isSlackHost(uri.host.orEmpty()) ||
            uri.userInfo != null || (uri.port != -1 && uri.port != 443)
        ) return null
        val match = Regex(
            "^/client/" + Regex.escape(workspaceId) + "/([CDG][A-Z0-9]{4,30})(?:/.*)?$",
        ).matchEntire(uri.path.orEmpty()) ?: return null
        val id = match.groupValues[1]
        val path = "/client/" + workspaceId + "/" + id
        val kind = when (id.first()) {
            'C' -> "channel"
            'G' -> "group-dm"
            else -> "direct-message"
        }
        RouteCandidate(path, id, kind, unread = false)
    }.getOrNull()

    private fun discoverRoutes(snapshot: JsonObject, workspaceId: String): List<RouteCandidate> {
        val links = snapshot["conversationLinks"] as? JsonArray ?: return emptyList()
        return links.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val path = item["path"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val id = item["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val kind = item["kind"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val unread = item["unreadDetected"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            if (!path.startsWith("/client/" + workspaceId + "/")) return@mapNotNull null
            if (!id.matches(CONVERSATION_ID)) return@mapNotNull null
            RouteCandidate(path, id, kind, unread)
        }
    }

    private fun saveSnapshot(
        options: Options,
        records: MutableList<SnapshotRecord>,
        kind: String,
        routePath: String,
        snapshot: JsonObject,
    ) {
        val sequence = records.size + 1
        val routeId = ROUTE_ID.find(routePath)?.groupValues?.getOrNull(1) ?: "workspace"
        val fileName = "%03d-%s-%s.json".format(sequence, safeFilePart(kind), safeFilePart(routeId))
        Files.writeString(options.outputDirectory.resolve(fileName), json.encodeToString(snapshot))
        val nodeCount = (snapshot["nodes"] as? JsonArray)?.size ?: 0
        records += SnapshotRecord(fileName, kind, routePath, nodeCount, Instant.now().toString())
    }

    private fun writeManifest(
        options: Options,
        startedAt: Instant,
        records: List<SnapshotRecord>,
        skipped: List<SkippedRoute>,
        warnings: List<String>,
        preview: Boolean = false,
    ) {
        val manifest = buildJsonObject {
            put("schemaVersion", 1)
            put("snapshotSchemaVersion", 7)
            put("captureStartedAt", startedAt.toString())
            put("manifestCreatedAt", Instant.now().toString())
            put("workspaceId", options.workspaceId)
            put("workspaceUrl", options.workspaceUrl)
            put("previewOnly", preview)
            put("captureMode", "visible-ui-structural-metadata-only")
            put("messageTextExported", false)
            put("formValuesExported", false)
            put("cookiesOrBrowserStorageExported", false)
            put("networkRequestsUsed", false)
            put("mutatingMessageActionsUsed", false)
            put("maxConversationRoutes", options.maxConversations)
            put("boundedHistoryScrollEnabled", false)
            put("maxHistoryScrollStepsPerConversation", 2)
            put("snapshots", buildJsonArray {
                records.forEach { record ->
                    add(buildJsonObject {
                        put("file", record.fileName)
                        put("viewKind", record.kind)
                        put("routePath", record.routePath)
                        put("visibleNodeCount", record.nodeCount)
                        put("capturedAt", record.capturedAt)
                    })
                }
            })
            put("skippedRoutes", buildJsonArray {
                skipped.forEach { item ->
                    add(buildJsonObject {
                        put("conversationId", item.id)
                        put("kind", item.kind)
                        put("reason", item.reason)
                    })
                }
            })
            put("warnings", buildJsonArray {
                warnings.forEach { add(JsonPrimitive(it)) }
            })
        }
        Files.writeString(options.outputDirectory.resolve("manifest.json"), json.encodeToString(manifest))
    }

    private fun validateOptions(options: Options) {
        require(options.workspaceId.matches(WORKSPACE_ID)) {
            "workspace ID must look like a Slack workspace ID (T...)."
        }
        require(options.maxConversations in 1..80) { "--max-conversations must be between 1 and 80." }
        val uri = URI(options.workspaceUrl)
        require(uri.scheme == "https" && isSlackHost(uri.host.orEmpty())) {
            "--workspace-url must be an HTTPS Slack workspace URL."
        }
        require(uri.userInfo == null && (uri.port == -1 || uri.port == 443)) {
            "Workspace URL must not include user information or a non-standard port."
        }
        require(uri.rawQuery == null && uri.rawFragment == null) {
            "Workspace URL must not contain a query string or fragment."
        }
        val workspacePath = uri.path.orEmpty().trimEnd('/')
        require(workspacePath.isEmpty() || workspacePath == "/client/" + options.workspaceId) {
            "Workspace URL must point to the workspace home, not a conversation. Open the desired Slack view manually after the browser starts."
        }
    }

    private fun isAllowedRoute(url: String, workspaceId: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" &&
            isSlackHost(uri.host.orEmpty()) &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443) &&
            Regex("^/client/" + Regex.escape(workspaceId) + "/[CDG][A-Z0-9]{4,30}$").matches(uri.path.orEmpty()) &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }.getOrDefault(false)

    private fun normalizeWorkspacePage(page: Page, options: Options) {
        val current = runCatching { URI(page.url()) }.getOrNull() ?: return
        val configuredHost = runCatching { URI(options.workspaceUrl).host }.getOrNull()
        val isConfiguredWorkspaceRoot = current.scheme == "https" &&
            current.host.equals(configuredHost, ignoreCase = true) &&
            current.userInfo == null &&
            (current.port == -1 || current.port == 443) &&
            current.path.orEmpty().trimEnd('/').isEmpty()

        // Slack's email magic-link flow can finish on the workspace's vanity
        // domain root. Move to Slack's canonical workspace route before capture.
        if (isConfiguredWorkspaceRoot) {
            page.navigate(
                "https://app.slack.com/client/" + options.workspaceId,
                Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                    .setTimeout(45_000.0),
            )
            page.waitForTimeout(1_500.0)
        }
    }

    internal fun isAllowedWorkspacePage(url: String, workspaceId: String): Boolean = runCatching {
        val uri = URI(url)
        val workspacePath = "/client/" + workspaceId
        val path = uri.path.orEmpty().trimEnd('/')
        uri.scheme == "https" &&
            isSlackHost(uri.host.orEmpty()) &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443) &&
            (path == workspacePath || path.startsWith(workspacePath + "/"))
    }.getOrDefault(false)

    private fun safeLocation(url: String): String = runCatching {
        val uri = URI(url)
        uri.scheme + "://" + uri.host + uri.path.orEmpty()
    }.getOrDefault("<unavailable>")

    private fun isSlackHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "slack.com" || normalized.endsWith(".slack.com")
    }

    private fun safePath(url: String, workspaceId: String): String = runCatching {
        val path = URI(url).path.orEmpty()
        val match = Regex("^/client/(T[A-Z0-9]{6,20})(?:/([CDG][A-Z0-9]{4,30}))?").find(path)
        require(match?.groupValues?.get(1) == workspaceId) { "Unexpected Slack workspace route" }
        val conversationId = match.groupValues.getOrNull(2).orEmpty()
        if (conversationId.isBlank()) "/client/" + workspaceId else "/client/" + workspaceId + "/" + conversationId
    }.getOrDefault("/client/" + workspaceId)

    private fun safeFilePart(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)

    private fun confirm(prompt: String, expected: String): Boolean {
        print(prompt + " (type " + expected + "): ")
        return readlnOrNull()?.trim() == expected
    }

    private fun parseArgs(args: Array<String>): Options {
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        var workspaceId = DEFAULT_WORKSPACE_ID
        var dataDirectory = defaultDataDirectory()
        var profileDirectory = dataDirectory.resolve("slack-ui-inventory-profile")
        var outputDirectory = dataDirectory.resolve("slack-ui-inventory")
        var maxConversations = 40
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--workspace-url" -> workspaceUrl = args.getOrNull(++index) ?: error("Missing value for --workspace-url")
                "--workspace-id" -> workspaceId = args.getOrNull(++index) ?: error("Missing value for --workspace-id")
                "--profile-dir" -> profileDirectory = Path.of(args.getOrNull(++index) ?: error("Missing value for --profile-dir"))
                "--output-dir" -> outputDirectory = Path.of(args.getOrNull(++index) ?: error("Missing value for --output-dir"))
                "--max-conversations" -> maxConversations = args.getOrNull(++index)?.toIntOrNull()
                    ?: error("--max-conversations requires an integer")
                else -> error("Unknown argument: " + argument)
            }
            index++
        }
        return Options(
            workspaceUrl.trimEnd('/'),
            workspaceId,
            profileDirectory.toAbsolutePath().normalize(),
            outputDirectory.toAbsolutePath().normalize(),
            maxConversations,
            help,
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
              gradle :connectors:slack:captureSlackUiInventory
                [-PslackWorkspaceUrl=https://sphinx-lab.slack.com]
                [-PslackWorkspaceId=T0CJ373PAR1]
                [-PslackInventoryOutput=/path/to/output]
                [-PslackInventoryProfile=/path/to/dedicated-profile]
                [-PslackInventoryMaxConversations=40]

            Passive capture is always used. Open the target Slack view manually before CAPTURE;
            this utility does not click conversation rows or scroll message history.
            The operator signs in interactively in a dedicated headed Chromium profile.
            Capture stores structural DOM/accessibility metadata only. Message text,
            user names, form values, cookies and browser storage are not exported.
            """.trimIndent(),
        )
    }

    private data class Options(
        val workspaceUrl: String,
        val workspaceId: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val maxConversations: Int,
        val help: Boolean,
    )

    private data class RouteCandidate(
        val path: String,
        val id: String,
        val kind: String,
        val unread: Boolean,
    )

    private data class SnapshotRecord(
        val fileName: String,
        val kind: String,
        val routePath: String,
        val nodeCount: Int,
        val capturedAt: String,
    )

    private data class SkippedRoute(val id: String, val kind: String, val reason: String)

    private val WORKSPACE_ID = Regex("^T[A-Z0-9]{6,20}$")
    private val CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val ROUTE_ID = Regex("/client/T[A-Z0-9]+/([CDG][A-Z0-9]+)")
}
