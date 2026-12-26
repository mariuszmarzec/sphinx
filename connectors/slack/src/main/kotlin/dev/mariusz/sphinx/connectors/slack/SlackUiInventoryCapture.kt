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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal data class SlackThreadReplyDraftStateEvidence(
    val conversationId: String,
    val rootMessageTs: String,
    val draftPresent: Boolean,
    val ariaDisabled: String?,
    val nativeDisabled: Boolean,
    val playwrightEnabled: Boolean,
    val composerRenderingCount: Int = 1,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("conversationId", conversationId)
        put("rootMessageTs", rootMessageTs)
        put("draftPresent", draftPresent)
        if (ariaDisabled == null) put("ariaDisabled", JsonNull) else put("ariaDisabled", ariaDisabled)
        put("nativeDisabled", nativeDisabled)
        put("playwrightEnabled", playwrightEnabled)
        put("composerRenderingCount", composerRenderingCount)
    }
}

internal data class SlackThreadPaneCaptureEvidence(
    val conversationId: String, val rootMessageTs: String,
    val visibleViewMarkerCount: Int, val visibleContentViewMarkerCount: Int,
    val visibleListCount: Int, val visibleThreadRowCount: Int,
    val rootObservationCount: Int, val composerRenderingCount: Int,
    val draftPresent: Boolean,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("status", "AVAILABLE")
        put("conversationId", conversationId)
        put("rootMessageTs", rootMessageTs)
        put("visibleViewMarkerCount", visibleViewMarkerCount)
        put("visibleContentViewMarkerCount", visibleContentViewMarkerCount)
        put("visibleListCount", visibleListCount)
        put("visibleThreadRowCount", visibleThreadRowCount)
        put("rootObservationCount", rootObservationCount)
        put("composerRenderingCount", composerRenderingCount)
        put("draftPresent", draftPresent)
    }
}

