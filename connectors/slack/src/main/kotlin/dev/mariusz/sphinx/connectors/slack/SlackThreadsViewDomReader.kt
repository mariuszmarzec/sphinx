package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import java.time.Instant

/**
 * DOM selectors observed in sanitized Sphinx Lab captures (inventory schema v4,
 * 2026-11-22). View/list/message selectors support the passive Threads reader;
 * sidebar tree/tablist selectors scope the separate explicit navigation action.
 * The reader itself never clicks, scrolls or navigates.
 */
data class SlackThreadsDomSelectors(
    /** Sidebar semantics observed in the 2026-11-22 schema-v4 capture. */
    val sidebarTree: String = "[role='tree']",
    val sidebarTreeItems: String = "[role='treeitem']",
    val viewContainer: String = "[role='group'][aria-label='Threads']",
    val list: String = "[role='list']",
    val listItems: String = "[role='listitem'][data-qa='virtual-list-item']",
    val rootLink: String = "a[href*='/archives/']",
    val channelIdSelector: String = "[data-channel-id]",
    val channelIdAttribute: String = "data-channel-id",
    val messageContainer: String = "[data-qa='message_container']",
    val messageIdAttribute: String = "data-msg-ts",
    val messageConversationIdAttribute: String = "data-msg-channel-id",
    val messageTextSelector: String = "[data-qa='message_content']",
    val senderNameSelector: String = "[data-qa='message_sender_name']",
    val senderIdAttribute: String = "data-message-sender",
    val timestampSelector: String = "[data-ts]",
    val timestampAttribute: String = "data-ts",
    val messagePermalinkSelector: String = "a[data-ts][href*='/archives/']",
    val replyComposerSelector: String = "[data-qa='reply_container'] [data-qa='message_input'][data-thread-ts]",
    val replyComposerChannelIdAttribute: String = "data-channel-id",
    val replyComposerRootTimestampAttribute: String = "data-thread-ts",
    /** Actual editable surface preferred over the accessibility textbox wrapper. */
    val replyComposerEditableSelector: String = "textarea, input, [contenteditable='true'], [contenteditable='']",
    /** Accessibility wrapper fallback used only when no explicit editable surface exists. */
    val replyComposerFallbackEditorSelector: String = "[role='textbox']",
    /** Exact Send control observed inside each reply_container in the 2026-12-19 live capture. */
    val replyComposerSendButtonSelector: String = "button[data-qa='texty_send_button']",
    /** Editor inside the exact reply composer; retained for legacy callers. */
    val replyComposerEditorSelector: String = "[role='textbox']",
    val mentionTargetSelector: String = "[data-member-id]",
    val mentionTargetAttribute: String = "data-member-id",
    /** Global app-shell navigation tabs, distinct from workspace sidebar tree items. */
    val sidebarTabList: String = "[role='tablist']",
    val sidebarTabs: String = "[role='tab']",
) {
    fun validate() {
        val values = listOf(
            sidebarTree, sidebarTreeItems, sidebarTabList, sidebarTabs, viewContainer, list, listItems, rootLink, channelIdSelector, channelIdAttribute,
            messageContainer, messageIdAttribute, messageConversationIdAttribute,
            messageTextSelector, senderNameSelector, senderIdAttribute, timestampSelector,
            timestampAttribute, messagePermalinkSelector, replyComposerSelector,
            replyComposerChannelIdAttribute, replyComposerRootTimestampAttribute,
            replyComposerEditableSelector, replyComposerFallbackEditorSelector,
            replyComposerSendButtonSelector, replyComposerEditorSelector,
            mentionTargetSelector, mentionTargetAttribute,
        )
        require(values.all(String::isNotBlank)) { "Global Slack Threads selectors must not be blank" }
    }
}

/** Structural reason why a passive read of the currently open global Threads view is unavailable. */
enum class SlackThreadsViewReadStatus {
    AVAILABLE,
    BROWSER_NOT_RUNNING,
    THREAD_SELECTORS_NOT_CONFIGURED,
    WORKSPACE_ID_NOT_CONFIGURED,
    WRONG_WORKSPACE,
    VIEW_MARKER_NOT_FOUND,
    VIEW_MARKER_ONLY_IN_NAVIGATION,
    VIEW_MARKER_AMBIGUOUS,
    THREADS_LIST_NOT_FOUND,
    THREAD_DETAIL_VIEW_ONLY,
    THREADS_LIST_AMBIGUOUS,
    VIEW_UNAVAILABLE,
}

/** Structural-only DOM shape; deliberately excludes rendered text, URLs, and message content. */
data class SlackThreadsVisibleDomShape(
    val markerTagName: String?,
    val markerRole: String?,
    val markerDescendantCount: Int,
    val visibleRoleCounts: Map<String, Int>,
    val visibleTagCounts: Map<String, Int>,
    val visibleDataQaValues: List<String>,
    val visibleDataTestIdValues: List<String>,
    val visibleArchiveLinkCount: Int,
    val visibleChannelIdNodeCount: Int,
    val visibleVirtualListItemCount: Int,
    val markerVisibleRoleCounts: Map<String, Int>,
    val markerVisibleTagCounts: Map<String, Int>,
    val markerVisibleDataQaValues: List<String>,
    val markerVisibleDataTestIdValues: List<String>,
    val markerVisibleListCount: Int,
    val markerVisibleListItemCount: Int,
    val markerVisibleVirtualListItemCount: Int,
    val markerVisibleArchiveLinkCount: Int,
    val markerVisibleChannelIdNodeCount: Int,
)

/** Counts only rejection categories for rows that were inspected as possible thread roots. */
data class SlackThreadsRootIdentityDiagnostics(
    val inspectedRows: Int,
    val reasonCounts: Map<String, Int>,
)

