package dev.mariusz.sphinx.recorder

import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.Tracing
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Configuration for a provider-neutral, authenticated workspace capture.
 *
 * [profileDirectory] is a dedicated persistent Chromium profile. It contains
 * authentication material and must never be copied into a repository or shared.
 * [outputDirectory] contains raw DOM and screenshots and should be treated as
 * sensitive workspace data.
 */
private fun resolveRecorderDirectory(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    require(!Files.isSymbolicLink(absolute)) {
        "Recorder profile/output directory must not itself be a symbolic link: $absolute"
    }

    val missingSegments = java.util.ArrayDeque<Path>()
    var existing = absolute
    while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
        val segment = existing.fileName
            ?: throw IllegalArgumentException("Recorder directory has no resolvable parent: $absolute")
        missingSegments.addFirst(segment)
        existing = existing.parent
            ?: throw IllegalArgumentException("Recorder directory has no existing ancestor: $absolute")
    }

    val realAncestor = existing.toRealPath()
    require(Files.isDirectory(realAncestor)) {
        "Recorder directory ancestor is not a directory: $realAncestor"
    }
    var resolved = realAncestor
    while (missingSegments.isNotEmpty()) {
        resolved = resolved.resolve(missingSegments.removeFirst())
    }
    return resolved.normalize()
}

