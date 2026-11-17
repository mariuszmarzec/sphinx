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
                if (!isAllowedWorkspacePage(page.url(), options.workspaceId)) {
                    throw IllegalStateException("The browser is not on the expected Sphinx Lab workspace. Open the workspace and try again.")
                }
                if (!confirm("The workspace is loaded. Inspect its current visible UI", "CAPTURE")) {
                    println("Capture cancelled.")
                    return
                }

                val initialSnapshot = SlackUiInventorySnapshot.capture(page, options.workspaceId)
                val currentPath = safePath(page.url())
                saveSnapshot(
                    options,
                    records,
                    kind = "workspace-shell",
                    routePath = currentPath,
                    snapshot = initialSnapshot,
                )
                warnings += "Notification items were not opened because opening them may change notification read state."
                if (!options.preview) {
                    captureOptionalPanel(
                        page, options.workspaceId, "search-panel",
                        { label -> label.contains("search", ignoreCase = true) },
                        options, records, currentPath,
                    )
                }

                val routes = discoverRoutes(initialSnapshot, options.workspaceId)
                    .distinctBy { it.path }
                    .filter { it.path != currentPath }
                    .take(options.maxConversations)

                println("Discovered " + routes.size + " visible conversation links (" +
                    routes.count { it.unread } + " flagged unread).")
                if (options.preview) {
                    routes.forEach { route ->
                        val status = if (route.unread) "SKIP unread" else "candidate"
                        println("  " + status + "  " + route.kind + "  " + route.id)
                    }
                    writeManifest(
                        options, startedAt, records,
                        routes.map {
                            SkippedRoute(it.id, it.kind, if (it.unread) "unread-indicator-detected" else "preview-only")
                        },
                        warnings,
                        preview = true,
                    )
                    return
                }

                println()
                println("The collector will open visible channels/DMs that have no detected unread marker.")
                println("Opening a conversation can still trigger Slack's normal read-state behavior if the UI does not expose its unread marker.")
                println("Run this only in the disposable Sphinx Lab workspace. No message content will be exported.")
                if (!confirm("Continue with automatic navigation through discovered conversations", "NAVIGATE")) {
                    println("Conversation navigation cancelled. The workspace-shell snapshot is saved.")
                    writeManifest(
                        options, startedAt, records,
                        routes.map {
                            SkippedRoute(it.id, it.kind, if (it.unread) "unread-indicator-detected" else "navigation-not-approved")
                        },
                        warnings,
                    )
                    return
                }

                val pageUri = URI(page.url())
                val origin = pageUri.scheme + "://" + pageUri.authority
                routes.forEachIndexed { index, route ->
                    if (route.unread) {
                        skipped += SkippedRoute(route.id, route.kind, "unread-indicator-detected")
                        println("[" + (index + 1) + "/" + routes.size + "] skipped unread " + route.kind + " " + route.id)
                    } else {
                        try {
                            val target = origin + route.path
                            if (!isAllowedRoute(target, options.workspaceId)) {
                                skipped += SkippedRoute(route.id, route.kind, "route-failed-validation")
                                return@forEachIndexed
                            }
                            page.navigate(
                                target,
                                Page.NavigateOptions()
                                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                                    .setTimeout(45_000.0),
                            )
                            page.waitForTimeout(900.0)
                            val snapshot = SlackUiInventorySnapshot.capture(page, options.workspaceId)
                            saveSnapshot(options, records, route.kind, route.path, snapshot)
                            println("[" + (index + 1) + "/" + routes.size + "] captured " + route.kind + " " + route.id)

                            captureOptionalPanel(
                                page, options.workspaceId, "message-actions-menu",
                                { label ->
                                    label.contains("more actions", ignoreCase = true) ||
                                        label.contains("message actions", ignoreCase = true)
                                },
                                options, records, route.path,
                            )
                            captureOptionalPanel(
                                page, options.workspaceId, "thread-panel",
                                { label ->
                                    label.contains("reply in thread", ignoreCase = true) ||
                                        label.contains("open thread", ignoreCase = true) ||
                                        label.contains("view thread", ignoreCase = true) ||
                                        THREAD_REPLY_COUNT.matches(label.trim())
                                },
                                options, records, route.path,
                            )
                        } catch (_: Exception) {
                            skipped += SkippedRoute(route.id, route.kind, "navigation-or-capture-failed")
                            println("[" + (index + 1) + "/" + routes.size + "] skipped " + route.kind + " " + route.id +
                                " (navigation/capture failed)")
                        }
                    }
                }

                writeManifest(options, startedAt, records, skipped, warnings)
                println()
                println("Capture complete: " + records.size + " snapshots, " + skipped.size + " skipped.")
                println("Review the JSON files before sharing them: " + options.outputDirectory)
            } finally {
                context.close()
            }
        } finally {
            playwright.close()
        }
    }

    private fun captureOptionalPanel(
        page: Page,
        workspaceId: String,
        panelKind: String,
        matches: (String) -> Boolean,
        options: Options,
        records: MutableList<SnapshotRecord>,
        routePath: String,
    ) {
        val buttons = page.locator(
            "button[aria-label], [role='button'][aria-label]",
        )
        val count = minOf(buttons.count(), 120)
        for (index in 0 until count) {
            val button = buttons.nth(index)
            val label = button.getAttribute("aria-label") ?: continue
            if (!matches(label)) continue
            try {
                button.click(Locator.ClickOptions().setTimeout(1_500.0))
                page.waitForTimeout(250.0)
                val snapshot = SlackUiInventorySnapshot.capture(page, workspaceId)
                saveSnapshot(options, records, panelKind, routePath, snapshot)
                page.keyboard().press("Escape")
                page.waitForTimeout(100.0)
            } catch (_: Exception) {
                runCatching { page.keyboard().press("Escape") }
            }
            return
        }
    }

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
        require(uri.rawQuery == null && uri.rawFragment == null) {
            "Workspace URL must not contain a query string or fragment."
        }
    }

    private fun isAllowedRoute(url: String, workspaceId: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" &&
            isSlackHost(uri.host.orEmpty()) &&
            uri.path.startsWith("/client/" + workspaceId + "/") &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }.getOrDefault(false)

    private fun isAllowedWorkspacePage(url: String, workspaceId: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" &&
            isSlackHost(uri.host.orEmpty()) &&
            uri.path.startsWith("/client/" + workspaceId + "/")
    }.getOrDefault(false)

    private fun isSlackHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "slack.com" || normalized.endsWith(".slack.com")
    }

    private fun safePath(url: String): String = runCatching { URI(url).path.orEmpty() }.getOrDefault("")

    private fun safeFilePart(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)

    private fun confirm(prompt: String, expected: String): Boolean {
        print(prompt + " (type " + expected + "): ")
        return readLine()?.trim() == expected
    }

    private fun parseArgs(args: Array<String>): Options {
        var workspaceUrl = DEFAULT_WORKSPACE_URL
        var workspaceId = DEFAULT_WORKSPACE_ID
        var dataDirectory = defaultDataDirectory()
        var profileDirectory = dataDirectory.resolve("slack-ui-inventory-profile")
        var outputDirectory = dataDirectory.resolve("slack-ui-inventory")
        var maxConversations = 40
        var preview = false
        var help = false
        var index = 0
        while (index < args.size) {
            when (val argument = args[index]) {
                "--help", "-h" -> help = true
                "--preview" -> preview = true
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
            preview,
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
                [-PslackInventoryPreview=true]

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
        val preview: Boolean,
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
    private val THREAD_REPLY_COUNT = Regex("^[0-9]+ replies?$", RegexOption.IGNORE_CASE)
}