/** Exact root identity observations before the read-only snapshot deduplicates entries. */
data class SlackThreadsRootIdentityCount(
    val conversationId: String,
    val rootMessageTs: String,
    val observationCount: Int,
) {
    init {
        require(conversationId.isNotBlank())
        require(rootMessageTs.isNotBlank())
        require(observationCount > 0)
    }
}

/** Structural-only diagnostics: never contains page text, message bodies, URLs or user labels. */
data class SlackThreadsViewReadResult(
    val status: SlackThreadsViewReadStatus,
    val snapshot: SlackThreadsViewSnapshot? = null,
    val viewMarkerCount: Int? = null,
    val visibleViewMarkerCount: Int? = null,
    val visibleListCount: Int? = null,
    val matchingListCount: Int? = null,
    val visibleThreadRowCount: Int? = null,
    val navigationViewMarkerCount: Int? = null,
    val activeNavigationViewMarkerCount: Int? = null,
    val visibleContentViewMarkerCount: Int? = null,
    val configuredListItemCount: Int? = null,
    val semanticListItemCount: Int? = null,
    val archiveLinkCount: Int? = null,
    val channelIdNodeCount: Int? = null,
    val validRootIdentityCount: Int? = null,
    val usedSemanticListItems: Boolean? = null,
    val visibleDomShape: SlackThreadsVisibleDomShape? = null,
    val rootIdentityDiagnostics: SlackThreadsRootIdentityDiagnostics? = null,
    /** Raw visible root-heading counts, retained before display snapshot de-duplication. */
    val rootIdentityCounts: List<SlackThreadsRootIdentityCount> = emptyList(),
) {
    init {
        require((status == SlackThreadsViewReadStatus.AVAILABLE) == (snapshot != null)) {
            "Only an AVAILABLE Threads read result may contain a snapshot"
        }
        rootIdentityCounts.forEach { count ->
            require(count.observationCount > 0) { "Root identity observation counts must be positive" }
        }
        listOf(
            viewMarkerCount,
            visibleViewMarkerCount,
            visibleListCount,
            matchingListCount,
            visibleThreadRowCount,
            navigationViewMarkerCount,
            activeNavigationViewMarkerCount,
            visibleContentViewMarkerCount,
            configuredListItemCount,
            semanticListItemCount,
            archiveLinkCount,
            channelIdNodeCount,
            validRootIdentityCount,
        ).filterNotNull()
            .forEach { require(it >= 0) { "Threads DOM diagnostic counts cannot be negative" } }
    }
}

/** Read-only access to the currently open global Threads view. */
fun interface SlackThreadsViewReader {
    /**
     * Returns null when the global Threads view is not currently open or its
     * structure cannot be identified unambiguously. No navigation is attempted.
     */
    suspend fun readThreadsViewNow(): SlackThreadsViewSnapshot?

    /** Optional correlation hook for connector → Playwright diagnostics. */
    suspend fun readThreadsViewNow(traceId: String): SlackThreadsViewSnapshot? = readThreadsViewNow()

    /** Detailed read hook; legacy readers remain source-compatible. */
    suspend fun inspectThreadsViewNow(traceId: String): SlackThreadsViewReadResult {
        val snapshot = readThreadsViewNow(traceId)
        return if (snapshot == null) {
            SlackThreadsViewReadResult(SlackThreadsViewReadStatus.VIEW_UNAVAILABLE)
        } else {
            SlackThreadsViewReadResult(SlackThreadsViewReadStatus.AVAILABLE, snapshot)
        }
    }
}

/**
 * Extracts global Threads entries from the evidence-backed list structure.
 *
 * Slack renders each thread as a heading list item (root permalink + channel ID),
 * followed by message list items and a reply-composer list item whose
 * data-thread-ts identifies the root. The composer is a group boundary, not a
 * reply message. Partial groups at the visible-list boundary are retained.
 */
internal object SlackThreadsViewDomReader {
    private val slackConversationId = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val HERE_MENTION = Regex("(?i)(?:^|\\s)@here\\b")

    /**
     * Counts exact root-heading observations inside one visible list. Thread-reply writes use
     * this to distinguish the canonical global Threads list (which contains the root heading)
     * from Slack's duplicate right-hand detail-pane list (which may mirror the same composer).
     */
    internal fun rootIdentityObservationCountInList(
        list: Locator,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
        conversationId: String,
        rootMessageTs: String,
    ): Int {
        val semanticRows = list.locator("[role='listitem']")
        val configuredRows = list.locator(selectors.listItems)
        val rows = if (semanticRows.count() > 0) semanticRows else configuredRows
        var count = 0
        for (index in 0 until rows.count()) {
            val row = rows.nth(index)
            if (!runCatching { row.isVisible }.getOrDefault(false)) continue
            val root = readRootIdentity(row, currentPageUrl, configuredWorkspaceUrl, selectors)
            if (root?.conversationId == conversationId && root.rootMessageTs == rootMessageTs) {
                count++
            }
        }
        return count
    }

    fun capture(
        page: Page,
        currentPageUrl: String,
        selectors: SlackThreadsDomSelectors,
        configuredWorkspaceUrl: String? = null,
    ): SlackThreadsViewSnapshot? = inspect(
        page = page,
        currentPageUrl = currentPageUrl,
        selectors = selectors,
        configuredWorkspaceUrl = configuredWorkspaceUrl,
    ).snapshot