private fun requireOutsideGitRepository(path: Path) {
    var current: Path? = path.toAbsolutePath().normalize()
    while (current != null) {
        require(!Files.exists(current.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            "Recorder profiles and raw captures must be stored outside Git repositories: $path"
        }
        current = current.parent
    }
}

data class BrowserWorkspaceRecorderConfig(
    val urlPolicy: WorkspaceUrlPolicy,
    val profileDirectory: Path,
    val outputDirectory: Path,
    /** Optional first workspace page; subsequent navigation is internal to the bounded crawler. */
    val initialUrl: String? = null,
    val headless: Boolean = false,
    val viewportWidth: Int = 1440,
    val viewportHeight: Int = 1000,
    val navigationTimeoutMillis: Double = 90_000.0,
) {
    fun validate() {
        require(viewportWidth in 640..3840) { "viewportWidth must be between 640 and 3840." }
        require(viewportHeight in 480..2160) { "viewportHeight must be between 480 and 2160." }
        require(navigationTimeoutMillis in 1_000.0..300_000.0) {
            "navigationTimeoutMillis must be between 1000 and 300000."
        }
        require(initialUrl == null || urlPolicy.isAllowedWorkspaceEntryUrl(initialUrl)) {
            "Initial recorder URL must exactly match a configured workspace entry path."
        }
        val profile = resolveRecorderDirectory(profileDirectory)
        val output = resolveRecorderDirectory(outputDirectory)
        requireOutsideGitRepository(profile)
        requireOutsideGitRepository(output)
        require(profile != output && !output.startsWith(profile) && !profile.startsWith(output)) {
            "Browser profile and capture output must be separate directories after resolving symlinks."
        }
    }
}

data class CapturedWorkspaceState(
    val label: String,
    val safeUrl: String,
    val capturedAt: String,
    val htmlFile: String,
    val screenshotFile: String,
    /** Privacy-safe structural index; unlike raw HTML it contains no rendered text or form values. */
    val structureFile: String? = null,
)

data class WorkspaceRecorderAction(
    val label: String,
    val beforeState: String,
    val afterState: String?,
    val completed: Boolean,
    val failureType: String?,
    /** Stable structural metadata only. Never store arbitrary rendered message text here. */
    val targetKind: String? = null,
    val targetTag: String? = null,
    val targetRole: String? = null,
    val targetDataQa: String? = null,
    val targetItemKey: String? = null,
    val targetHrefPath: String? = null,
)

/**
 * Authenticated persistent-browser recorder shared by browser-backed workspace
 * integrations. It captures rendered DOM/screenshot states and bounded action
 * metadata. Provider adapters own scope validation and provider-specific discovery.
 *
 * Playwright's Page stays private. Callers can request a bounded automatic crawl
 * but cannot obtain arbitrary browser access or navigation callbacks.
 */
class BrowserWorkspaceRecorder private constructor(
    private val playwright: Playwright,
    private val context: BrowserContext,
    private val page: Page,
    private val config: BrowserWorkspaceRecorderConfig,
) : AutoCloseable {
    private val startedAt = Instant.now()
    private val states = CopyOnWriteArrayList<CapturedWorkspaceState>()
    private val actions = CopyOnWriteArrayList<WorkspaceRecorderAction>()
    private val diagnostics = CopyOnWriteArrayList<String>()
    private val networkEvents = BoundedRecorderEventBuffer<NetworkEvent>(MAX_NETWORK_EVENTS)
    private var pendingManualAction: PendingManualAction? = null
    private var traceFileAvailable = false
    private var traceStopStatus = "pending"
    private var automaticViewGraph: WorkspaceAutoCrawlerGraph? = null
    private var automaticCrawlStatus = "not-started"
    private var automaticCrawlStartedAt: String? = null
    private var automaticCrawlFailureType: String? = null
    private var automaticCrawlProgress: WorkspaceAutoCrawlerProgress? = null
    private var automaticCrawlReport: WorkspaceAutoCrawlerReport? = null
    private var automaticCrawlOptions: WorkspaceAutoCrawlerOptions? = null
    private var closed = false

    /** Read-only page metadata; the raw Playwright Page is intentionally not exposed. */
    val currentUrl: String get() = page.url()
    val currentTitle: String get() = page.title()
    val hasPasswordField: Boolean get() = page.locator("input[type='password']").count() > 0

    /**
     * Waits for the authenticated single-page application to render usable controls.
     * A workspace URL alone is not enough: Slack can expose /client/<id> before its
     * sidebar and workspace controls have hydrated.
     *
     * @return the number of visible interactive controls found when the UI became ready.
     */
    fun waitForUiReady(
        minimumWaitMillis: Long = 5_000L,
        timeoutMillis: Long = 30_000L,
    ): Int {
        check(!closed) { "Recorder is already closed." }
        require(minimumWaitMillis in 0L..60_000L) { "minimumWaitMillis must be between 0 and 60000." }
        require(timeoutMillis in 1_000L..120_000L) { "timeoutMillis must be between 1000 and 120000." }

        if (minimumWaitMillis > 0) page.waitForTimeout(minimumWaitMillis.toDouble())
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            val visibleControls = (page.evaluate(
                """
                () => {
                  if (document.readyState === 'loading' || !document.body) return 0;
                  const selector = [
                    'a[href]', 'button', 'input:not([type="hidden"])', 'textarea', 'select',
                    '[role="button"]', '[role="link"]', '[role="tab"]', '[role="menuitem"]',
                    '[role="textbox"]', '[contenteditable="true"]',
                    '[tabindex]:not([tabindex="-1"])', '[data-qa]', '[data-testid]',
                    '[aria-haspopup]', '[aria-expanded]', '[onclick]'
                  ].join(',');
                  const visibleCount = Array.from(document.querySelectorAll(selector)).filter(el => {
                    const rect = el.getBoundingClientRect();
                    const style = getComputedStyle(el);
                    return rect.width > 0 && rect.height > 0 &&
                      style.display !== 'none' && style.visibility !== 'hidden' &&
                      style.pointerEvents !== 'none' && !el.closest('[aria-hidden="true"]');
                  }).length;
                  const textLength = (document.body.innerText || '').trim().length;
                  return visibleCount >= 5 && textLength >= 20 ? visibleCount : 0;
                }
                """.trimIndent(),
            ) as? Number)?.toInt() ?: 0
            if (visibleControls >= 5) return visibleControls
            page.waitForTimeout(500.0)
        }

        error(
            "The authenticated workspace URL loaded, but the application UI did not become ready " +
                "within ${timeoutMillis}ms (minimum visible controls: 5).",
        )
    }

    init {
        context.tracing().start(
            Tracing.StartOptions()
                .setScreenshots(true)
                .setSnapshots(true)
                .setSources(false),
        )
        page.onConsoleMessage { message ->
            if (message.type() == "error") diagnostics += "console-error"
        }
        page.onPageError { diagnostics += "page-error" }
        page.onRequest { request ->
            val safeOrigin = config.urlPolicy.safeOrigin(request.url())
            if (safeOrigin != null) {
                recordNetworkEvent(
                    NetworkEvent(
                        kind = "request",
                        method = safeMethod(request.method()),
                        safeOrigin = safeOrigin,
                        resourceType = safeResourceType(request.resourceType()),
                        status = null,
                    ),
                )
            }
        }
        page.onResponse { response ->
            val safeOrigin = config.urlPolicy.safeOrigin(response.url())
            if (safeOrigin != null) {
                recordNetworkEvent(
                    NetworkEvent(
                        kind = "response",
                        method = safeMethod(response.request().method()),
                        safeOrigin = safeOrigin,
                        resourceType = safeResourceType(response.request().resourceType()),
                        status = response.status(),
                    ),
                )
            }
        }
    }

    companion object {
        private const val MAX_NETWORK_EVENTS = 512
        val SAFE_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD")
        val SAFE_RESOURCE_TYPES = setOf(
            "document", "stylesheet", "image", "media", "font", "script", "texttrack",
            "xhr", "fetch", "eventsource", "websocket", "manifest", "other",
        )
        private val json = Json { prettyPrint = true }

        /**
         * Deliberately excludes rendered text, names, message bodies, form values,
         * aria-labels and query strings. It is suitable for indexing and selecting
         * sanitized mock fixtures without copying workspace content into the index.
         */
        private val STRUCTURAL_SNAPSHOT_SCRIPT = """
            (() => {
              const visible = (el) => {
                const r = el.getBoundingClientRect();
                const s = getComputedStyle(el);
                return r.width > 0 && r.height > 0 &&
                  s.display !== 'none' && s.visibility !== 'hidden' &&
                  s.pointerEvents !== 'none' && !el.closest('[aria-hidden="true"]');
              };
              const selector = [
                'a[href]', 'button', 'input:not([type="hidden"])', 'textarea', 'select',
                '[role="button"]', '[role="link"]', '[role="tab"]', '[role="menuitem"]',
                '[role="option"]', '[role="checkbox"]', '[role="radio"]', '[role="switch"]',
                '[role="textbox"]', '[role="treeitem"]', '[contenteditable="true"]',
                '[tabindex]:not([tabindex="-1"])'
              ].join(',');
              const controls = Array.from(document.querySelectorAll(selector))
                .filter(visible)
                .slice(0, 1200)
                .map((el) => {
                  const href = el.getAttribute('href');
                  let hrefPath = null;
                  if (href) {
                    try { hrefPath = new URL(href, location.href).pathname; } catch (_) {}
                  }
                  return {
                    tag: el.tagName.toLowerCase(),
                    role: el.getAttribute('role') || null,
                    dataQa: el.getAttribute('data-qa') || null,
                    itemKey: el.getAttribute('data-item-key') || null,
                    type: el.getAttribute('type') || null,
                    disabled: !!el.disabled || el.getAttribute('aria-disabled') === 'true',
                    checked: typeof el.checked === 'boolean' ? el.checked : null,
                    expanded: el.getAttribute('aria-expanded'),
                    selected: el.getAttribute('aria-selected'),
                    hrefPath
                  };
                });
              const dialogs = Array.from(document.querySelectorAll('[role="dialog"],[role="alertdialog"]'))
                .filter(visible)
                .map((el) => ({
                  role: el.getAttribute('role'),
                  dataQa: el.getAttribute('data-qa') || null,
                  modal: el.getAttribute('aria-modal') === 'true'
                }));
              const landmarks = Array.from(document.querySelectorAll('main,nav,header,aside,[role="main"],[role="navigation"],[role="complementary"]'))
                .filter(visible)
                .map((el) => ({
                  tag: el.tagName.toLowerCase(),
                  role: el.getAttribute('role') || null,
                  dataQa: el.getAttribute('data-qa') || null
                }));
              const count = (query) => document.querySelectorAll(query).length;
              return JSON.stringify({
                schemaVersion: 1,
                route: location.pathname,
                viewport: { width: window.innerWidth, height: window.innerHeight },
                controls,
                dialogs,
                landmarks,
                componentCounts: {
                  messageContainers: count('[data-qa="message_container"]'),
                  messageContent: count('[data-qa="message_content"]'),
                  channelSidebarItems: count('[data-qa="channel-sidebar-channel"]'),
                  virtualListItems: count('[data-qa="virtual-list-item"]'),
                  threadMarkers: count('[data-qa="threads"]'),
                  composers: count('[contenteditable="true"],[role="textbox"],textarea')
                }
              });
            })()
        """.trimIndent()

        fun open(config: BrowserWorkspaceRecorderConfig): BrowserWorkspaceRecorder {
            val resolvedConfig = config.copy(
                profileDirectory = resolveRecorderDirectory(config.profileDirectory),
                outputDirectory = resolveRecorderDirectory(config.outputDirectory),
            )
            resolvedConfig.validate()
            Files.createDirectories(resolvedConfig.profileDirectory)
            Files.createDirectories(resolvedConfig.outputDirectory)
            restrictDirectoryPermissions(resolvedConfig.profileDirectory)
            restrictDirectoryPermissions(resolvedConfig.outputDirectory)

            val playwright = Playwright.create()
            try {
                val context = playwright.chromium().launchPersistentContext(
                    resolvedConfig.profileDirectory,
                    BrowserType.LaunchPersistentContextOptions()
                        .setHeadless(config.headless)
                        .setViewportSize(config.viewportWidth, config.viewportHeight)
                        .setAcceptDownloads(false)
                        .setArgs(
                            listOf(
                                "--no-first-run",
                                "--disable-session-crashed-bubble",
                                "--disable-session-restore",
                            ),
                        ),
                )
                WorkspaceNavigationGuard(resolvedConfig.urlPolicy).install(context)
                val page = context.pages().firstOrNull() ?: context.newPage()
                page.setDefaultTimeout(8_000.0)
                resolvedConfig.initialUrl?.let { initialUrl ->
                    page.navigate(
                        initialUrl,
                        Page.NavigateOptions()
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                            .setTimeout(resolvedConfig.navigationTimeoutMillis),
                    )
                }
                return BrowserWorkspaceRecorder(playwright, context, page, resolvedConfig)
            } catch (failure: Throwable) {
                runCatching { playwright.close() }
                throw failure
            }
        }

        private fun restrictDirectoryPermissions(directory: Path) {
            runCatching {
                Files.setPosixFilePermissions(
                    directory,
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
            }
        }
    }

    /**
     * Captures the current rendered DOM and screenshot. The current page must be
     * inside the configured workspace scope. Query parameters and fragments are
     * excluded from manifest URLs, but raw HTML may contain workspace content.
     */
    fun captureCurrentState(label: String): CapturedWorkspaceState {
        check(!closed) { "Recorder is already closed." }
        require(config.urlPolicy.isAllowedWorkspaceUrl(page.url())) {
            "Current page is outside the configured workspace scope; refusing to capture it."
        }
        val safeLabel = safeFilePart(label)
        require(safeLabel.isNotBlank()) { "Capture label must contain letters or digits." }

        val sequence = states.size + 1
        val stem = "state-%03d-%s".format(sequence, safeLabel)
        val htmlName = "$stem.html"
        val screenshotName = "$stem.png"
        val structureName = "$stem.structure.json"
        val htmlPath = config.outputDirectory.resolve(htmlName)
        val screenshotPath = config.outputDirectory.resolve(screenshotName)
        val structurePath = config.outputDirectory.resolve(structureName)

        Files.writeString(htmlPath, page.content())
        val structuralSnapshot = page.evaluate(STRUCTURAL_SNAPSHOT_SCRIPT)?.toString() ?: "{}"
        Files.writeString(structurePath, structuralSnapshot)
        page.screenshot(
            Page.ScreenshotOptions()
                .setPath(screenshotPath)
                .setFullPage(true),
        )

        val captured = CapturedWorkspaceState(
            label = label,
            safeUrl = requireNotNull(config.urlPolicy.safeUrl(page.url())),
            capturedAt = Instant.now().toString(),
            htmlFile = htmlName,
            screenshotFile = screenshotName,
            structureFile = structureName,
        )
        states += captured
        writeManifest()
        return captured
    }

    /**
     * Starts a manually performed action only after the provider adapter marks it
     * READ_ONLY and confirms the current page belongs to its configured workspace.
     * The same checks are repeated by finishManualAction before after-state capture.
     */
    fun beginManualAction(
        adapter: WorkspaceRecorderAdapter,
        actionId: String,
        label: String = actionId,
    ): CapturedWorkspaceState {
        check(!closed) { "Recorder is already closed." }
        check(pendingManualAction == null) { "Finish the pending manual action first." }
        require(actionId.isNotBlank()) { "Action ID must not be blank." }
        require(label.isNotBlank()) { "Action label must not be blank." }
        WorkspaceRecorderActionGuard.requireReadOnly(adapter, actionId, page.url())
        val before = captureCurrentState("$label-before")
        pendingManualAction = PendingManualAction(adapter.providerId, actionId, label, before)
        return before
    }

    /** Revalidates provider, action classification and workspace before capturing the after-state. */
    fun finishManualAction(adapter: WorkspaceRecorderAdapter): WorkspaceRecorderAction {
        check(!closed) { "Recorder is already closed." }
        val pending = checkNotNull(pendingManualAction) {
            "No manual action is currently pending. Use begin <scenario-id> first."
        }
        require(adapter.providerId == pending.providerId) {
            "Pending action belongs to a different recorder provider."
        }
        return try {
            WorkspaceRecorderActionGuard.requireReadOnly(adapter, pending.actionId, page.url())
            val after = captureCurrentState(pending.label + "-after")
            WorkspaceRecorderAction(
                label = pending.label,
                beforeState = pending.beforeState.label,
                afterState = after.label,
                completed = true,
                failureType = null,
            ).also {
                actions += it
                pendingManualAction = null
                writeManifest()
            }
        } catch (failure: Throwable) {
            WorkspaceRecorderAction(
                label = pending.label,
                beforeState = pending.beforeState.label,
                afterState = null,
                completed = false,
                failureType = failure::class.simpleName ?: "UnknownFailure",
            ).also {
                actions += it
                pendingManualAction = null
                diagnostics += "manual-action-failed"
                writeManifest()
            }
            throw failure
        }
    }

    /**
     * Automatically explores the current authenticated workspace using the
     * provider adapter's workspace boundary. Only this method owns the Page;
     * callers receive a summary, never a Playwright Page reference.
     */
    fun automaticCrawl(
        adapter: WorkspaceRecorderAdapter,
        options: WorkspaceAutoCrawlerOptions = WorkspaceAutoCrawlerOptions(),
        onProgress: (WorkspaceAutoCrawlerProgress) -> Unit = {},
        onGraph: (WorkspaceAutoCrawlerGraph) -> Unit = {},
    ): WorkspaceAutoCrawlerReport {
        check(!closed) { "Recorder is already closed." }
        check(pendingManualAction == null) { "Finish the pending manual action before crawling." }
        require(adapter.isWorkspaceUrlAllowed(page.url())) {
            "The current page is outside the configured provider workspace."
        }
        automaticCrawlStatus = "running"
        automaticCrawlStartedAt = Instant.now().toString()
        automaticCrawlFailureType = null
        automaticCrawlProgress = null
        automaticCrawlReport = null
        automaticCrawlOptions = options
        writeManifest()

        return try {
            val report = WorkspaceAutoCrawler(
                page = page,
                adapter = adapter,
                captureState = ::captureCurrentState,
                recordAction = ::recordAutomaticAction,
                options = options,
                onProgress = { progress ->
                    automaticCrawlProgress = progress
                    // Persist the latest checkpoint, not only console output. A process
                    // interruption therefore leaves a recoverable RUNNING snapshot.
                    writeManifest()
                    onProgress(progress)
                },
                onGraph = { graph ->
                    // Keep the latest graph in memory; action persistence and progress
                    // checkpoints write it alongside the manifest without O(n²) rewrites.
                    automaticViewGraph = graph
                    onGraph(graph)
                },
            ).run()
            automaticCrawlReport = report
            automaticCrawlStatus = if (report.workspaceCoverageComplete) "completed" else "completed-incomplete"
            writeManifest()
            report
        } catch (failure: Throwable) {
            automaticCrawlStatus = "failed"
            automaticCrawlFailureType = failure::class.simpleName ?: "UnknownFailure"
            runCatching { writeManifest() }
            throw failure
        }
    }

    private fun recordAutomaticAction(action: WorkspaceRecorderAction) {
        actions += action
        writeManifest()
    }

    private fun recordNetworkEvent(event: NetworkEvent) {
        networkEvents.add(event)
    }

    private fun safeMethod(value: String): String =
        value.uppercase().takeIf { it in SAFE_HTTP_METHODS } ?: "OTHER"

    private fun safeResourceType(value: String): String =
        value.lowercase().takeIf { it in SAFE_RESOURCE_TYPES } ?: "other"

    private fun writeManifest() {
        val networkSnapshot = networkEvents.snapshot()
        val manifest = buildJsonObject {
            put("schemaVersion", 4)
            put("recorder", "sphinx-browser-workspace-recorder")
            put("captureStartedAt", startedAt.toString())
            put("manifestUpdatedAt", Instant.now().toString())
            put("allowedHosts", JsonArray(config.urlPolicy.allowedHosts.sorted().map { JsonPrimitive(it) }))
            put(
                "allowedPathPrefixes",
                JsonArray(config.urlPolicy.allowedPathPrefixes.sorted().map { JsonPrimitive(it) }),
            )
            put(
                "allowedAuthenticationHosts",
                JsonArray(config.urlPolicy.allowedAuthenticationHosts.sorted().map { JsonPrimitive(it) }),
            )
            put("profileDirectoryStored", false)
            put("cookiesOrStorageExported", false)
            put("manifestNetworkEventsIncludeHeaders", false)
            put("manifestNetworkEventsIncludeBodies", false)
            put("networkEventLimit", MAX_NETWORK_EVENTS)
            put("networkEventsTruncated", networkSnapshot.truncated)
            put("networkEventUrlsContainPathsOrQueries", false)
            put("traceMayContainSensitiveNetworkMetadata", true)
            put("rawDomContainsPotentiallySensitiveContent", true)
            put("structuralSnapshotsContainRenderedText", false)
            put("structuralSnapshotsContainFormValues", false)
            put("states", buildJsonArray {
                states.forEach { state ->
                    add(buildJsonObject {
                        put("label", state.label)
                        put("url", state.safeUrl)
                        put("capturedAt", state.capturedAt)
                        put("html", state.htmlFile)
                        put("screenshot", state.screenshotFile)
                        put("structure", state.structureFile)
                    })
                }
            })
            put("actions", buildJsonArray {
                actions.forEach { action ->
                    add(buildJsonObject {
                        put("label", action.label)
                        put("beforeState", action.beforeState)
                        put("afterState", action.afterState)
                        put("completed", action.completed)
                        put("failureType", action.failureType)
                        put("targetKind", action.targetKind)
                        put("targetTag", action.targetTag)
                        put("targetRole", action.targetRole)
                        put("targetDataQa", action.targetDataQa)
                        put("targetItemKey", action.targetItemKey)
                        put("targetHrefPath", action.targetHrefPath)
                    })
                }
            })
            put("viewGraph", automaticViewGraph?.let { graph ->
                buildJsonObject {
                    put("nodes", buildJsonArray {
                        graph.nodes.forEach { node ->
                            add(buildJsonObject {
                                put("id", node.id)
                                put("route", node.route)
                                put("overlayKey", node.overlayKey)
                                put("firstStateLabel", node.firstStateLabel)
                                put("visited", node.visited)
                            })
                        }
                    })
                    put("edges", buildJsonArray {
                        graph.edges.forEach { edge ->
                            add(buildJsonObject {
                                put("sourceNodeId", edge.sourceNodeId)
                                put("targetNodeId", edge.targetNodeId)
                                put("targetKind", edge.targetKind)
                                put("targetTag", edge.targetTag)
                                put("targetRole", edge.targetRole)
                                put("targetDataQa", edge.targetDataQa)
                                put("targetItemKey", edge.targetItemKey)
                                put("targetHrefPath", edge.targetHrefPath)
                            })
                        }
                    })
                    put("duplicateViewVisitsSkipped", graph.duplicateViewVisitsSkipped)
                }
            } ?: JsonNull)
            put("networkEvents", buildJsonArray {
                networkSnapshot.events.forEach { event ->
                    add(buildJsonObject {
                        put("kind", event.kind)
                        put("method", event.method)
                        put("origin", event.safeOrigin)
                        put("resourceType", event.resourceType)
                        put("status", event.status)
                    })
                }
            })
            put("diagnostics", buildJsonArray {
                diagnostics.distinct().forEach { add(JsonPrimitive(it)) }
            })
            put("automaticCrawl", buildJsonObject {
                put("status", automaticCrawlStatus)
                put("startedAt", automaticCrawlStartedAt?.let(::JsonPrimitive) ?: JsonNull)
                put("failureType", automaticCrawlFailureType?.let(::JsonPrimitive) ?: JsonNull)
                put("options", automaticCrawlOptions?.let(::crawlOptionsJson) ?: JsonNull)
                put("progress", automaticCrawlProgress?.let(::crawlProgressJson) ?: JsonNull)
                put("report", automaticCrawlReport?.let(::crawlReportJson) ?: JsonNull)
            })
            put("traceFile", if (traceFileAvailable) JsonPrimitive("trace.zip") else JsonNull)
            put("traceFileAvailable", traceFileAvailable)
            put("traceStopStatus", traceStopStatus)
        }
        Files.writeString(config.outputDirectory.resolve("manifest.json"), json.encodeToString(manifest))
    }

    private fun crawlOptionsJson(options: WorkspaceAutoCrawlerOptions) = buildJsonObject {
        put("maxStates", options.maxStates)
        put("maxActions", options.maxActions)
        put("maxDepth", options.maxDepth)
        put("maxTargetsPerState", options.maxTargetsPerState)
        put("maxRuntimeMillis", options.maxRuntimeMillis)
        put("progressIntervalMillis", options.progressIntervalMillis)
        put("adaptiveScrollSampling", options.adaptiveScrollSampling)
        put("maxScrollSamplesPerView", options.maxScrollSamplesPerView)
        put("scrollViewportStepFraction", options.scrollViewportStepFraction)
        put("scrollSettleMillis", options.scrollSettleMillis)
        put("allowStateChangingActions", options.allowStateChangingActions)
        put("allowReadStateChanges", options.allowReadStateChanges)
        put("requireProviderClassification", options.requireProviderClassification)
        put("allowWorkspaceAppRailNavigation", options.allowWorkspaceAppRailNavigation)
        put("workspaceAppRailTargetsSatisfiedByCurrentView", buildJsonArray {
            options.workspaceAppRailTargetsSatisfiedByCurrentView.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("allowFormInteractions", options.allowFormInteractions)
        put("allowOverlayInteractions", options.allowOverlayInteractions)
        put("scrollFractions", buildJsonArray {
            options.scrollFractions.forEach { add(JsonPrimitive(it)) }
        })
    }

    private fun crawlProgressJson(progress: WorkspaceAutoCrawlerProgress) = buildJsonObject {
        put("statesCaptured", progress.statesCaptured)
        put("actionsAttempted", progress.actionsAttempted)
        put("actionsSkipped", progress.actionsSkipped)
        put("actionFailures", progress.actionFailures)
        put("queuedViews", progress.queuedViews)
        put("elapsedMillis", progress.elapsedMillis)
        put("visitedViewNodes", progress.visitedViewNodes)
        put("viewEdges", progress.viewEdges)
        put("duplicateViewVisitsSkipped", progress.duplicateViewVisitsSkipped)
        put("unvisitedViewNodes", progress.unvisitedViewNodes)
        put("unvisitedViewVisits", progress.unvisitedViewVisits)
        put("scrollSamplingLimitedViews", progress.scrollSamplingLimitedViews)
        put("maxRequiredScrollSamples", progress.maxRequiredScrollSamples)
        put("workspaceAppRailTargetsDiscovered", progress.workspaceAppRailTargetsDiscovered)
        put("workspaceAppRailTargetsVisited", progress.workspaceAppRailTargetsVisited)
    }

    private fun crawlReportJson(report: WorkspaceAutoCrawlerReport) = buildJsonObject {
        put("statesCaptured", report.statesCaptured)
        put("actionsAttempted", report.actionsAttempted)
        put("actionsSkipped", report.actionsSkipped)
        put("actionFailures", report.actionFailures)
        put("queuedViews", report.queuedViews)
        put("limitReached", report.limitReached)
        put("elapsedMillis", report.elapsedMillis)
        put("stopReason", report.stopReason)
        put("visitedViewNodes", report.visitedViewNodes)
        put("viewEdges", report.viewEdges)
        put("duplicateViewVisitsSkipped", report.duplicateViewVisitsSkipped)
        put("unvisitedViewNodes", report.unvisitedViewNodes)
        put("unvisitedViewVisits", report.unvisitedViewVisits)
        put("scrollSamplingLimitedViews", report.scrollSamplingLimitedViews)
        put("maxRequiredScrollSamples", report.maxRequiredScrollSamples)
        put("coverageComplete", report.coverageComplete)
        put("workspaceCoverageComplete", report.workspaceCoverageComplete)
        put("workspaceCoverageBlockers", buildJsonArray {
            report.workspaceCoverageBlockers.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("readStateChangesAllowed", report.readStateChangesAllowed)
        put("workspaceAppRailTargetsDiscovered", buildJsonArray {
            report.workspaceAppRailTargetsDiscovered.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("workspaceAppRailTargetsVisited", buildJsonArray {
            report.workspaceAppRailTargetsVisited.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("skippedTargetSamples", buildJsonArray {
            report.skippedTargetSamples.forEach { sample ->
                add(buildJsonObject {
                    put("reason", sample.reason)
                    put("targetKind", sample.targetKind)
                    put("targetTag", sample.targetTag)
                    put("targetRole", sample.targetRole?.let(::JsonPrimitive) ?: JsonNull)
                    put("targetDataQa", sample.targetDataQa?.let(::JsonPrimitive) ?: JsonNull)
                    put("targetItemKey", sample.targetItemKey?.let(::JsonPrimitive) ?: JsonNull)
                    put("targetHrefPath", sample.targetHrefPath?.let(::JsonPrimitive) ?: JsonNull)
                    put("insideOverlay", sample.insideOverlay)
                    put("occurrences", sample.occurrences)
                })
            }
        })
        put("skippedTargetSamplesTruncated", report.skippedTargetSamplesTruncated)
        put("skippedByReason", buildJsonObject {
            report.skippedByReason.toSortedMap().forEach { (reason, count) -> put(reason, count) }
        })
    }

    override fun close() {
        if (closed) return
        pendingManualAction?.let { pending ->
            actions += WorkspaceRecorderAction(
                label = pending.label,
                beforeState = pending.beforeState.label,
                afterState = null,
                completed = false,
                failureType = "RecorderClosedBeforeActionFinished",
            )
            pendingManualAction = null
            diagnostics += "manual-action-not-finished"
        }
        if (automaticCrawlStatus == "running") {
            automaticCrawlStatus = "interrupted"
        }
        closed = true

        var closeFailure: Throwable? = null
        try {
            context.tracing().stop(
                Tracing.StopOptions().setPath(config.outputDirectory.resolve("trace.zip")),
            )
            traceFileAvailable = true
            traceStopStatus = "saved"
        } catch (failure: Throwable) {
            if (isTargetAlreadyClosedFailure(failure)) {
                // The user or browser closed Chromium after capture. DOM, screenshots
                // and the manifest were persisted incrementally; only the trace is lost.
                traceStopStatus = "unavailable-browser-closed"
                diagnostics += "trace-stop-skipped-target-closed"
            } else {
                traceStopStatus = "failed"
                diagnostics += "trace-stop-failed"
                closeFailure = failure
            }
        } finally {
            try {
                writeManifest()
            } catch (failure: Throwable) {
                if (closeFailure == null) closeFailure = failure else closeFailure?.addSuppressed(failure)
            }
            runCatching { context.close() }
            runCatching { playwright.close() }
        }

        closeFailure?.let { throw it }
    }

    private fun isTargetAlreadyClosedFailure(failure: Throwable): Boolean {
        var current: Throwable? = failure
        while (current != null) {
            if (current::class.simpleName == "TargetClosedError" ||
                current.message?.contains("Target page, context or browser has been closed", ignoreCase = true) == true
            ) return true
            current = current.cause
        }
        return false
    }

    private fun safeFilePart(value: String): String =
        value.trim().replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-').take(72)

    private data class PendingManualAction(
        val providerId: String,
        val actionId: String,
        val label: String,
        val beforeState: CapturedWorkspaceState,
    )

    private data class NetworkEvent(
        val kind: String,
        val method: String,
        val safeOrigin: String,
        val resourceType: String,
        val status: Int?,
    )
}