/** Fail-closed conversion from live DOM inspection to accepted thread-pane evidence. */
internal fun validateSlackThreadPaneCapture(
    viewRead: SlackThreadsViewReadResult,
    conversationId: String,
    rootMessageTs: String,
    composerEvidence: SlackThreadReplyDraftStateEvidence,
    expectedDraftPresent: Boolean,
): SlackThreadPaneCaptureEvidence {
    require(viewRead.status == SlackThreadsViewReadStatus.AVAILABLE) {
        "The active global Threads view is unavailable; thread-pane capture rejected."
    }
    val viewMarkers = viewRead.visibleViewMarkerCount ?: 0
    val contentMarkers = viewRead.visibleContentViewMarkerCount ?: 0
    val lists = viewRead.visibleListCount ?: 0
    val rows = viewRead.visibleThreadRowCount ?: 0
    require(viewMarkers > 0 && contentMarkers > 0 && lists > 0 && rows > 0) {
        "The capture contains no verified visible Threads content; workspace-shell-only capture rejected."
    }
    val rootObservations = viewRead.rootIdentityCounts
        .filter { it.conversationId == conversationId && it.rootMessageTs == rootMessageTs }
        .sumOf { it.observationCount }
    require(rootObservations == 1) {
        "The exact target root must be observed exactly once; found $rootObservations."
    }
    val snapshotRoots = viewRead.snapshot?.entries
        ?.count { it.conversationId == conversationId && it.rootMessageTs == rootMessageTs } ?: 0
    require(snapshotRoots == 1) {
        "The exact target root is not uniquely represented in the Threads snapshot."
    }
    require(composerEvidence.conversationId == conversationId && composerEvidence.rootMessageTs == rootMessageTs) {
        "The visible reply composer does not belong to the exact target root."
    }
    require(composerEvidence.composerRenderingCount > 0) {
        "The exact target reply composer is not visibly rendered."
    }
    require(composerEvidence.draftPresent == expectedDraftPresent) {
        "The exact target reply composer draft state does not match the requested capture mode."
    }
    return SlackThreadPaneCaptureEvidence(
        conversationId, rootMessageTs, viewMarkers, contentMarkers, lists, rows,
        rootObservations, composerEvidence.composerRenderingCount, composerEvidence.draftPresent,
    )
}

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
    private const val EMPTY_THREAD_REPLY_PURPOSE = "empty-thread-reply"
    private const val THREAD_REPLY_DRAFT_STATE_PURPOSE = "thread-reply-draft-state"
    private val SLACK_CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val SLACK_ROOT_TIMESTAMP = Regex("^\\d{10}\\.\\d{6}$")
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
                    canonicalWorkspaceUrl(options),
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
                var threadPaneEvidence: SlackThreadPaneCaptureEvidence? = null
                val draftStateBeforeClear = if (options.capturePurpose == THREAD_REPLY_DRAFT_STATE_PURPOSE) {
                    println("Open the global Threads view and the exact target thread (${options.targetConversationId} / ${options.targetRootMessageTs}).")
                    println("Type a harmless, non-sensitive draft into that reply composer. Do NOT click Send.")
                    if (!confirm("When the exact target composer contains the unsent draft", "CAPTURE")) {
                        println("Capture cancelled.")
                        return
                    }
                    val viewRead = SlackThreadsViewDomReader.inspect(
                        page = page, currentPageUrl = page.url(),
                        selectors = SlackThreadsDomSelectors(), configuredWorkspaceUrl = options.workspaceUrl,
                    )
                    val composer = inspectThreadReplyDraftState(
                        page, requireNotNull(options.targetConversationId),
                        requireNotNull(options.targetRootMessageTs), expectedDraftPresent = true,
                    )
                    threadPaneEvidence = validateSlackThreadPaneCapture(
                        viewRead, requireNotNull(options.targetConversationId),
                        requireNotNull(options.targetRootMessageTs), composer, true,
                    )
                    composer
                } else {
                    println("Manually open the global Threads view and the exact target thread.")
                    println("Leave its reply composer visible and empty. Do not type a draft, click Send, open a message action, or scroll history.")
                    if (!confirm("When the exact target thread and empty composer are visible", "CAPTURE")) {
                        println("Capture cancelled.")
                        return
                    }
                    val viewRead = SlackThreadsViewDomReader.inspect(
                        page = page, currentPageUrl = page.url(),
                        selectors = SlackThreadsDomSelectors(), configuredWorkspaceUrl = options.workspaceUrl,
                    )
                    val composer = inspectThreadReplyDraftState(
                        page, requireNotNull(options.targetConversationId),
                        requireNotNull(options.targetRootMessageTs), expectedDraftPresent = false,
                    )
                    threadPaneEvidence = validateSlackThreadPaneCapture(
                        viewRead, requireNotNull(options.targetConversationId),
                        requireNotNull(options.targetRootMessageTs), composer, false,
                    )
                    null
                }

                if (draftStateBeforeClear != null) {
                    println(
                        "Draft-state check: aria-disabled=${draftStateBeforeClear.ariaDisabled}, " +
                            "native-disabled=${draftStateBeforeClear.nativeDisabled}, " +
                            "playwright-enabled=${draftStateBeforeClear.playwrightEnabled}."
                    )
                }

                val initialSnapshot = SlackUiInventorySnapshot.capture(page, options.workspaceId)
                val currentPath = safePath(page.url(), options.workspaceId)
                saveSnapshot(
                    options,
                    records,
                    kind = if (draftStateBeforeClear == null) "thread-pane-empty-composer" else "thread-pane-draft-state",
                    routePath = currentPath,
                    snapshot = initialSnapshot,
                )

                val draftStateAfterClear = if (draftStateBeforeClear != null) {
                    println("The structural snapshot is saved. Now clear the draft from that same composer; do not send it.")
                    if (!confirm("After deleting the draft text and leaving the composer empty", "CLEARED")) {
                        throw IllegalStateException("Draft was not confirmed cleared. No send action was performed.")
                    }
                    val viewRead = SlackThreadsViewDomReader.inspect(
                        page = page,
                        currentPageUrl = page.url(),
                        selectors = SlackThreadsDomSelectors(),
                        configuredWorkspaceUrl = options.workspaceUrl,
                    )
                    require(viewRead.status == SlackThreadsViewReadStatus.AVAILABLE) {
                        "The active global Threads view could not be verified after clearing the draft."
                    }
                    val matchingRootCount = viewRead.rootIdentityCounts
                        .firstOrNull {
                            it.conversationId == options.targetConversationId &&
                                it.rootMessageTs == options.targetRootMessageTs
                        }?.observationCount ?: 0
                    require(matchingRootCount == 1) {
                        "The exact target root must still be observed once after clearing the draft; found $matchingRootCount."
                    }
                    inspectThreadReplyDraftState(
                        page = page,
                        conversationId = requireNotNull(options.targetConversationId),
                        rootMessageTs = requireNotNull(options.targetRootMessageTs),
                        expectedDraftPresent = false,
                    )
                } else {
                    null
                }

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
                    draftStateBeforeClear = draftStateBeforeClear,
                    draftStateAfterClear = draftStateAfterClear,
                    threadPaneEvidence = threadPaneEvidence,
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
     * Inspects one explicitly identified reply composer and its Send control.
     * Only a boolean draft-presence signal and control-state metadata are returned;
     * the draft text is read transiently and is never retained or serialized.
     */
    internal fun inspectThreadReplyDraftState(
        page: Page,
        conversationId: String,
        rootMessageTs: String,
        expectedDraftPresent: Boolean,
    ): SlackThreadReplyDraftStateEvidence {
        require(SLACK_CONVERSATION_ID.matches(conversationId)) { "Invalid target Slack conversation ID." }
        require(SLACK_ROOT_TIMESTAMP.matches(rootMessageTs)) { "Invalid target Slack root timestamp." }

        val threadSelectors = SlackThreadsDomSelectors()
        val candidates = page.locator(threadSelectors.replyComposerSelector)
        val allMatchingComposers = buildList {
            for (index in 0 until candidates.count()) {
                val candidate = candidates.nth(index)
                if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                val candidateConversationId = runCatching {
                    candidate.getAttribute(threadSelectors.replyComposerChannelIdAttribute)
                }.getOrNull()
                val candidateRootTimestamp = runCatching {
                    candidate.getAttribute(threadSelectors.replyComposerRootTimestampAttribute)
                }.getOrNull()
                if (candidateConversationId == conversationId && candidateRootTimestamp == rootMessageTs) {
                    add(candidate)
                }
            }
        }

        // Slack renders the same logical reply composer in multiple visible places
        // on the global Threads page (typically its center card and right detail pane).
        // Inspect every exact channel/root rendering. We may treat them as one logical
        // target only when every rendering independently proves the same draft and
        // Send state; disagreement remains a hard failure.
        check(allMatchingComposers.isNotEmpty()) {
            "Expected at least one visible composer for the exact target channel/root; found none."
        }

        val renderingEvidence = allMatchingComposers.mapIndexed { index, composer ->
            val replyContainers = composer.locator("xpath=ancestor::*[@data-qa='reply_container'][1]")
            check(replyContainers.count() == 1) {
                "Target composer rendering $index has no unique reply_container owner."
            }
            val replyContainer = replyContainers.first()
            check(runCatching { replyContainer.isVisible }.getOrDefault(false)) {
                "Target composer rendering $index has a non-visible reply_container."
            }

            // Slack may expose a role=textbox wrapper separately from the actual
            // editable surface. Prefer the real contenteditable/input element and
            // fall back to role=textbox only when no explicit editable surface exists.
            val editableCandidates = composer.locator("textarea, input, [contenteditable='true'], [contenteditable='']")
            val visibleEditableCandidates = buildList {
                for (editorIndex in 0 until editableCandidates.count()) {
                    val candidate = editableCandidates.nth(editorIndex)
                    if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
                }
            }
            val visibleEditors = if (visibleEditableCandidates.isNotEmpty()) {
                visibleEditableCandidates
            } else {
                val textboxes = composer.locator("[role='textbox']")
                buildList {
                    for (editorIndex in 0 until textboxes.count()) {
                        val textbox = textboxes.nth(editorIndex)
                        if (runCatching { textbox.isVisible }.getOrDefault(false)) add(textbox)
                    }
                }
            }
            check(visibleEditors.size == 1) {
                "Expected exactly one visible editable surface in target composer rendering $index; " +
                    "found ${visibleEditors.size}."
            }
            val draftPresent = visibleEditors.single().evaluate(
                """
                element => {
                  const values = [];
                  if (typeof element.value === "string") values.push(element.value);
                  if (typeof element.innerText === "string") values.push(element.innerText);
                  if (typeof element.textContent === "string") values.push(element.textContent);
                  if (typeof element.getAttribute === "function") {
                    values.push(element.getAttribute("data-value"));
                    values.push(element.getAttribute("aria-valuetext"));
                  }
                  return values.some(value => typeof value === "string" && value.trim().length > 0);
                }
                """.trimIndent(),
            ) as? Boolean ?: false
            check(draftPresent == expectedDraftPresent) {
                "Target composer rendering $index draft-presence mismatch; expected " +
                    "$expectedDraftPresent but found $draftPresent."
            }

            val sendButtons = replyContainer.locator("button[data-qa='texty_send_button']")
            check(sendButtons.count() == 1) {
                "Expected exactly one thread Send control inside target composer rendering $index; " +
                    "found ${sendButtons.count()}."
            }
            val sendButton = sendButtons.first()
            check(runCatching { sendButton.isVisible }.getOrDefault(false)) {
                "The Send control for target composer rendering $index is not visible."
            }

            SlackThreadReplyDraftStateEvidence(
                conversationId = conversationId,
                rootMessageTs = rootMessageTs,
                draftPresent = draftPresent,
                ariaDisabled = sendButton.getAttribute("aria-disabled"),
                nativeDisabled = sendButton.evaluate("(element) => Boolean(element.disabled)") as? Boolean ?: false,
                playwrightEnabled = sendButton.isEnabled,
            )
        }

        val distinctRenderingStates = renderingEvidence
            .map { evidence ->
                listOf(
                    evidence.draftPresent.toString(),
                    evidence.ariaDisabled ?: "<null>",
                    evidence.nativeDisabled.toString(),
                    evidence.playwrightEnabled.toString(),
                )
            }
            .distinct()
        check(distinctRenderingStates.size == 1) {
            "Visible renderings of the exact target thread disagree on draft/Send state: " +
                renderingEvidence.joinToString(
                    prefix = "[",
                    postfix = "]",
                    separator = ", ",
                ) { evidence ->
                    "(draftPresent=${evidence.draftPresent}, ariaDisabled=${evidence.ariaDisabled}, " +
                        "nativeDisabled=${evidence.nativeDisabled}, playwrightEnabled=${evidence.playwrightEnabled})"
                }
        }

        return renderingEvidence.first().copy(composerRenderingCount = renderingEvidence.size)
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
        draftStateBeforeClear: SlackThreadReplyDraftStateEvidence? = null,
        draftStateAfterClear: SlackThreadReplyDraftStateEvidence? = null,
        threadPaneEvidence: SlackThreadPaneCaptureEvidence? = null,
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
            put("capturePurpose", options.capturePurpose)
            put("threadReplyDraftStateBeforeClear", draftStateBeforeClear?.toJson() ?: JsonNull)
            put("threadReplyDraftStateAfterClear", draftStateAfterClear?.toJson() ?: JsonNull)
            put("threadPaneEvidence", threadPaneEvidence?.toJson() ?: JsonNull)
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
        when (options.capturePurpose) {
            EMPTY_THREAD_REPLY_PURPOSE, THREAD_REPLY_DRAFT_STATE_PURPOSE -> {
                require(options.targetConversationId?.let(SLACK_CONVERSATION_ID::matches) == true) {
                    "${options.capturePurpose} requires a valid --target-conversation-id."
                }
                require(options.targetRootMessageTs?.let(SLACK_ROOT_TIMESTAMP::matches) == true) {
                    "${options.capturePurpose} requires a valid --target-root-timestamp."
                }
            }
            else -> error("Unsupported --capture-purpose: ${options.capturePurpose}")
        }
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
        var capturePurpose = EMPTY_THREAD_REPLY_PURPOSE
        var targetConversationId: String? = null
        var targetRootMessageTs: String? = null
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
                "--capture-purpose" -> capturePurpose = args.getOrNull(++index)
                    ?: error("Missing value for --capture-purpose")
                "--target-conversation-id" -> targetConversationId = args.getOrNull(++index)
                    ?: error("Missing value for --target-conversation-id")
                "--target-root-timestamp" -> targetRootMessageTs = args.getOrNull(++index)
                    ?: error("Missing value for --target-root-timestamp")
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
            capturePurpose,
            targetConversationId,
            targetRootMessageTs,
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
                [-PslackInventoryCapturePurpose=empty-thread-reply|thread-reply-draft-state]
                -PslackInventoryTargetConversationId=C...
                -PslackInventoryTargetRootTimestamp=1234567890.123456

            A target conversation ID and root timestamp are mandatory for every capture.
            Passive capture is always used. Open the target Slack view manually before CAPTURE;
            this utility does not click conversation rows, scroll history, type, or send messages.
            For thread-reply-draft-state, the operator manually enters a harmless draft and
            clears it after capture. Only draft-presence and Send enabled/disabled metadata
            are recorded; draft text and all form values remain excluded.
            The operator signs in interactively in a dedicated headed Chromium profile.
            """.trimIndent(),
        )
    }

    private data class Options(
        val workspaceUrl: String,
        val workspaceId: String,
        val profileDirectory: Path,
        val outputDirectory: Path,
        val maxConversations: Int,
        val capturePurpose: String,
        val targetConversationId: String?,
        val targetRootMessageTs: String?,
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