    /** Inspects the current DOM only; no navigation, clicks, scrolling or opening entries. */
    fun inspect(
        page: Page,
        currentPageUrl: String,
        selectors: SlackThreadsDomSelectors,
        configuredWorkspaceUrl: String? = null,
    ): SlackThreadsViewReadResult {
        selectors.validate()

        // The configured group marker can also be present in Slack's persistent
        // sidebar. It is not evidence that the global Threads page is currently open.
        // Count visible markers, but only accept one outside the navigation shell.
        val viewMarkers = page.locator(selectors.viewContainer)
        val viewMarkerCount = viewMarkers.count()
        val visibleViewMarkers = buildList {
            for (index in 0 until viewMarkerCount) {
                val candidate = viewMarkers.nth(index)
                if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
            }
        }
        val navigationSelector = listOf(
            "nav",
            "[role='navigation']",
            selectors.sidebarTree,
            selectors.sidebarTabList,
        ).joinToString(", ")
        val navigationMarkers = visibleViewMarkers.filter { candidate ->
            runCatching {
                candidate.evaluate(
                    "(element, selector) => Boolean(element.closest(selector))",
                    navigationSelector,
                ) as Boolean
            }.getOrDefault(false)
        }
        // A selected navigation item is valid evidence that the route is active,
        // but mere visibility of the persistent sidebar item is not.
        val activeNavigationMarkers = navigationMarkers.filter { candidate ->
            runCatching {
                candidate.evaluate(
                    """
                    element => {
                      const activeSelector =
                        "[aria-current='page'], [aria-selected='true'], [aria-pressed='true'], " +
                        "[data-state='active'], [data-active='true']";
                      for (let current = element; current; current = current.parentElement) {
                        if (current.matches(activeSelector)) return true;
                        if (current.matches("nav, [role='navigation'], [role='tree'], [role='tablist']")) break;
                      }
                      return Boolean(element.querySelector(activeSelector));
                    }
                    """.trimIndent(),
                ) as Boolean
            }.getOrDefault(false)
        }
        val contentMarkers = visibleViewMarkers - navigationMarkers.toSet()
        val baseActiveMarkers = contentMarkers + activeNavigationMarkers

        // Current Slack's real global Threads page can expose a visible page heading
        // ("Threads") without the normalized [role=group][aria-label=Threads] hook
        // used by older sanitized fixtures. Only use this fallback when no captured
        // marker is active, and only accept a visible semantic heading outside nav.
        val headingFallbackMarkers = if (baseActiveMarkers.isEmpty()) {
            val headings = page.locator("h1, h2, h3, [role='heading']")
            buildList {
                for (index in 0 until headings.count()) {
                    val candidate = headings.nth(index)
                    if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                    val isInNavigation = runCatching {
                        candidate.evaluate(
                            "(element, selector) => Boolean(element.closest(selector))",
                            navigationSelector,
                        ) as Boolean
                    }.getOrDefault(true)
                    if (isInNavigation) continue
                    val exactThreadsHeading = runCatching {
                        candidate.evaluate(
                            """element => String(element.innerText || element.textContent || "").replace(/\s+/g, " ").trim() === "Threads" """.trim(),
                        ) as Boolean
                    }.getOrDefault(false)
                    if (exactThreadsHeading) add(candidate)
                }
            }
        } else {
            emptyList()
        }
        val activeMarkers = if (baseActiveMarkers.isEmpty()) headingFallbackMarkers else baseActiveMarkers
        if (activeMarkers.isEmpty()) {
            return SlackThreadsViewReadResult(
                status = if (navigationMarkers.isNotEmpty()) {
                    SlackThreadsViewReadStatus.VIEW_MARKER_ONLY_IN_NAVIGATION
                } else {
                    SlackThreadsViewReadStatus.VIEW_MARKER_NOT_FOUND
                },
                viewMarkerCount = viewMarkerCount,
                visibleViewMarkerCount = visibleViewMarkers.size,
                navigationViewMarkerCount = navigationMarkers.size,
                activeNavigationViewMarkerCount = 0,
                visibleContentViewMarkerCount = contentMarkers.size + headingFallbackMarkers.size,
            )
        }
        if (activeMarkers.size != 1) {
            return SlackThreadsViewReadResult(
                status = SlackThreadsViewReadStatus.VIEW_MARKER_AMBIGUOUS,
                viewMarkerCount = viewMarkerCount,
                visibleViewMarkerCount = visibleViewMarkers.size,
                navigationViewMarkerCount = navigationMarkers.size,
                activeNavigationViewMarkerCount = activeNavigationMarkers.size,
                visibleContentViewMarkerCount = contentMarkers.size + headingFallbackMarkers.size,
            )
        }

        // Slack may render the content list in a separate portal. Prefer the
        // captured virtual-list selector, but fall back to semantic role=listitem
        // rows only when they prove the same root permalink + channel identity.
        val lists = page.locator(selectors.list)
        val visibleLists = buildList {
            for (index in 0 until lists.count()) {
                val candidate = lists.nth(index)
                if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
            }
        }
        var configuredListItemCount = 0
        var semanticListItemCount = 0
        var archiveLinkCount = 0
        var channelIdNodeCount = 0
        var validRootIdentityCount = 0
        val rootIdentityReasonCounts = linkedMapOf<String, Int>()
        var inspectedRootRows = 0
        val matchingLists = mutableListOf<ThreadsListCandidate>()
        for (candidate in visibleLists) {
            val configuredRows = candidate.locator(selectors.listItems)
            val semanticRows = candidate.locator("[role='listitem']")
            val configuredCount = configuredRows.count()
            val semanticCount = semanticRows.count()
            configuredListItemCount += configuredCount
            semanticListItemCount += semanticCount

            val diagnosticRows = if (semanticCount > 0) semanticRows else configuredRows
            archiveLinkCount += diagnosticRows.locator(selectors.rootLink).count()
            channelIdNodeCount += diagnosticRows.locator(selectors.channelIdSelector).count()

            fun countRootIdentities(rows: Locator, recordReasons: Boolean = false): Int {
                var count = 0
                for (rowIndex in 0 until rows.count()) {
                    val inspected = inspectRootIdentity(
                        rows.nth(rowIndex),
                        currentPageUrl,
                        configuredWorkspaceUrl,
                        selectors,
                    )
                    if (inspected.identity != null) {
                        count += 1
                        if (recordReasons) {
                            val reason = "VALID_ROOT_IDENTITY"
                            rootIdentityReasonCounts[reason] = (rootIdentityReasonCounts[reason] ?: 0) + 1
                        }
                    } else if (recordReasons) {
                        val reason = inspected.rejectionReason
                        rootIdentityReasonCounts[reason] = (rootIdentityReasonCounts[reason] ?: 0) + 1
                    }
                    if (recordReasons) inspectedRootRows += 1
                }
                return count
            }

            // Semantic rows provide a complete explanation even when the configured
            // data-qa selector matches only a subset of Slack's current markup.
            val semanticRootCount = if (semanticCount > 0) {
                countRootIdentities(semanticRows, recordReasons = true)
            } else {
                countRootIdentities(configuredRows, recordReasons = true)
            }
            val configuredRootCount = if (configuredCount > 0) countRootIdentities(configuredRows) else 0
            validRootIdentityCount += maxOf(configuredRootCount, semanticRootCount)

            when {
                configuredRootCount > 0 -> matchingLists += ThreadsListCandidate(
                    locator = candidate,
                    rows = configuredRows,
                    usedSemanticRows = false,
                    isComplete = isCompleteThreadList(
                        list = candidate,
                        rows = configuredRows,
                        currentPageUrl = currentPageUrl,
                        configuredWorkspaceUrl = configuredWorkspaceUrl,
                        selectors = selectors,
                    ),
                )
                semanticRootCount > 0 -> matchingLists += ThreadsListCandidate(
                    locator = candidate,
                    rows = semanticRows,
                    usedSemanticRows = true,
                    isComplete = isCompleteThreadList(
                        list = candidate,
                        rows = semanticRows,
                        currentPageUrl = currentPageUrl,
                        configuredWorkspaceUrl = configuredWorkspaceUrl,
                        selectors = selectors,
                    ),
                )
            }
        }

        if (matchingLists.isEmpty()) {
            val activeMarker = activeMarkers.single()
            val threadDetailOnly = isThreadDetailOnly(activeMarker, selectors)
            return SlackThreadsViewReadResult(
                status = if (threadDetailOnly) {
                    SlackThreadsViewReadStatus.THREAD_DETAIL_VIEW_ONLY
                } else {
                    SlackThreadsViewReadStatus.THREADS_LIST_NOT_FOUND
                },
                viewMarkerCount = viewMarkerCount,
                visibleViewMarkerCount = visibleViewMarkers.size,
                visibleListCount = visibleLists.size,
                matchingListCount = 0,
                navigationViewMarkerCount = navigationMarkers.size,
                activeNavigationViewMarkerCount = activeNavigationMarkers.size,
                visibleContentViewMarkerCount = contentMarkers.size + headingFallbackMarkers.size,
                configuredListItemCount = configuredListItemCount,
                semanticListItemCount = semanticListItemCount,
                archiveLinkCount = archiveLinkCount,
                channelIdNodeCount = channelIdNodeCount,
                validRootIdentityCount = validRootIdentityCount,
                rootIdentityDiagnostics = SlackThreadsRootIdentityDiagnostics(
                    inspectedRows = inspectedRootRows,
                    reasonCounts = rootIdentityReasonCounts.toSortedMap(),
                ),
                visibleDomShape = visibleDomShape(activeMarker),
            )
        }
        if (matchingLists.size != 1) {
            return SlackThreadsViewReadResult(
                status = SlackThreadsViewReadStatus.THREADS_LIST_AMBIGUOUS,
                viewMarkerCount = viewMarkerCount,
                visibleViewMarkerCount = visibleViewMarkers.size,
                visibleListCount = visibleLists.size,
                matchingListCount = matchingLists.size,
                navigationViewMarkerCount = navigationMarkers.size,
                activeNavigationViewMarkerCount = activeNavigationMarkers.size,
                visibleContentViewMarkerCount = contentMarkers.size + headingFallbackMarkers.size,
                configuredListItemCount = configuredListItemCount,
                semanticListItemCount = semanticListItemCount,
                archiveLinkCount = archiveLinkCount,
                channelIdNodeCount = channelIdNodeCount,
                validRootIdentityCount = validRootIdentityCount,
                rootIdentityDiagnostics = SlackThreadsRootIdentityDiagnostics(
                    inspectedRows = inspectedRootRows,
                    reasonCounts = rootIdentityReasonCounts.toSortedMap(),
                ),
            )
        }

        val selectedList = matchingLists.single()
        val rows = selectedList.rows
        // The Unread divider may be a sibling/portal between virtual rows.
        val unreadMarkerScan = unreadListRowIndexes(rows)
        val entries = mutableListOf<SlackThreadListEntrySnapshot>()
        val rootIdentityCounts = linkedMapOf<Pair<String, String>, Int>()
        var current: ThreadGroup? = null

        fun flush() {
            val group = current ?: return
            val latestReply = group.messages
                .asSequence()
                .filter { it.messageId != group.rootMessageTs }
                .mapNotNull { message ->
                    message.messageId?.toBigDecimalOrNull()?.let { it to message }
                }
                .maxByOrNull { it.first }
                ?.second
            entries += SlackThreadListEntrySnapshot(
                conversationId = group.conversationId,
                conversationName = group.conversationName,
                rootMessageTs = group.rootMessageTs,
                rootMessagePermalink = group.rootMessagePermalink,
                latestReply = latestReply,
                replyCount = null,
                unreadState = when {
                    group.unreadMarkerDetected -> SlackUnreadState.UNREAD
                    group.hasConfirmedBoundary &&
                        (unreadMarkerScan.unreadFromRowIndex != null || selectedList.isComplete) -> SlackUnreadState.READ
                    else -> SlackUnreadState.UNKNOWN
                },
            )
            current = null
        }

        for (index in 0 until rows.count()) {
            val row = rows.nth(index)
            val root = readRootIdentity(row, currentPageUrl, configuredWorkspaceUrl, selectors)
            if (root != null) {
                val rootKey = root.conversationId to root.rootMessageTs
                rootIdentityCounts[rootKey] = (rootIdentityCounts[rootKey] ?: 0) + 1
                flush()
                current = ThreadGroup(
                    conversationId = root.conversationId,
                    conversationName = root.conversationName,
                    rootMessageTs = root.rootMessageTs,
                    rootMessagePermalink = SlackPermalinkResolver.resolve(
                        currentPageUrl = currentPageUrl,
                        rawHref = root.rawHref,
                        expectedConversationId = root.conversationId,
                        expectedMessageTimestamp = root.rootMessageTs,
                        configuredWorkspaceUrl = configuredWorkspaceUrl,
                    ),
                    unreadMarkerDetected = index in unreadMarkerScan.rowIndexes ||
                        unreadMarkerScan.unreadFromRowIndex?.let { index >= it } == true,
                )
                continue
            }

            val group = current ?: continue
            if (index in unreadMarkerScan.rowIndexes ||
                unreadMarkerScan.unreadFromRowIndex?.let { index >= it } == true
            ) {
                group.unreadMarkerDetected = true
            }
            val composers = row.locator(selectors.replyComposerSelector)
            if (composers.count() > 0) {
                val composer = composers.first()
                val composerChannelId = composer.getAttribute(selectors.replyComposerChannelIdAttribute)
                val composerRootTs = composer.getAttribute(selectors.replyComposerRootTimestampAttribute)
                if (composerChannelId == group.conversationId && composerRootTs == group.rootMessageTs) {
                    group.hasConfirmedBoundary = true
                    flush()
                }
                continue
            }

            val messages = row.locator(selectors.messageContainer)
            for (messageIndex in 0 until messages.count()) {
                val message = readMessage(
                    messages.nth(messageIndex),
                    group.conversationId,
                    currentPageUrl,
                    configuredWorkspaceUrl,
                    selectors,
                ) ?: continue
                group.messages += message
            }
        }
        flush()

        val snapshot = SlackThreadsViewSnapshot(
            capturedAt = Instant.now(),
            navigationUnreadState = SlackUnreadState.UNKNOWN,
            entries = entries.distinctBy { it.conversationId to it.rootMessageTs },
            hasMore = null,
        )
        return SlackThreadsViewReadResult(
            status = SlackThreadsViewReadStatus.AVAILABLE,
            snapshot = snapshot,
            viewMarkerCount = viewMarkerCount,
            visibleViewMarkerCount = visibleViewMarkers.size,
            visibleListCount = visibleLists.size,
            matchingListCount = matchingLists.size,
            visibleThreadRowCount = rows.count(),
            navigationViewMarkerCount = navigationMarkers.size,
            activeNavigationViewMarkerCount = activeNavigationMarkers.size,
            visibleContentViewMarkerCount = contentMarkers.size + headingFallbackMarkers.size,
            configuredListItemCount = configuredListItemCount,
            semanticListItemCount = semanticListItemCount,
            archiveLinkCount = archiveLinkCount,
            channelIdNodeCount = channelIdNodeCount,
            validRootIdentityCount = validRootIdentityCount,
            usedSemanticListItems = selectedList.usedSemanticRows,
            rootIdentityDiagnostics = SlackThreadsRootIdentityDiagnostics(
                inspectedRows = inspectedRootRows,
                reasonCounts = rootIdentityReasonCounts.toSortedMap(),
            ),
            rootIdentityCounts = rootIdentityCounts.map { (identity, count) ->
                SlackThreadsRootIdentityCount(
                    conversationId = identity.first,
                    rootMessageTs = identity.second,
                    observationCount = count,
                )
            },
        )
    }

    /**
     * A selected thread detail pane is not the global root list. Treat it as a
     * distinct state only when the marker contains message rows, the reply
     * composer, and the Threads footer together. This keeps individual messages
     * from ever being promoted to thread roots.
     */
    private fun isThreadDetailOnly(marker: Locator, selectors: SlackThreadsDomSelectors): Boolean =
        runCatching {
            marker.locator(selectors.messageContainer).count() > 0 &&
                marker.locator(selectors.replyComposerSelector).count() > 0 &&
                marker.locator("[data-qa='threads_footer']").count() > 0
        }.getOrDefault(false)

    /**
     * Captures a privacy-safe shape of the currently visible page when the expected
     * list selector is absent. Only tag/ARIA roles and allowlisted test-hook names
     * are returned; rendered text, URLs, hrefs, labels, and message bodies are never read.
     */
    private fun visibleDomShape(marker: Locator): SlackThreadsVisibleDomShape? = runCatching {
        @Suppress("UNCHECKED_CAST")
        val facts = marker.evaluate(
            """
            marker => {
              const isVisible = element => {
                const rect = element.getBoundingClientRect();
                const style = window.getComputedStyle(element);
                return rect.width > 0 && rect.height > 0 &&
                  style.visibility !== "hidden" && style.display !== "none";
              };
              const visible = Array.from(document.querySelectorAll("body *")).filter(isVisible);
              const markerSubtree = [marker, ...marker.querySelectorAll("*")].filter(isVisible);
              const safeToken = value =>
                /^[A-Za-z][A-Za-z0-9_.:-]{0,63}$/.test(value || "") ? value : null;
              const summarize = elements => {
                const roleCounts = {};
                const tagCounts = {};
                const qaValues = new Set();
                const testIdValues = new Set();
                for (const element of elements) {
                  const role = safeToken(element.getAttribute("role"));
                  if (role) roleCounts[role] = (roleCounts[role] || 0) + 1;
                  const tag = element.tagName.toLowerCase();
                  tagCounts[tag] = (tagCounts[tag] || 0) + 1;
                  const qa = safeToken(element.getAttribute("data-qa"));
                  const testId = safeToken(element.getAttribute("data-testid"));
                  if (qa) qaValues.add(qa);
                  if (testId) testIdValues.add(testId);
                }
                return {
                  roleCounts,
                  tagCounts,
                  qaValues: Array.from(qaValues).sort(),
                  testIdValues: Array.from(testIdValues).sort()
                };
              };
              const pageSummary = summarize(visible);
              const markerSummary = summarize(markerSubtree);
              const count = (elements, selector) => elements.filter(element => element.matches(selector)).length;
              const archiveLinks = elements => elements.filter(element =>
                element.tagName === "A" && (element.getAttribute("href") || "").includes("/archives/")
              ).length;
              return {
                markerTagName: marker.tagName.toLowerCase(),
                markerRole: safeToken(marker.getAttribute("role")),
                markerDescendantCount: marker.querySelectorAll("*").length,
                visibleRoleCounts: pageSummary.roleCounts,
                visibleTagCounts: pageSummary.tagCounts,
                visibleDataQaValues: pageSummary.qaValues.slice(0, 40),
                visibleDataTestIdValues: pageSummary.testIdValues.slice(0, 40),
                visibleArchiveLinkCount: archiveLinks(visible),
                visibleChannelIdNodeCount: count(visible, "[data-channel-id]"),
                visibleVirtualListItemCount: count(visible, "[data-qa='virtual-list-item']"),
                markerVisibleRoleCounts: markerSummary.roleCounts,
                markerVisibleTagCounts: markerSummary.tagCounts,
                markerVisibleDataQaValues: markerSummary.qaValues.slice(0, 160),
                markerVisibleDataTestIdValues: markerSummary.testIdValues.slice(0, 80),
                markerVisibleListCount: count(markerSubtree, "[role='list']"),
                markerVisibleListItemCount: count(markerSubtree, "[role='listitem']"),
                markerVisibleVirtualListItemCount: count(markerSubtree, "[data-qa='virtual-list-item']"),
                markerVisibleArchiveLinkCount: archiveLinks(markerSubtree),
                markerVisibleChannelIdNodeCount: count(markerSubtree, "[data-channel-id]")
              };
            }
            """.trimIndent(),
        ) as? Map<String, Any?> ?: return null

        fun int(name: String): Int = (facts[name] as? Number)?.toInt() ?: 0
        fun string(name: String): String? = facts[name] as? String
        fun stringList(name: String): List<String> =
            (facts[name] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
        fun intMap(name: String): Map<String, Int> =
            (facts[name] as? Map<*, *>)?.mapNotNull { (key, value) ->
                val safeKey = key as? String ?: return@mapNotNull null
                val count = (value as? Number)?.toInt() ?: return@mapNotNull null
                safeKey to count
            }?.toMap()?.toSortedMap().orEmpty()

        SlackThreadsVisibleDomShape(
            markerTagName = string("markerTagName"),
            markerRole = string("markerRole"),
            markerDescendantCount = int("markerDescendantCount"),
            visibleRoleCounts = intMap("visibleRoleCounts"),
            visibleTagCounts = intMap("visibleTagCounts"),
            visibleDataQaValues = stringList("visibleDataQaValues"),
            visibleDataTestIdValues = stringList("visibleDataTestIdValues"),
            visibleArchiveLinkCount = int("visibleArchiveLinkCount"),
            visibleChannelIdNodeCount = int("visibleChannelIdNodeCount"),
            visibleVirtualListItemCount = int("visibleVirtualListItemCount"),
            markerVisibleRoleCounts = intMap("markerVisibleRoleCounts"),
            markerVisibleTagCounts = intMap("markerVisibleTagCounts"),
            markerVisibleDataQaValues = stringList("markerVisibleDataQaValues"),
            markerVisibleDataTestIdValues = stringList("markerVisibleDataTestIdValues"),
            markerVisibleListCount = int("markerVisibleListCount"),
            markerVisibleListItemCount = int("markerVisibleListItemCount"),
            markerVisibleVirtualListItemCount = int("markerVisibleVirtualListItemCount"),
            markerVisibleArchiveLinkCount = int("markerVisibleArchiveLinkCount"),
            markerVisibleChannelIdNodeCount = int("markerVisibleChannelIdNodeCount"),
        )
    }.getOrNull()

    /**
     * Finds unread markers in the selected Threads list without scrolling or
     * changing page state. A marker inside a content row applies to that thread.
     * A standalone divider row, or a marker between rows, starts an unread section:
     * every subsequent thread belongs to it. Navigation badges are excluded.
     */
    private fun unreadListRowIndexes(rows: Locator): UnreadMarkerScan {
        val values = runCatching {
            rows.evaluateAll(
                """
                rows => {
                  if (!rows.length) return [[], null];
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
                  const isVisible = element => {
                    const rect = element.getBoundingClientRect();
                    const style = window.getComputedStyle(element);
                    return rect.width > 0 && rect.height > 0 &&
                      style.visibility !== 'hidden' && style.display !== 'none';
                  };
                  const isBefore = (left, right) =>
                    Boolean(left.compareDocumentPosition(right) & Node.DOCUMENT_POSITION_FOLLOWING);
                  const first = rows[0];
                  const last = rows[rows.length - 1];
                  const markers = Array.from(document.querySelectorAll('body *'))
                    .filter(element => isVisible(element) && isUnreadMarker(element));
                  const matched = new Set();
                  let unreadFromRowIndex = null;

                  for (const marker of markers) {
                    if (marker.closest('nav, [role="navigation"], [role="tree"], [role="tablist"]')) continue;
                    const containingRow = rows.findIndex(row => row === marker || row.contains(marker));
                    if (containingRow >= 0) {
                      const row = rows[containingRow];
                      const isStandaloneDivider =
                        !row.querySelector(
                          "a[href*='/archives/'], [data-qa='message_container'], " +
                          "[data-qa='reply_container'] [data-qa='message_input']"
                        );
                      matched.add(containingRow);
                      if (isStandaloneDivider) {
                        // Some Slack captures render the divider as its own listitem.
                        // The divider row is not a thread; unread starts immediately
                        // after it, and continues through every subsequent root group.
                        const followingRow = containingRow + 1;
                        if (followingRow < rows.length &&
                            (unreadFromRowIndex === null || followingRow < unreadFromRowIndex)) {
                          unreadFromRowIndex = followingRow;
                        }
                      }
                      continue;
                    }
                    // Slack's global Unread divider is rendered between list rows
                    // (sometimes through a portal). It starts an unread section:
                    // every rendered row after it is unread, not just the first row.
                    const parentList = first.closest('[role="list"]');
                    const markerList = marker.closest('[role="list"]');
                    if (markerList === parentList && isBefore(marker, first)) {
                      unreadFromRowIndex = 0;
                      continue;
                    }
                    if (!isBefore(first, marker) || !isBefore(marker, last)) continue;
                    const followingRow = rows.findIndex(row => isBefore(marker, row));
                    if (followingRow >= 0 &&
                        (unreadFromRowIndex === null || followingRow < unreadFromRowIndex)) {
                      unreadFromRowIndex = followingRow;
                    }
                  }
                  return [Array.from(matched), unreadFromRowIndex];
                }
                """.trimIndent(),
            ) as? List<*> ?: emptyList<Any>()
        }.getOrDefault(emptyList())
        val rowIndexes = values.getOrNull(0) as? List<*> ?: emptyList<Any>()
        return UnreadMarkerScan(
            rowIndexes = rowIndexes.mapNotNull { (it as? Number)?.toInt() }.toSet(),
            unreadFromRowIndex = (values.getOrNull(1) as? Number)?.toInt(),
        )
    }

    /**
     * A missing Unread divider proves READ only when the rendered list is complete.
     * Slack may virtualize the viewport without publishing a reliable aria-setsize;
     * in that case, require every visible root group to end at its matching composer
     * boundary. A final root/reply group without its composer means the viewport was
     * cut mid-thread, so even earlier groups remain UNKNOWN when no divider exists.
     *
     * If Slack does publish total/position metadata, also require the rendered rows
     * to cover that total and form a contiguous range from the beginning. This is a
     * passive DOM inspection and never scrolls or navigates.
     */
    private fun isCompleteThreadList(
        list: Locator,
        rows: Locator,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): Boolean = runCatching {
        @Suppress("UNCHECKED_CAST")
        val facts = list.evaluate(
            """
            element => {
              const rows = Array.from(element.querySelectorAll("[role='listitem']"));
              const positiveInt = value => {
                const parsed = Number.parseInt(value || "", 10);
                return Number.isInteger(parsed) && parsed > 0 ? parsed : null;
              };
              const expected = [
                element.getAttribute("aria-setsize"),
                element.getAttribute("data-total-count"),
                element.getAttribute("data-item-count"),
                ...rows.map(row => row.getAttribute("aria-setsize"))
              ].map(positiveInt).filter(value => value !== null);
              const hasPositions = rows.length > 0 &&
                rows.every(row => positiveInt(row.getAttribute("aria-posinset")) !== null);
              const positions = hasPositions
                ? rows.map(row => positiveInt(row.getAttribute("aria-posinset")))
                : [];
              const contiguousFromStart = !hasPositions ||
                (positions[0] === 1 && positions.every((value, index) => value === index + 1));
              return {
                renderedRows: rows.length,
                expectedRows: expected.length ? Math.max(...expected) : null,
                contiguousFromStart
              };
            }
            """.trimIndent(),
        ) as? Map<String, Any?> ?: return false
        val renderedRows = (facts["renderedRows"] as? Number)?.toInt() ?: return false
        val expectedRows = (facts["expectedRows"] as? Number)?.toInt()
        val contiguousFromStart = facts["contiguousFromStart"] as? Boolean ?: false
        if ((expectedRows != null && expectedRows > renderedRows) || !contiguousFromStart) return false

        var currentRoot: RootIdentity? = null
        var sawRoot = false
        for (index in 0 until rows.count()) {
            val row = rows.nth(index)
            val root = readRootIdentity(row, currentPageUrl, configuredWorkspaceUrl, selectors)
            if (root != null) {
                // A new root before the previous matching composer proves that the
                // visible window skipped the previous thread's group boundary.
                if (currentRoot != null) return false
                currentRoot = root
                sawRoot = true
                continue
            }

            val composers = row.locator(selectors.replyComposerSelector)
            if (composers.count() > 0) {
                if (currentRoot == null) return false
                val composer = composers.first()
                val composerChannelId = composer.getAttribute(selectors.replyComposerChannelIdAttribute)
                val composerRootTs = composer.getAttribute(selectors.replyComposerRootTimestampAttribute)
                if (composerChannelId != currentRoot.conversationId || composerRootTs != currentRoot.rootMessageTs) {
                    return false
                }
                currentRoot = null
                continue
            }

            if (currentRoot == null && row.locator(selectors.messageContainer).count() > 0) {
                // Message rows before a root indicate a clipped leading thread group.
                return false
            }
        }
        sawRoot && currentRoot == null
    }.getOrDefault(false)

    private fun readRootIdentity(
        row: Locator,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): RootIdentity? = inspectRootIdentity(
        row = row,
        currentPageUrl = currentPageUrl,
        configuredWorkspaceUrl = configuredWorkspaceUrl,
        selectors = selectors,
    ).identity

    private fun inspectRootIdentity(
        row: Locator,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): RootIdentityInspection {
        return try {
        if (row.locator(selectors.messageContainer).count() > 0) {
            return RootIdentityInspection(null, "ROW_HAS_MESSAGE_CONTAINER")
        }
        if (row.locator(selectors.replyComposerSelector).count() > 0) {
            return RootIdentityInspection(null, "ROW_HAS_REPLY_COMPOSER")
        }

        val links = row.locator(selectors.rootLink)
        if (links.count() == 0) return RootIdentityInspection(null, "ROW_HAS_NO_ARCHIVE_LINK")

        val channelNodes = row.locator(selectors.channelIdSelector)
        if (channelNodes.count() == 0) return RootIdentityInspection(null, "ROW_HAS_NO_CHANNEL_ID")

        val channelId = channelNodes.first().getAttribute(selectors.channelIdAttribute)
            ?.takeIf(slackConversationId::matches)
            ?: return RootIdentityInspection(null, "INVALID_CHANNEL_ID")

        val conversationName = runCatching {
            channelNodes.first().innerText().trim().takeIf(String::isNotBlank)
        }.getOrNull()
        var sawUnparseableLink = false
        var sawConversationMismatch = false
        var sawInvalidTimestamp = false
        for (index in 0 until links.count()) {
            val href = links.nth(index).getAttribute("href")
            val parsed = SlackPermalinkResolver.parseCapturedArchiveLink(
                currentPageUrl = currentPageUrl,
                rawHref = href,
                configuredWorkspaceUrl = configuredWorkspaceUrl,
            )
            if (parsed == null) {
                sawUnparseableLink = true
                continue
            }
            if (parsed.conversationId != channelId) {
                sawConversationMismatch = true
                continue
            }
            if (parsed.messageTimestamp.toBigDecimalOrNull() == null) {
                sawInvalidTimestamp = true
                continue
            }
            return RootIdentityInspection(
                RootIdentity(channelId, conversationName, parsed.messageTimestamp, href.orEmpty()),
                "VALID_ROOT_IDENTITY",
            )
        }
        val reason = when {
            sawConversationMismatch -> "ARCHIVE_LINK_CHANNEL_ID_MISMATCH"
            sawInvalidTimestamp -> "INVALID_ROOT_TIMESTAMP"
            sawUnparseableLink -> "ARCHIVE_LINK_UNPARSEABLE"
            else -> "ARCHIVE_LINK_NOT_USABLE"
        }
        RootIdentityInspection(null, reason)
        } catch (_: Exception) {
            RootIdentityInspection(null, "ROOT_IDENTITY_INSPECTION_ERROR")
        }
    }

    private fun readMessage(
        message: Locator,
        expectedConversationId: String,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): SlackThreadMessageSnapshot? = runCatching {
        val messageId = message.getAttribute(selectors.messageIdAttribute)
            ?.takeIf(String::isNotBlank) ?: return null
        if (message.getAttribute(selectors.messageConversationIdAttribute) != expectedConversationId) {
            return null
        }

        val timestampNode = message.locator(selectors.timestampSelector)
        val timestamp = if (timestampNode.count() > 0) {
            timestampNode.first().getAttribute(selectors.timestampAttribute)
        } else {
            null
        }
        if (timestamp != null && timestamp.toBigDecimalOrNull() != messageId.toBigDecimalOrNull()) {
            return null
        }

        val sender = message.locator(selectors.senderNameSelector)
        val senderNode = sender.first()
        val senderId = if (sender.count() > 0) {
            senderNode.getAttribute(selectors.senderIdAttribute)?.takeIf(String::isNotBlank)
        } else {
            null
        }
        val senderName = if (sender.count() > 0) {
            runCatching { senderNode.innerText().trim().takeIf(String::isNotBlank) }.getOrNull()
        } else {
            null
        }
        val textNode = message.locator(selectors.messageTextSelector)
        val text = if (textNode.count() > 0) {
            runCatching { textNode.first().innerText() }.getOrDefault("")
        } else {
            ""
        }
        val permalinkNodes = message.locator(selectors.messagePermalinkSelector)
        val rawPermalink = if (permalinkNodes.count() > 0) {
            permalinkNodes.first().getAttribute("href")
        } else {
            null
        }
        SlackThreadMessageSnapshot(
            messageId = messageId,
            senderId = senderId,
            senderName = senderName,
            sentAt = timestamp,
            text = text,
            permalink = SlackPermalinkResolver.resolve(
                currentPageUrl = currentPageUrl,
                rawHref = rawPermalink,
                expectedConversationId = expectedConversationId,
                expectedMessageTimestamp = messageId,
                configuredWorkspaceUrl = configuredWorkspaceUrl,
            ),
            mentionedUserIds = buildSet {
                val mentions = message.locator(selectors.mentionTargetSelector)
                for (index in 0 until mentions.count()) {
                    mentions.nth(index).getAttribute(selectors.mentionTargetAttribute)
                        ?.takeIf { it.matches(Regex("^U[A-Z0-9]{6,30}$")) }
                        ?.let(::add)
                }
            },
            hasHereMention = HERE_MENTION.containsMatchIn(text),
        )
    }.getOrNull()

    private data class UnreadMarkerScan(
        val rowIndexes: Set<Int>,
        val unreadFromRowIndex: Int?,
    )

    private data class RootIdentity(
        val conversationId: String,
        val conversationName: String?,
        val rootMessageTs: String,
        val rawHref: String,
    )

    private data class RootIdentityInspection(
        val identity: RootIdentity?,
        val rejectionReason: String,
    )

    private data class ThreadsListCandidate(
        val locator: Locator,
        val rows: Locator,
        val usedSemanticRows: Boolean,
        val isComplete: Boolean,
    )

    private data class ThreadGroup(
        val conversationId: String,
        val conversationName: String?,
        val rootMessageTs: String,
        val rootMessagePermalink: String?,
        var unreadMarkerDetected: Boolean = false,
        var hasConfirmedBoundary: Boolean = false,
        val messages: MutableList<SlackThreadMessageSnapshot> = mutableListOf(),
    )
}
