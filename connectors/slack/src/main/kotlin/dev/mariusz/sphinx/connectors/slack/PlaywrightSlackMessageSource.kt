package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.CDPSession
import com.microsoft.playwright.ElementHandle
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.WaitForSelectorState
import dev.mariusz.sphinx.application.MessageSource
import dev.mariusz.sphinx.application.NoOpSlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.domain.IncomingMessage
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.UUID

private val SECTION_ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,128}$")

data class PlaywrightSlackConfig(
    val workspaceName: String,
    val workspaceUrl: String,
    val currentUserId: String,
    val profileDirectory: Path,
    val selectors: SlackDomSelectors,
    /** Operator confirmation that Slack's leave-unseen-messages-unread preference was set manually. */
    val leaveUnseenMessagesUnreadPreferenceConfirmed: Boolean = false,
    /** Optional synthetic HTML fixture used by deterministic tests/local demos only. */
    val mockFixturePath: Path? = null,
    /** Include fixture history on the first scan; never enable this for a live workspace. */
    val emitExistingMessagesOnFirstScan: Boolean = false,
    val cursorFile: Path = profileDirectory.resolveSibling("slack-message-cursor.json"),
    val maxTrackedMessageIdsPerConversation: Int = 1_000,
    val pollIntervalMillis: Long = 60_000,
    val maxConversationsPerCycle: Int = 100,
    val maxMessagesPerConversation: Int = 40,
    val navigationTimeoutMillis: Double = 12_000.0,
    val headless: Boolean = false,
    /**
     * On macOS, launch visible Chromium with Launch Services `open -n -g` and attach over CDP
     * so the browser does not take foreground focus. Opt-in because CDP is lower-fidelity.
     */
    val macOsBackgroundLaunch: Boolean = false,
    /** Explicit team ID when workspaceUrl is a workspace slug/root without /client/{teamId}. */
    val workspaceId: String? = null,
    /**
     * Explicit operator attestation that every conversation in this workspace is currently READ.
     * This permits read-only observation navigation for rows with UNKNOWN state only; visible
     * unread/badge markers still block navigation. It never authorizes sends or reactions.
     */
    val readOnlyNavigationAttestationWorkspaceId: String? = null,
    /** Optional channel route to return to after Slack's sign-in redirect. */
    val initialConversationUrl: String? = null,
    /** Repository-owned capability default; target, composer, allowlist and audit gates remain mandatory. */
    val threadRepliesEnabled: Boolean = true,
) {
    init {
        require(workspaceName.isNotBlank())
        require(workspaceUrl.startsWith("https://")) { "Slack workspaceUrl must use HTTPS" }
        val workspacePathSegments = URI(workspaceUrl).path.orEmpty().split('/').filter(String::isNotBlank)
        require(
            workspacePathSegments.isEmpty() ||
                (workspacePathSegments.size == 2 && workspacePathSegments.first() == "client"),
        ) {
            "Slack workspaceUrl must point to the workspace home, not a conversation route"
        }
        require(currentUserId.isNotBlank()) { "currentUserId must be configured" }
        require(workspaceId == null || workspaceId.matches(Regex("^T[A-Z0-9]{6,30}$"))) {
            "workspaceId must be a Slack team ID such as T0123456789"
        }
        require(
            readOnlyNavigationAttestationWorkspaceId == null ||
                (workspaceId != null && readOnlyNavigationAttestationWorkspaceId == workspaceId),
        ) {
            "readOnlyNavigationAttestationWorkspaceId must exactly match an explicit workspaceId"
        }
        require(initialConversationUrl == null || runCatching {
            val uri = URI(initialConversationUrl)
            val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
            uri.scheme == "https" && uri.host == "app.slack.com" &&
                segments.size == 3 && segments[0] == "client" &&
                segments[1] == (workspaceId ?: Regex("^/client/(T[A-Z0-9]{6,30})(?:/.*)?$")
                    .matchEntire(URI(workspaceUrl).path.orEmpty())?.groupValues?.get(1)) &&
                segments[2].matches(Regex("^[CDG][A-Z0-9]{4,30}$"))
        }.getOrDefault(false)) {
            "initialConversationUrl must be a Slack channel/DM route in the configured workspace"
        }
        require(pollIntervalMillis in 5_000L..3_600_000L) { "pollIntervalMillis must be between 5000 and 3600000 milliseconds (inclusive); got $pollIntervalMillis" }
        require(maxConversationsPerCycle > 0)
        require(maxMessagesPerConversation > 0)
        require(maxTrackedMessageIdsPerConversation >= maxMessagesPerConversation)
        require(!macOsBackgroundLaunch || !headless) {
            "macOsBackgroundLaunch requires headless=false"
        }
        require(!macOsBackgroundLaunch || mockFixturePath == null) {
            "macOsBackgroundLaunch is only supported for a live Slack profile, not a mock fixture"
        }
        selectors.validate()
    }
}

/**
 * Reads Slack through the visible web application only.
 *
 * Every selector is injected from the repository-owned implementation profile,
 * which must be updated only with captured Slack DOM evidence. The source uses a persistent,
 * separately-owned Playwright browser profile and never reads Slack APIs.
 */
class PlaywrightSlackMessageSource(
    private val config: PlaywrightSlackConfig,
    private val onScanError: (Throwable) -> Unit = {},
    private val onScanStarted: () -> Unit = {},
    private val onScanSucceeded: (cursorPersisted: Boolean) -> Unit = {},
    private val diagnostics: SlackDiagnosticLogger = NoOpSlackDiagnosticLogger,
    private val onUsersObserved: suspend (List<SlackMessageSnapshot>) -> Unit = {},
    private val onUserDirectoryEntriesObserved: suspend (List<SlackUserDirectoryEntry>) -> Unit = {},
) : MessageSource, SlackSnapshotReader, SlackConversationHistoryReader, SlackConversationReadStateReader, SlackThreadsViewReader, SlackThreadsNavigationReader, SlackUiMessageSender, SlackUiEmojiReactionSource, SlackUserDirectorySearchReader, AutoCloseable {
    /**
     * Optimistic capability advertisement mode:
     * all provider operations are exposed to MCP even when this workspace's captured selector
     * profile is incomplete. The operation implementations still validate their concrete DOM
     * targets, exact workspace/conversation/member identities, READ evidence and authorization
     * immediately before any side effect. Missing implementation evidence therefore produces
     * an explicit runtime failure instead of hiding the capability from the agent.
     */
    override val supportsManualSend: Boolean
        get() = true

    private val supportsGroupDirectMessageParticipantEvidence: Boolean
        get() = listOf(
            config.selectors.groupDmParticipantsContainerSelector,
            config.selectors.groupDmParticipantsConversationIdAttribute,
            config.selectors.groupDmParticipantsCountAttribute,
            config.selectors.groupDmParticipantMemberSelector,
            config.selectors.groupDmParticipantMemberIdAttribute,
        ).all { !it.isNullOrBlank() }

    override val supportsGroupDirectMessageSend: Boolean
        get() = true

    /** Thread replies are always advertised; exact-root and READ gates remain inside the send path. */
    override val supportsThreadSend: Boolean
        get() = true

    /** Read-state reads are attempted even without a configured selector; missing evidence is UNKNOWN. */
    override val supportsConversationReadState: Boolean
        get() = true

    /** Reaction operations are exposed; missing selectors or READ proof fail at the operation boundary. */
    override val supportsEmojiReactions: Boolean
        get() = true

    override val sourceName: String = "slack-playwright"

    override val sourceMode: String
        get() = if (config.mockFixturePath != null) "MOCK" else "LIVE"

    private val browserDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "sphinx-slack-playwright").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    private var playwright: Playwright? = null
    private var attachedBrowser: Browser? = null
    private var browserCdpSession: CDPSession? = null
    private var context: BrowserContext? = null
    private var page: Page? = null
    private var guardedPopupPage: Page? = null
    @Volatile private var scanInProgress: Boolean = false
    @Volatile private var currentScanTraceId: String? = null
    // Accessed only on browserDispatcher. Records routes visited by the current watcher scan
    // so route restoration never overwrites a route changed by another actor.
    private val scanNavigatedConversationIds = linkedSetOf<String>()
    // Keep an offline fixture's DOM state across observation scans. Reloading it on
    // every scan would erase simulated UI effects (and make post-click verification
    // inspect a freshly reset document instead of the page that received the click).
    private var mockFixtureLoadedPage: Page? = null
    // window.name survives navigation and app restarts, allowing the watcher to
    // recover its own tab without ever selecting an operator-owned Slack tab.
    private val watcherPageMarker = "sphinx-slack-watcher:${config.workspaceId ?: URI(config.workspaceUrl).path.orEmpty()}"

    /**
     * Fair FIFO operation queue shared by every source instance targeting the same persistent
     * browser profile. MCP sessions created for different agents reuse this queue, so browser
     * navigation, scans, searches, sends, thread replies and reactions wait their turn rather
     * than interleaving UI operations or racing over the active composer.
     */
    private val profileOperationQueue = sharedProfileOperationQueue(config.profileDirectory)
    private val watcherStartedAt = Instant.now()

    fun observeSnapshots(): Flow<SlackMessageSnapshot> = flow {
        while (currentCoroutineContext().isActive) {
            try {
                scanAndEmit { emit(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportScanError(error)
            }
            delay(config.pollIntervalMillis)
        }
    }

    /**
     * Runs a scan immediately, without waiting for the next scheduled tick.
     * Concurrent watcher/manual calls for this profile are serialized through
     * the same FIFO queue and share the durable cursor.
     */
    suspend fun refreshNow(onMessage: suspend (SlackMessageSnapshot) -> Unit) {
        try {
            scanAndEmit(onMessage)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            reportScanError(error)
            throw error
        }
    }

    /**
     * Runs an on-demand read without passing messages into the intake pipeline.
     *
     * This path deliberately does not modify the durable watcher cursor and does not call
     * SlackIntakeService/Manul. The same profile operation queue prevents concurrent Playwright navigation.
     */
    override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> =
        readSnapshotsNow(UUID.randomUUID().toString())

    override suspend fun readSnapshotsNow(traceId: String): List<SlackMessageSnapshot> =
        readSnapshotObservationNow(traceId).snapshots

    override val supportsTargetedConversationHistory: Boolean
        get() = true

    override suspend fun readConversationHistoryNow(
        conversationId: String,
        traceId: String,
    ): SlackConversationHistoryObservation? {
        require(isValidConversationId(conversationId)) { "INVALID_CONVERSATION_ID" }
        require(traceId.isNotBlank()) { "traceId must not be blank" }
        if (config.mockFixturePath != null) return null

        return profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                val activePage = ensureBrowser(traceId)
                val workspaceId = config.workspaceId ?: extractSlackWorkspaceId(config.workspaceUrl)
                    ?: throw IllegalStateException("SLACK_WORKSPACE_ID_UNAVAILABLE")
                if (!isConfiguredWorkspacePage(activePage.url())) {
                    throw IllegalStateException("NOT_CONFIGURED_WORKSPACE")
                }
                val selectors = config.selectors
                require(!selectors.messageConversationIdAttribute.isNullOrBlank()) {
                    "MESSAGE_CONVERSATION_ID_EVIDENCE_REQUIRED"
                }
                val row = activePage.locator(
                    selectors.conversationItems + "[" + selectors.conversationIdAttribute + "='" + conversationId + "']",
                )
                require(row.count() == 1) {
                    if (row.count() == 0) "CONVERSATION_NOT_FOUND" else "AMBIGUOUS_CONVERSATION_SELECTOR"
                }
                val item = row.first()
                val kindText = item.getAttribute(selectors.conversationKindAttribute)
                    ?.takeIf(String::isNotBlank) ?: throw IllegalStateException("MISSING_CONVERSATION_KIND")
                val target = SlackConversationTarget(
                    id = conversationId,
                    name = runCatching { item.innerText().trim() }.getOrDefault(conversationId),
                    kind = parseConversationKind(kindText),
                    hasHref = item.getAttribute("href") != null,
                    readState = conversationReadState(item, selectors),
                    isStarred = explicitConversationStarredState(item, selectors),
                    sectionId = explicitConversationSectionId(item, selectors),
                )
                require(mayNavigateToConversation(item, selectors)) {
                    "CONVERSATION_READ_STATE_NOT_CONFIRMED_FOR_HISTORY_SCROLL"
                }
                val opened = activateLiveConversation(traceId, activePage, item, target, workspaceId)
                require(opened && currentSlackConversationId(activePage.url(), workspaceId) == conversationId) {
                    "CONVERSATION_NAVIGATION_BLOCKED_OR_ROUTE_MISMATCH"
                }
                val title = activePage.locator(selectors.conversationTitle)
                val conversationName = if (title.count() == 1) {
                    runCatching { title.first().innerText().trim() }.getOrDefault(target.name)
                        .ifBlank { target.name }
                } else target.name

                // The route change can settle before Slack finishes rendering the new message list.
                activePage.waitForTimeout(700.0)
                val scrollRootResolution = SlackHistoryScrollSupport.resolveRoot(activePage)
                val scrollRoot = scrollRootResolution.root
                    ?: throw IllegalStateException(scrollRootResolution.failureCode ?: "HISTORY_SCROLL_CONTAINER_NOT_FOUND")

                val args = mapOf(
                    "conversationId" to conversationId,
                    "messageContainers" to selectors.messageContainers,
                    "messageConversationIdAttribute" to selectors.messageConversationIdAttribute,
                    "messageIdAttribute" to selectors.messageIdAttribute,
                    "messageText" to selectors.messageText,
                    "senderName" to selectors.senderName,
                    "senderIdSelector" to selectors.senderIdSelector,
                    "senderIdAttribute" to selectors.senderIdAttribute,
                    "timestampSelector" to selectors.timestampSelector,
                    "timestampAttribute" to selectors.timestampAttribute,
                    "permalinkSelector" to selectors.permalinkSelector,
                    "threadRootAttribute" to selectors.threadRootAttribute,
                    "mentionTargetSelector" to selectors.mentionTargetSelector,
                    "mentionTargetAttribute" to selectors.mentionTargetAttribute,
                )
                val script = """
                    (scroller, arg) => {
                      const current = [...scroller.querySelectorAll(arg.messageContainers)].filter(el =>
                        !arg.messageConversationIdAttribute ||
                        el.getAttribute(arg.messageConversationIdAttribute) === arg.conversationId
                      );
                      const paneRect = scroller.getBoundingClientRect();
                      const isInPaneViewport = el => {
                        const style = getComputedStyle(el);
                        if (style.display === "none" || style.visibility === "hidden") return false;
                        const rect = el.getBoundingClientRect();
                        return rect.width > 0 && rect.height > 0 &&
                          rect.bottom > paneRect.top && rect.top < paneRect.bottom &&
                          rect.right > paneRect.left && rect.left < paneRect.right;
                      };
                      const read = (root, selector) => selector ? root.querySelector(selector) : null;
                      const values = current.map(el => {
                        const sender = read(el, arg.senderIdSelector);
                        const timestamp = read(el, arg.timestampSelector);
                        const text = read(el, arg.messageText);
                        const name = read(el, arg.senderName);
                        const permalink = read(el, arg.permalinkSelector);
                        const mentions = arg.mentionTargetSelector
                          ? [...el.querySelectorAll(arg.mentionTargetSelector)].map(n => n.getAttribute(arg.mentionTargetAttribute)).filter(Boolean)
                          : [];
                        return {
                          id: el.getAttribute(arg.messageIdAttribute),
                          senderId: sender?.getAttribute(arg.senderIdAttribute) ?? null,
                          senderName: name?.innerText?.trim() ?? "",
                          timestamp: timestamp?.getAttribute(arg.timestampAttribute) ?? null,
                          text: text?.innerText?.trim() ?? "",
                          permalink: permalink?.getAttribute("href") ?? null,
                          threadRoot: arg.threadRootAttribute ? el.getAttribute(arg.threadRootAttribute) : null,
                          mentions
                        };
                      });
                      const visibleMessageIds = current
                        .filter(isInPaneViewport)
                        .map(el => el.getAttribute(arg.messageIdAttribute))
                        .filter(Boolean);
                      const top = scroller.scrollTop;
                      const height = scroller.clientHeight;
                      const before = scroller.scrollHeight;
                      if (top > 1) scroller.scrollTop = Math.max(0, top - Math.max(200, height * 0.75));
                      return JSON.stringify({
                        messages: values,
                        visibleMessageIds,
                        top,
                        height,
                        scrollHeight: before,
                        nextTop: scroller.scrollTop
                      });
                    }
                """.trimIndent()
                val captured = linkedMapOf<String, SlackMessageSnapshot>()
                var reachedStart = false
                var iterations = 0
                var initialVisibleMessageCount: Int? = null
                var initialScrollTop: Double? = null
                var initialScrollHeight: Double? = null
                var initialVisibleMessageIds: List<String> = emptyList()
                var viewportRestored = false
                var viewportRestoreFailure: String? = null
                try {
                    while (iterations < 120 && captured.size < 10_000) {
                    val raw = scrollRoot.evaluate(script, args) as? String
                        ?: throw IllegalStateException("SLACK_HISTORY_DOM_CAPTURE_FAILED")
                    val payload = Json.parseToJsonElement(raw).jsonObject
                    val error = payload["error"]?.jsonPrimitive?.contentOrNull
                    if (error != null) throw IllegalStateException(error)
                    val top = payload["top"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                    val nextTop = payload["nextTop"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: top
                    val scrollHeight = payload["scrollHeight"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
                    if (initialScrollTop == null) {
                        initialScrollTop = top
                        initialScrollHeight = scrollHeight
                        initialVisibleMessageIds = payload["visibleMessageIds"]?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            .orEmpty()
                    }
                    val messages = payload["messages"]?.jsonArray ?: JsonArray(emptyList())
                    for (entry in messages) {
                        val value = entry.jsonObject
                        fun field(name: String): String? =
                            runCatching { value[name]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf(String::isNotBlank)
                        val messageId = field("id")?.takeIf(::isValidMessageId) ?: continue
                        val senderId = field("senderId") ?: continue
                        val sentAt = field("timestamp")?.let(::parseSlackTimestamp) ?: continue
                        val text = field("text") ?: continue
                        if (text.isBlank()) continue
                        val rawPermalink = field("permalink")
                        val permalink = rawPermalink?.let {
                            SlackPermalinkResolver.resolve(
                                currentPageUrl = activePage.url(),
                                rawHref = it,
                                expectedConversationId = conversationId,
                                expectedMessageTimestamp = messageId,
                            )
                        }
                        val mentions = value["mentions"]?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            ?.toSet().orEmpty()
                        captured.putIfAbsent(
                            messageId,
                            SlackMessageSnapshot(
                                workspaceName = config.workspaceName,
                                workspaceUrl = config.workspaceUrl,
                                conversationId = conversationId,
                                conversationName = conversationName,
                                conversationKind = target.kind,
                                messageTs = messageId,
                                senderId = senderId,
                                senderDisplayName = field("senderName") ?: "Unknown sender",
                                senderUsername = null,
                                text = text,
                                sentAt = sentAt,
                                collectedAt = Instant.now(),
                                permalink = permalink,
                                threadRootTs = field("threadRoot"),
                                threadContextText = null,
                                threadMessages = emptyList(),
                                mentionedUserIds = mentions,
                                hasHereMention = HERE_MENTION.containsMatchIn(text),
                                attachments = emptyList(),
                                traceId = traceId,
                                sourceMode = "LIVE",
                                conversationReadState = target.readState,
                                conversationIsStarred = target.isStarred,
                                conversationSectionId = target.sectionId,
                            ),
                        )
                    }
                    if (initialVisibleMessageCount == null) {
                        initialVisibleMessageCount = captured.size
                    }
                    if (top <= 1.0) {
                        reachedStart = true
                        break
                    }
                    if (nextTop >= top - 1.0) break
                    iterations += 1
                    activePage.waitForTimeout(350.0)
                    }
                } finally {
                    val originalTop = initialScrollTop
                    val originalHeight = initialScrollHeight
                    if (originalTop != null && originalHeight != null) {
                        val sameConversationStillOpen =
                            currentSlackConversationId(activePage.url(), workspaceId) == conversationId &&
                                activeConversationKind(activePage, conversationId) == target.kind
                        if (!sameConversationStillOpen) {
                            viewportRestoreFailure = "HISTORY_SCROLL_ROUTE_CHANGED_BEFORE_RESTORE"
                        } else {
                            viewportRestored = SlackHistoryScrollSupport.restoreViewport(
                                page = activePage,
                                root = scrollRoot,
                                initialScrollTop = originalTop,
                                initialScrollHeight = originalHeight,
                                conversationId = conversationId,
                                messageContainersSelector = selectors.messageContainers,
                                messageConversationIdAttribute = selectors.messageConversationIdAttribute,
                                messageIdAttribute = selectors.messageIdAttribute,
                                initialVisibleMessageIds = initialVisibleMessageIds,
                            )
                            if (!viewportRestored) {
                                viewportRestoreFailure = "HISTORY_SCROLL_VIEWPORT_RESTORE_FAILED"
                            }
                        }
                    }
                }
                if (viewportRestoreFailure != null) {
                    throw IllegalStateException(viewportRestoreFailure)
                }
                emitDiagnostic(
                    traceId = traceId,
                    stage = "CONVERSATION_HISTORY_BACKFILL",
                    outcome = if (reachedStart) "SUCCEEDED" else "PARTIAL",
                    conversationId = conversationId,
                    messageCount = captured.size,
                    reasonCode = if (reachedStart) "REACHED_CONVERSATION_START" else "HISTORY_SCROLL_LIMIT_OR_NO_PROGRESS",
                )
                SlackConversationHistoryObservation(
                    snapshots = captured.values.sortedBy { it.sentAt },
                    reachedConversationStart = reachedStart,
                    scrollIterations = iterations,
                    initialVisibleMessageCount = initialVisibleMessageCount ?: captured.size,
                )
            }
        }
    }

    override val supportsUserDirectorySearch: Boolean
        get() = config.selectors.userSearch?.let { selectors ->
            runCatching { selectors.validate() }.isSuccess
        } == true

    /**
     * Search the captured Slack people-search UI without opening a conversation.
     * The configured result selector must target people rows only; every returned
     * member ID is read from its captured provider-ID attribute.
     */
    override suspend fun searchUsersNow(query: String, traceId: String): List<SlackUserDirectoryEntry> {
        require(query.isNotBlank()) { "SLACK_USER_SEARCH_QUERY_EMPTY" }
        require(traceId.isNotBlank()) { "traceId must not be blank" }
        val searchSelectors = config.selectors.userSearch
            ?: throw IllegalStateException("SLACK_USER_SEARCH_SELECTORS_NOT_CONFIGURED")
        searchSelectors.validate()
        return profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                val activePage = ensureBrowser(traceId)
                val workspaceId = config.workspaceId ?: (
                    if (config.mockFixturePath != null) {
                        extractMockWorkspaceId(config.workspaceUrl)
                    } else {
                        extractSlackWorkspaceId(config.workspaceUrl)
                    }
                ) ?: throw IllegalStateException("SLACK_WORKSPACE_ID_UNAVAILABLE")
                val workspaceMatches = if (config.mockFixturePath != null) {
                    extractMockWorkspaceId(config.workspaceUrl) == workspaceId
                } else {
                    isConfiguredWorkspacePage(activePage.url())
                }
                require(workspaceMatches) {
                    "SLACK_USER_SEARCH_WRONG_WORKSPACE"
                }
                val originalConversationId = currentConversationIdForSend(
                    activePage,
                    workspaceId,
                    if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                )

                // Preferred route: Direct messages "+" -> New message -> To recipient menu.
                // This search queries workspace people while typing and never submits a
                // general Slack search. The global top-bar contextual suggestions remain a
                // secondary route below.
                val recipientResults = searchUsersInNewMessageComposer(
                    page = activePage,
                    selectors = searchSelectors,
                    workspaceId = workspaceId,
                    query = query,
                    traceId = traceId,
                )
                if (recipientResults.isNotEmpty()) {
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "USER_SEARCH_NEW_MESSAGE_RECIPIENTS",
                        outcome = "SUCCEEDED",
                        reasonCode = null,
                    )
                    return@withContext recipientResults
                }

                val results = try {
                    val trigger = activePage.locator(searchSelectors.searchTriggerSelector)
                    require(trigger.count() == 1 && trigger.first().isVisible) {
                        "SLACK_USER_SEARCH_TRIGGER_NOT_UNIQUE_OR_VISIBLE"
                    }
                    trigger.first().click()
                    val input = activePage.locator(searchSelectors.searchInputSelector)
                    require(input.count() == 1) { "SLACK_USER_SEARCH_INPUT_NOT_UNIQUE" }
                    input.first().waitFor(
                        Locator.WaitForOptions()
                            .setState(WaitForSelectorState.VISIBLE)
                            .setTimeout(config.navigationTimeoutMillis),
                    )
                    input.first().fill(query)
                    // Slack's global search control is contenteditable in some builds,
                    // while Playwright inputValue() supports only native input elements.
                    val appliedQuery = runCatching { input.first().inputValue() }
                        .getOrElse { runCatching { input.first().innerText() }.getOrDefault("") }
                    require(appliedQuery.trim() == query.trim()) {
                        "SLACK_USER_SEARCH_QUERY_NOT_APPLIED"
                    }

                    // Read the live contextual suggestions while typing. Pressing Enter
                    // submits a global search for messages/files/channels and can omit people
                    // who have never interacted with the workspace operator.
                    val rows = activePage.locator(searchSelectors.userResultItemsSelector)
                    waitForVisiblePeopleSearchResults(rows)
                    val visibleRowCount = (0 until rows.count().coerceAtMost(100)).count { index ->
                        runCatching { rows.nth(index).isVisible }.getOrDefault(false)
                    }
                    if (visibleRowCount == 0) {
                        emitDiagnostic(
                            traceId = traceId,
                            stage = "USER_SEARCH_PEOPLE_RESULTS",
                            outcome = "NOT_FOUND",
                            reasonCode = "NO_MATCHING_PEOPLE_RESULTS",
                        )
                        return@withContext emptyList()
                    }
                    val now = Instant.now()
                    val idBackedEntries = buildList {
                        for (index in 0 until rows.count().coerceAtMost(100)) {
                            val row = rows.nth(index)
                            if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                            // Slack may put data-member-id on the result, an ancestor, or
                            // a nested identity node. Only a single canonical ID in the
                            // smallest matching result subtree is accepted.
                            val userId = findUserIdOnResultOrAncestors(row, searchSelectors.userIdAttribute)
                                ?: continue
                            fun readField(selector: String?): String? {
                                if (selector == null) return null
                                val field = row.locator(selector)
                                if (field.count() != 1) return null
                                return runCatching { field.first().innerText().trim() }
                                    .getOrNull()?.takeIf(String::isNotBlank)
                            }
                            add(
                                SlackUserDirectoryEntry(
                                    workspaceId = workspaceId,
                                    userId = userId,
                                    displayName = readField(searchSelectors.displayNameSelector),
                                    realName = readField(searchSelectors.realNameSelector),
                                    username = readField(searchSelectors.usernameSelector)?.removePrefix("@"),
                                    firstSeenAt = now,
                                    lastSeenAt = now,
                                    updatedAt = now,
                                ),
                            )
                        }
                    }.distinctBy { it.userId }

                    if (idBackedEntries.isNotEmpty()) {
                        idBackedEntries
                    } else {
                        // Some Slack People result rows expose the exact name but
                        // omit data-member-id from the search DOM. Resolve the ID from the
                        // opened 1:1 DM header instead of treating the person as absent.
                        // This only clicks one exact visible name match; the canonical ID is
                        // accepted only after the resulting DM proves its peer in the DOM.
                        val visiblePeopleRows = buildList {
                            for (index in 0 until rows.count().coerceAtMost(100)) {
                                val row = rows.nth(index)
                                if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                                val label = runCatching { row.innerText().trim() }.getOrDefault("")
                                if (label.isNotBlank()) add(row to label)
                            }
                        }
                        val exactNameRows = visiblePeopleRows.filter { (_, label) ->
                            normalizeSlackSearchLabel(label) == normalizeSlackSearchLabel(query)
                        }
                        val navigationCandidates = when {
                            // For a canonical ID query, the sole result is only a navigation
                            // candidate; the resulting DM header must prove this exact ID.
                            SlackUserIdFormat.isValid(query) ->
                                visiblePeopleRows.singleOrNull()?.let(::listOf).orEmpty()
                            exactNameRows.size == 1 -> exactNameRows
                            // A People search by username can return one person whose visible
                            // primary label is their display name. The search page has already
                            // applied the query; accept only its unique result and still require
                            // canonical peer-ID proof from the opened DM header.
                            exactNameRows.isEmpty() && visiblePeopleRows.size == 1 -> visiblePeopleRows
                            else -> emptyList()
                        }
                        val (resultRow, label) = navigationCandidates.singleOrNull() ?: return@withContext emptyList()
                        val openAction = searchSelectors.openDirectMessageSelector
                            ?.let { resultRow.locator(it) } ?: resultRow
                        if (openAction.count() != 1 ||
                            !runCatching { openAction.first().isVisible && openAction.first().isEnabled }
                                .getOrDefault(false)
                        ) {
                            return@withContext emptyList()
                        }
                        // A single navigation click; no message is sent by this discovery path.
                        openAction.first().click()
                        val deadline = System.nanoTime() +
                            (config.navigationTimeoutMillis * 1_000_000).toLong()
                        var resolvedPeer: Pair<String, String?>? = null
                        var resolvedConversationId: String? = null
                        while (System.nanoTime() < deadline) {
                            val route = currentConversationIdForSend(
                                activePage,
                                workspaceId,
                                if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                            )
                            if (route != null && route != originalConversationId &&
                                route.startsWith("D") &&
                                activeConversationKind(activePage, route) == ConversationKind.DIRECT_MESSAGE &&
                                activeConversationIsRead(activePage, route)
                            ) {
                                val peer = activeDirectMessagePeer(activePage, route)
                                if (peer != null && SlackUserIdFormat.isValid(peer.first)) {
                                    resolvedPeer = peer
                                    resolvedConversationId = route
                                    break
                                }
                            }
                            activePage.waitForTimeout(50.0)
                        }
                        val peer = resolvedPeer
                        val conversationId = resolvedConversationId
                        val expectedUserId = query.takeIf(SlackUserIdFormat::isValid)
                        if (peer == null || conversationId == null ||
                            (expectedUserId != null && peer.first != expectedUserId) ||
                            (config.mockFixturePath == null && !isConfiguredWorkspacePage(activePage.url()))
                        ) {
                            emitDiagnostic(
                                traceId = traceId,
                                stage = "USER_SEARCH_IDENTITY_DISCOVERY",
                                outcome = "FAILED",
                                reasonCode = "EXACT_NAME_RESULT_DID_NOT_OPEN_VERIFIED_DM",
                            )
                            emptyList()
                        } else {
                            emitDiagnostic(
                                traceId = traceId,
                                stage = "USER_SEARCH_IDENTITY_DISCOVERY",
                                outcome = "SUCCEEDED",
                                conversationId = conversationId,
                            )
                            listOf(
                                SlackUserDirectoryEntry(
                                    workspaceId = workspaceId,
                                    userId = peer.first,
                                    displayName = label,
                                    username = query.trim().removePrefix("@").takeIf { query.trim().startsWith("@") },
                                    firstSeenAt = now,
                                    lastSeenAt = now,
                                    updatedAt = now,
                                ),
                            )
                        }
                    }
                } finally {
                    val currentConversationId = currentConversationIdForSend(
                        activePage,
                        workspaceId,
                        if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                    )
                    // Keep a successfully resolved DM open for the subsequent send. Escape
                    // only dismisses the search UI when discovery did not navigate.
                    if (currentConversationId == originalConversationId) {
                        runCatching { activePage.keyboard().press("Escape") }
                    }
                }
                val currentConversationId = currentConversationIdForSend(
                    activePage,
                    workspaceId,
                    if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                )
                if (currentConversationId != originalConversationId && results.isEmpty()) {
                    throw IllegalStateException("SLACK_USER_SEARCH_NAVIGATION_UNVERIFIED")
                }
                results
            }
        }
    }

    private fun normalizeSlackSearchLabel(value: String): String =
        value.trim().removePrefix("@").lowercase().replace(Regex("\\s+"), " ")

    /**
     * Slack autocomplete is asynchronous. Wait briefly for the first visible People
     * result instead of sampling the DOM after an arbitrary fixed 500 ms delay.
     * A timeout is a legitimate empty search result; identity is still validated below.
     */
    private fun clickUniqueVisibleExactText(
        page: Page,
        exactText: String,
        timeoutMillis: Double,
        failureCode: String,
    ) {
        val candidates = page.getByText(exactText, Page.GetByTextOptions().setExact(true))
        val deadline = System.nanoTime() + (timeoutMillis * 1_000_000).toLong()
        while (System.nanoTime() < deadline) {
            val visible = buildList {
                for (index in 0 until candidates.count().coerceAtMost(20)) {
                    val candidate = candidates.nth(index)
                    if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
                }
            }
            if (visible.size == 1) {
                visible.single().click()
                return
            }
            check(visible.isEmpty()) { "SLACK_USER_SEARCH_PEOPLE_FILTER_AMBIGUOUS" }
            page.waitForTimeout(50.0)
        }
        throw IllegalStateException(failureCode)
    }

    private fun uniqueVisibleEnabledAction(
        page: Page,
        preferredSelector: String,
    ): Locator? {
        fun uniqueVisible(selector: String): Locator? {
            val matches = page.locator(selector)
            val visible = (0 until matches.count().coerceAtMost(10))
                .map { matches.nth(it) }
                .filter { runCatching { it.isVisible && it.isEnabled }.getOrDefault(false) }
            return visible.singleOrNull()
        }

        val configured = page.locator(preferredSelector)
        val configuredCount = (0 until configured.count().coerceAtMost(10))
            .map { configured.nth(it) }
            .count { runCatching { it.isVisible && it.isEnabled }.getOrDefault(false) }
        if (configuredCount == 1) return uniqueVisible(preferredSelector)
        if (configuredCount > 1) return null

        // Some Slack builds surface the same action as the upper-left compose button
        // instead of the plus next to the Direct messages section.
        return uniqueVisible("[data-qa='compose_button'], button[aria-label*='New message']")
    }

    private fun uniqueVisibleRecipientInput(
        page: Page,
        preferredSelector: String,
    ): Locator? {
        fun find(selector: String): Locator? {
            val matches = page.locator(selector)
            val visible = (0 until matches.count().coerceAtMost(10))
                .map { matches.nth(it) }
                .filter { runCatching { it.isVisible && it.isEnabled }.getOrDefault(false) }
            return visible.singleOrNull()
        }

        val configured = find(preferredSelector)
        if (configured != null) return configured
        return find("input[placeholder*='@somebody'], [role='combobox']")
    }

    private fun searchUsersInNewMessageComposer(
        page: Page,
        selectors: SlackUserSearchDomSelectors,
        workspaceId: String,
        query: String,
        traceId: String,
    ): List<SlackUserDirectoryEntry> {
        val buttonSelector = selectors.newMessageButtonSelector ?: return emptyList()
        val inputSelector = selectors.newMessageRecipientInputSelector ?: return emptyList()
        val resultSelector = selectors.newMessageRecipientResultItemsSelector ?: return emptyList()
        val idAttribute = selectors.newMessageRecipientUserIdAttribute ?: return emptyList()

        return try {
            val input = uniqueVisibleRecipientInput(page, inputSelector)
                ?: run {
                    val button = uniqueVisibleEnabledAction(
                        page = page,
                        preferredSelector = buttonSelector,
                    ) ?: return emptyList()
                    button.click()
                    uniqueVisibleRecipientInput(page, inputSelector)
                        ?: throw IllegalStateException("SLACK_NEW_MESSAGE_RECIPIENT_INPUT_NOT_UNIQUE")
                }
            input.waitFor(
                Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout(config.navigationTimeoutMillis),
            )
            input.fill(query)
            val appliedQuery = runCatching { input.inputValue() }
                .getOrElse { runCatching { input.innerText() }.getOrDefault("") }
            require(appliedQuery.trim() == query.trim()) {
                "SLACK_NEW_MESSAGE_RECIPIENT_QUERY_NOT_APPLIED"
            }

            val rows = page.locator(resultSelector)
            waitForVisiblePeopleSearchResults(rows)
            val now = Instant.now()
            buildList {
                for (index in 0 until rows.count().coerceAtMost(100)) {
                    val row = rows.nth(index)
                    if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                    val userId = findUserIdOnResultOrAncestors(row, idAttribute) ?: continue
                    fun field(selector: String?): String? {
                        if (selector == null) return null
                        val match = row.locator(selector)
                        if (match.count() != 1) return null
                        return runCatching { match.first().innerText().trim() }
                            .getOrNull()?.takeIf(String::isNotBlank)
                    }
                    add(
                        SlackUserDirectoryEntry(
                            workspaceId = workspaceId,
                            userId = userId,
                            displayName = field(selectors.displayNameSelector),
                            realName = field(selectors.realNameSelector),
                            username = field(selectors.usernameSelector)?.removePrefix("@"),
                            firstSeenAt = now,
                            lastSeenAt = now,
                            updatedAt = now,
                        ),
                    )
                }
            }.distinctBy { it.userId }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "USER_SEARCH_NEW_MESSAGE_RECIPIENTS",
                outcome = "FAILED",
                reasonCode = error.message?.takeIf { it.matches(Regex("^[A-Z0-9_]{1,80}$")) }
                    ?: "NEW_MESSAGE_RECIPIENT_SEARCH_FAILED",
            )
            emptyList()
        }
    }

    private fun waitForVisiblePeopleSearchResults(rows: Locator) {
        runCatching {
            rows.first().waitFor(
                Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout(minOf(config.navigationTimeoutMillis, 5_000.0)),
            )
        }
    }

    /**
     * Resolve the provider ID from the result node or its closest containing suggestion
     * element. Slack's autocomplete puts the visible member name in a nested span while
     * the stable data-member-id is attached to an ancestor. Never derive identity from text.
     */
    private fun findUserIdOnResultOrAncestors(result: Locator, attribute: String): String? {
        if (!attribute.matches(Regex("^[A-Za-z_:][A-Za-z0-9_.:-]*$"))) return null
        var current = result
        for (depth in 0..10) {
            val directId = runCatching { current.getAttribute(attribute) }
                .getOrNull()
                ?.takeIf(SlackUserIdFormat::isValid)
            if (directId != null) return directId

            val descendants = current.locator("[$attribute]")
            val descendantIds = buildList {
                for (index in 0 until descendants.count().coerceAtMost(20)) {
                    descendants.nth(index).getAttribute(attribute)
                        ?.takeIf(SlackUserIdFormat::isValid)
                        ?.let(::add)
                }
            }.distinct()
            if (descendantIds.size == 1) return descendantIds.single()
            if (descendantIds.size > 1) return null

            val parent = current.locator("xpath=..")
            if (runCatching { parent.count() }.getOrDefault(0) == 0) return null
            current = parent
        }
        return null
    }

    override suspend fun readSnapshotObservationNow(traceId: String): SlackSnapshotObservation {
        require(traceId.isNotBlank()) { "traceId must not be blank" }
        val startedAt = System.nanoTime()
        reportScanStarted()
        emitDiagnostic(traceId, "OBSERVATION_SCAN_STARTED", "STARTED")
        return try {
            val scan = profileOperationQueue.withLock {
                withContext(browserDispatcher) { scanOnce(traceId) }
            }
            reportScanSucceeded(cursorPersisted = false)
            try {
                onUsersObserved(scan.messages)
                onUserDirectoryEntriesObserved(profileOperationQueue.withLock { withContext(browserDispatcher) { readVisibleDirectMessagePeerEntries() } })
            } catch (indexError: CancellationException) {
                throw indexError
            } catch (indexError: Exception) {
                emitDiagnostic(
                    traceId = traceId,
                    stage = "USER_DIRECTORY_INDEX_FAILED",
                    outcome = "DEGRADED",
                    reasonCode = indexError::class.simpleName ?: "UNKNOWN_ERROR",
                )
            }
            emitDiagnostic(
                traceId = traceId,
                stage = "OBSERVATION_SCAN_COMPLETED",
                outcome = "SUCCEEDED",
                conversationCount = scan.conversationIds.size,
                messageCount = scan.messages.size,
                cursorPersisted = false,
                durationMillis = elapsedMillis(startedAt),
            )
            SlackSnapshotObservation(
                snapshots = scan.messages,
                discoveredConversationIds = scan.discoveredConversationIds,
                observedConversationIds = scan.conversationIds,
                blockedConversationReasons = scan.blockedConversationReasons,
                globalBlockReason = scan.globalBlockReason,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "OBSERVATION_SCAN_FAILED",
                outcome = "FAILED",
                reasonCode = error::class.simpleName ?: "UNKNOWN_ERROR",
                durationMillis = elapsedMillis(startedAt),
            )
            reportScanError(error)
            throw error
        }
    }

    /**
     * Index exact one-to-one DM peers from visible sidebar rows. The member ID is read
     * only through the explicitly captured peer selector; group-DM rows are excluded.
     */
    private fun readVisibleDirectMessagePeerEntries(): List<SlackUserDirectoryEntry> {
        val selectors = config.selectors
        val peerSelector = selectors.directMessageSidebarPeerSelector ?: return emptyList()
        val peerIdAttribute = selectors.directMessageSidebarPeerMemberIdAttribute ?: return emptyList()
        val workspaceId = config.workspaceId ?: extractSlackWorkspaceId(config.workspaceUrl) ?: return emptyList()
        val activePage = page?.takeIf { runCatching { !it.isClosed }.getOrDefault(false) } ?: return emptyList()
        val rows = activePage.locator(selectors.conversationItems)
        val now = Instant.now()
        return buildList {
            for (index in 0 until rows.count()) {
                val row = rows.nth(index)
                if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                val kind = row.getAttribute(selectors.conversationKindAttribute)
                    ?.let { runCatching { parseConversationKind(it) }.getOrNull() }
                if (kind != ConversationKind.DIRECT_MESSAGE) continue
                val members = row.locator(peerSelector)
                if (members.count() != 1) continue
                val userId = members.first().getAttribute(peerIdAttribute)
                    ?.takeIf(SlackUserIdFormat::isValid) ?: continue
                val displayName = runCatching { row.innerText().trim() }
                    .getOrNull()?.takeIf(String::isNotBlank)
                add(
                    SlackUserDirectoryEntry(
                        workspaceId = workspaceId,
                        userId = userId,
                        displayName = displayName,
                        firstSeenAt = now,
                        lastSeenAt = now,
                        updatedAt = now,
                    ),
                )
            }
        }.distinctBy { it.userId }
    }

    /**
     * Reads explicit conversation read states from already-rendered sidebar rows only.
     *
     * This passive operation does not click, scroll, open conversations, navigate,
     * advance the watcher cursor or invoke intake. Generic badges and styling are
     * excluded; only the configured attribute and exact configured values are used.
     */
    override suspend fun readConversationReadStatesNow(): List<SlackConversationReadStateSnapshot> {
        if (!supportsConversationReadState) return emptyList()
        return profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                val activePage = page?.takeIf {
                    runCatching { !it.isClosed }.getOrDefault(false)
                } ?: error("SLACK_CONVERSATION_SIDEBAR_NOT_AVAILABLE")

                val selectors = config.selectors
                val rows = activePage.locator(selectors.conversationItems)
                require(rows.count() > 0) { "SLACK_CONVERSATION_SIDEBAR_NOT_AVAILABLE" }
                val captured = buildList {
                    for (index in 0 until rows.count()) {
                        val row = rows.nth(index)
                        if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                        val id = row.getAttribute(selectors.conversationIdAttribute)
                            ?.takeIf(::isValidConversationId) ?: continue
                        val kindText = row.getAttribute(selectors.conversationKindAttribute)
                            ?.takeIf(String::isNotBlank) ?: continue
                        val name = runCatching { row.innerText().trim() }
                            .getOrNull()?.takeIf(String::isNotBlank)
                        add(
                            SlackConversationReadStateSnapshot(
                                conversationId = id,
                                conversationName = name,
                                conversationKind = parseConversationKind(kindText),
                                readState = explicitConversationReadState(row, selectors),
                            ),
                        )
                    }
                }
                captured.groupBy { it.conversationId }.map { (_, matches) ->
                    val states = matches.map { it.readState }.distinct()
                    matches.first().copy(
                        readState = if (states.size == 1) states.single() else SlackConversationReadState.UNKNOWN,
                    )
                }
            }
        }
    }

    /**
     * Reads the already-open global Threads view without changing Slack state.
     *
     * This operation does not click the Threads navigation item, open a thread,
     * scroll the list, advance the watcher cursor or invoke intake. The operator
     * must open Threads manually in the dedicated Sphinx browser first.
     */
    override suspend fun readThreadsViewNow(): SlackThreadsViewSnapshot? =
        inspectThreadsViewNow(UUID.randomUUID().toString()).snapshot

    override suspend fun readThreadsViewNow(traceId: String): SlackThreadsViewSnapshot? =
        inspectThreadsViewNow(traceId).snapshot

    override suspend fun inspectThreadsViewNow(traceId: String): SlackThreadsViewReadResult {
        require(traceId.isNotBlank()) { "traceId must not be blank" }
        val startedAt = System.nanoTime()
        emitDiagnostic(
            traceId = traceId,
            stage = "THREADS_VIEW_READ_STARTED",
            outcome = "STARTED",
            operationName = "sphinx_threads_view",
        )
        val result = try {
            inspectThreadsViewNowInternal()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "THREADS_VIEW_READ_FAILED",
                outcome = "FAILED",
                reasonCode = error::class.simpleName ?: "UNKNOWN_ERROR",
                durationMillis = elapsedMillis(startedAt),
                operationName = "sphinx_threads_view",
            )
            throw error
        }
        emitDiagnostic(
            traceId = traceId,
            stage = "THREADS_VIEW_READ_COMPLETED",
            outcome = if (result.snapshot == null) "UNAVAILABLE" else "SUCCEEDED",
            reasonCode = result.status.name.takeIf { result.snapshot == null },
            conversationCount = result.snapshot?.entries?.size,
            messageCount = result.snapshot?.entries?.sumOf { if (it.latestReply == null) 1 else 2 },
            durationMillis = elapsedMillis(startedAt),
            operationName = "sphinx_threads_view",
        )
        return result
    }

    private suspend fun inspectThreadsViewNowInternal(): SlackThreadsViewReadResult =
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                // A passive read never creates a browser session or navigates.
                val activePage = page?.takeIf {
                    runCatching { !it.isClosed }.getOrDefault(false)
                } ?: return@withContext SlackThreadsViewReadResult(
                    SlackThreadsViewReadStatus.BROWSER_NOT_RUNNING,
                )
                val threadSelectors = config.selectors.threads
                    ?: return@withContext SlackThreadsViewReadResult(
                        SlackThreadsViewReadStatus.THREAD_SELECTORS_NOT_CONFIGURED,
                    )
                val expectedWorkspaceId = config.workspaceId
                    ?: if (config.mockFixturePath != null) {
                        extractMockWorkspaceId(config.workspaceUrl)
                    } else {
                        extractSlackWorkspaceId(config.workspaceUrl)
                    }
                    ?: return@withContext SlackThreadsViewReadResult(
                        SlackThreadsViewReadStatus.WORKSPACE_ID_NOT_CONFIGURED,
                    )
                val currentPageUrl = if (config.mockFixturePath != null) {
                    config.workspaceUrl.takeIf { extractMockWorkspaceId(it) == expectedWorkspaceId }
                } else {
                    activePage.url().takeIf { extractSlackWorkspaceId(it) == expectedWorkspaceId }
                } ?: return@withContext SlackThreadsViewReadResult(
                    SlackThreadsViewReadStatus.WRONG_WORKSPACE,
                )

                SlackThreadsViewDomReader.inspect(
                    page = activePage,
                    currentPageUrl = currentPageUrl,
                    selectors = threadSelectors,
                    configuredWorkspaceUrl = config.workspaceUrl,
                )
            }
        }

    /**
     * Explicitly navigate to the global Threads view using a uniquely matched
     * exact label inside Slack's app-shell tablist or workspace sidebar tree. Partial labels are diagnostic only.
     *
     * The action never opens a thread row, scrolls the list, advances the watcher
     * cursor or invokes intake. Because the browser click may affect read state,
     * navigation is blocked unless the operator explicitly confirms Slack's
     * leave-unseen-messages-unread preference; that preference is not a guarantee.
     * Success is reported only after the Threads view is visible in the workspace.
     */
    override suspend fun navigateToThreadsViewNow(): SlackThreadsNavigationResult =
        navigateToThreadsViewNow(UUID.randomUUID().toString())

    override suspend fun navigateToThreadsViewNow(traceId: String): SlackThreadsNavigationResult {
        require(traceId.isNotBlank()) { "traceId must not be blank" }
        val startedAt = System.nanoTime()
        emitDiagnostic(
            traceId = traceId,
            stage = "THREADS_NAVIGATION_STARTED",
            outcome = "STARTED",
            operationName = "sphinx_navigate_threads_view",
        )
        val result = try {
            navigateToThreadsViewNowInternal()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "THREADS_NAVIGATION_FAILED",
                outcome = "FAILED",
                reasonCode = error::class.simpleName ?: "UNKNOWN_ERROR",
                durationMillis = elapsedMillis(startedAt),
                operationName = "sphinx_navigate_threads_view",
            )
            throw error
        }
        emitDiagnostic(
            traceId = traceId,
            stage = "THREADS_NAVIGATION_COMPLETED",
            outcome = result.status.name,
            reasonCode = result.status.name,
            conversationCount = result.candidateCount,
            durationMillis = elapsedMillis(startedAt),
            operationName = "sphinx_navigate_threads_view",
        )
        return result
    }

    private suspend fun navigateToThreadsViewNowInternal(): SlackThreadsNavigationResult =
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                val activePage = page?.takeIf {
                    runCatching { !it.isClosed }.getOrDefault(false)
                } ?: return@withContext SlackThreadsNavigationResult(
                    SlackThreadsNavigationStatus.UNAVAILABLE,
                )
                val selectors = config.selectors.threads
                    ?: return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.UNAVAILABLE,
                    )
                val expectedWorkspaceId = config.workspaceId
                    ?: if (config.mockFixturePath != null) {
                        extractMockWorkspaceId(config.workspaceUrl)
                    } else {
                        extractSlackWorkspaceId(config.workspaceUrl)
                    }
                    ?: return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.WRONG_WORKSPACE,
                    )
                val currentPageUrl = if (config.mockFixturePath != null) {
                    val activeMockWorkspaceId = extractMockWorkspaceId(activePage.url())
                        ?: extractMockWorkspaceId(config.workspaceUrl)
                    if (activeMockWorkspaceId != expectedWorkspaceId) {
                        return@withContext SlackThreadsNavigationResult(
                            SlackThreadsNavigationStatus.WRONG_WORKSPACE,
                        )
                    }
                    config.workspaceUrl
                } else {
                    activePage.url().takeIf {
                        extractSlackWorkspaceId(it) == expectedWorkspaceId
                    } ?: return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.WRONG_WORKSPACE,
                    )
                }

                if (SlackThreadsViewDomReader.capture(
                    page = activePage,
                    currentPageUrl = currentPageUrl,
                    selectors = selectors,
                    configuredWorkspaceUrl = config.workspaceUrl,
                ) != null) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.ALREADY_OPEN,
                        routePath = runCatching { java.net.URI(currentPageUrl).path }.getOrNull(),
                    )
                }

                fun collectNavigationCandidates(): Pair<List<SlackThreadsNavigationItem>, Map<Int, Locator>>? {
                    val tabLists = activePage.locator(selectors.sidebarTabList)
                    val trees = activePage.locator(selectors.sidebarTree)
                    if (tabLists.count() > 1 || trees.count() > 1 ||
                        (tabLists.count() == 0 && trees.count() == 0)
                    ) return null

                    val facts = mutableListOf<SlackThreadsNavigationItem>()
                    val targets = linkedMapOf<Int, Locator>()

                    fun append(items: Locator) {
                        for (index in 0 until items.count()) {
                            val item = items.nth(index)
                            if (!runCatching { item.isVisible }.getOrDefault(false)) continue
                            val candidateIndex = facts.size
                            facts += SlackThreadsNavigationItem(
                                index = candidateIndex,
                                role = item.getAttribute("role"),
                                ariaLabel = item.getAttribute("aria-label"),
                                title = item.getAttribute("title"),
                                visibleText = runCatching { item.innerText() }.getOrNull(),
                                level = item.getAttribute("aria-level")?.toIntOrNull(),
                                expandable = item.getAttribute("aria-expanded") != null,
                                disabled = item.getAttribute("aria-disabled").equals("true", ignoreCase = true) ||
                                    !runCatching { item.isEnabled }.getOrDefault(true),
                            )
                            targets[candidateIndex] = item
                        }
                    }

                    // The app-shell tablist contains global navigation tabs; the tree
                    // contains workspace/channel navigation. Search both semantic scopes,
                    // never the page-wide DOM.
                    if (tabLists.count() == 1) append(tabLists.first().locator(selectors.sidebarTabs))
                    if (trees.count() == 1) append(trees.first().locator(selectors.sidebarTreeItems))
                    return facts to targets
                }

                val initialCandidates = collectNavigationCandidates()
                if (initialCandidates == null) {
                    val tabCount = activePage.locator(selectors.sidebarTabList).count()
                    val treeCount = activePage.locator(selectors.sidebarTree).count()
                    return@withContext SlackThreadsNavigationResult(
                        status = if (tabCount > 1 || treeCount > 1) {
                            SlackThreadsNavigationStatus.AMBIGUOUS
                        } else {
                            SlackThreadsNavigationStatus.UNAVAILABLE
                        },
                        candidateCount = tabCount + treeCount,
                    )
                }
                val match = SlackThreadsNavigationMatcher.resolve(initialCandidates.first)
                when (match.status) {
                    SlackThreadsNavigationMatchStatus.NOT_FOUND ->
                        return@withContext SlackThreadsNavigationResult(
                            SlackThreadsNavigationStatus.NOT_FOUND,
                        )
                    SlackThreadsNavigationMatchStatus.AMBIGUOUS ->
                        return@withContext SlackThreadsNavigationResult(
                            status = SlackThreadsNavigationStatus.AMBIGUOUS,
                            candidateCount = match.candidateCount,
                            matchedSignals = match.matchedSignals,
                        )
                    SlackThreadsNavigationMatchStatus.WEAK_CANDIDATE ->
                        return@withContext SlackThreadsNavigationResult(
                            status = SlackThreadsNavigationStatus.WEAK_CANDIDATE,
                            candidateCount = match.candidateCount,
                            matchedSignals = match.matchedSignals,
                        )
                    SlackThreadsNavigationMatchStatus.EXACT_CANDIDATE -> Unit
                }

                val targetIndex = match.itemIndex
                    ?: return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.UNAVAILABLE,
                    )

                // Re-evaluate immediately before clicking so a rerender cannot
                // turn a previously matched index into a different navigation item.
                val refreshedCandidates = collectNavigationCandidates()
                    ?: return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.AMBIGUOUS,
                        matchedSignals = match.matchedSignals,
                    )
                if (SlackThreadsNavigationMatcher.resolve(refreshedCandidates.first) != match) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.AMBIGUOUS,
                        candidateCount = refreshedCandidates.first.size,
                        matchedSignals = match.matchedSignals,
                    )
                }

                val target = refreshedCandidates.second[targetIndex]
                    ?: return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.UNAVAILABLE,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                if (!runCatching { target.isVisible }.getOrDefault(false) ||
                    target.getAttribute("aria-disabled").equals("true", ignoreCase = true) ||
                    !runCatching { target.isEnabled }.getOrDefault(true)
                ) {
                    return@withContext SlackThreadsNavigationResult(
                        SlackThreadsNavigationStatus.UNAVAILABLE,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                }

                if (!SlackObservationSafetyPolicy.mayNavigateToGlobalThreadsView(
                        config.leaveUnseenMessagesUnreadPreferenceConfirmed,
                    )
                ) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.BLOCKED_BY_READ_POLICY,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                }

                try {
                    target.click()
                    activePage.locator(selectors.viewContainer).first().waitFor(
                        Locator.WaitForOptions()
                            .setState(WaitForSelectorState.VISIBLE)
                            .setTimeout(config.navigationTimeoutMillis),
                    )
                } catch (_: Exception) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.VIEW_NOT_CONFIRMED,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                }

                val confirmedPageUrl = if (config.mockFixturePath != null) {
                    config.workspaceUrl
                } else {
                    activePage.url()
                }
                val confirmedWorkspaceId = if (config.mockFixturePath != null) {
                    extractMockWorkspaceId(activePage.url())
                        ?: extractMockWorkspaceId(config.workspaceUrl)
                } else {
                    extractSlackWorkspaceId(confirmedPageUrl)
                }
                if (confirmedWorkspaceId != expectedWorkspaceId) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.WRONG_WORKSPACE,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                }

                if (SlackThreadsViewDomReader.capture(
                    page = activePage,
                    currentPageUrl = confirmedPageUrl,
                    selectors = selectors,
                    configuredWorkspaceUrl = config.workspaceUrl,
                ) == null) {
                    return@withContext SlackThreadsNavigationResult(
                        status = SlackThreadsNavigationStatus.VIEW_NOT_CONFIRMED,
                        candidateCount = 1,
                        matchedSignals = match.matchedSignals,
                    )
                }

                SlackThreadsNavigationResult(
                    status = SlackThreadsNavigationStatus.NAVIGATED,
                    candidateCount = 1,
                    matchedSignals = match.matchedSignals,
                    routePath = runCatching { java.net.URI(confirmedPageUrl).path }.getOrNull(),
                )
            }
        }


    /**
     * Sends through the already authenticated Slack UI session.
     *
     * Before composing, this may switch to the exact requested conversation only through
     * a unique visible sidebar row matched by stable provider identity (conversation ID and
     * kind for channels/groups, peer USER ID for a 1:1 DM). Every actual switch passes the
     * configured read-state / leave-unseen navigation safety gate; the active route, peer or
     * complete group membership, READ state and composer binding are then revalidated.
     * This never launches a browser, guesses from labels or retries an ambiguous send.
     * The application connector applies the shared outbound policy and durable audit before
     * the provider click.
     */
    override suspend fun sendFromActiveConversation(
        command: SendMessageCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
    ): ConnectorResult<SentMessage> =
        sendFromActiveConversation(command, authorizeImmediatelyBeforeClick) { }

    override suspend fun sendFromActiveConversation(
        command: SendMessageCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        onMessageConfirmed: suspend (SentMessage) -> Unit,
    ): ConnectorResult<SentMessage> {
        if (command.body.isBlank()) return sendFailure("EMPTY_MESSAGE")
        if (command.requestId.isBlank()) return sendFailure("INVALID_REQUEST_ID")
        if (command.thread != null) {
            if (!supportsThreadSend) return sendFailure("THREAD_SEND_NOT_SUPPORTED")
            return sendThreadReplyFromActiveConversation(
                command = command,
                authorizeImmediatelyBeforeClick = authorizeImmediatelyBeforeClick,
                onMessageConfirmed = onMessageConfirmed,
            )
        }

        return try {
            profileOperationQueue.withLock {
                withContext(browserDispatcher) {
                    val activePage = page?.takeIf {
                        runCatching { !it.isClosed }.getOrDefault(false)
                    } ?: return@withContext sendFailure("SLACK_BROWSER_NOT_OPEN")

                    val expectedWorkspaceId = config.workspaceId
                        ?: extractSlackWorkspaceId(config.workspaceUrl)
                        ?: return@withContext sendFailure("SLACK_WORKSPACE_NOT_CONFIRMED")
                    if (command.destination is MessagingDestination.GroupDirectMessage &&
                        !supportsGroupDirectMessageSend
                    ) return@withContext sendFailure("GROUP_DM_SEND_NOT_SUPPORTED")

                    if (!ensureSendTargetConversation(
                            page = activePage,
                            command = command,
                            expectedWorkspaceId = expectedWorkspaceId,
                            traceId = "manual-send-${command.requestId}",
                        )
                    ) return@withContext sendFailure("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED")

                    val currentPageUrl = if (config.mockFixturePath != null) {
                        config.workspaceUrl
                    } else {
                        activePage.url()
                    }

                    val target = resolveSendTarget(
                        page = activePage,
                        command = command,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = currentPageUrl,
                    ) ?: return@withContext sendFailure("SLACK_DESTINATION_NOT_CONFIRMED")

                    val composerRoot = uniqueVisibleComposerRoot(activePage)
                        ?: return@withContext sendFailure("SLACK_COMPOSER_NOT_UNIQUE")
                    val composer = uniqueComposer(composerRoot, target.conversationId)
                        ?: return@withContext sendFailure("SLACK_COMPOSER_DESTINATION_MISMATCH")
                    val editor = uniqueComposerEditor(composer)
                        ?: return@withContext sendFailure("SLACK_COMPOSER_NOT_UNIQUE")
                    val beforeMessageIds = visibleMessageIds(activePage, target.conversationId)
                        ?: return@withContext sendFailure("SLACK_MESSAGE_IDENTITY_UNAVAILABLE")
                    val initialEditorValue = readEditorValue(editor)
                        ?: return@withContext sendFailure("SLACK_COMPOSER_VALUE_UNAVAILABLE")

                    // Confirm that the exact composer owns one unambiguous Send control,
                    // but do not require it to be enabled before composing. Slack correctly
                    // disables Send while the editor is empty; readiness is checked only after
                    // the approved body has been filled and immediately before the click.
                    val initialSendButton = uniqueSendButton(composerRoot)
                        ?: return@withContext sendFailure("SLACK_SEND_CONTROL_NOT_UNIQUE")
                    // Unlike the button itself, an aria-disabled ancestor disables the
                    // entire composer. Detect that before fill(), which Playwright correctly
                    // refuses inside an aria-disabled subtree. The button's own disabled
                    // state is expected while the editor is empty and is checked after fill.
                    if (hasDisabledAriaAncestor(initialSendButton)) {
                        return@withContext sendFailure("SLACK_SEND_CONTROL_DISABLED")
                    }

                    // A stale unsent draft is not a send precondition. We have already
                    // proved the exact destination and that this unique composer belongs
                    // to it, so clear the text field and verify the clear before inserting
                    // the caller-approved body. Never clear a composer before target proof.
                    if (initialEditorValue.isNotEmpty()) {
                        try {
                            editor.fill("")
                        } catch (_: Exception) {
                            return@withContext sendFailure("SLACK_COMPOSER_CLEAR_FAILED")
                        }
                        if (readEditorValue(editor)?.isBlank() != true) {
                            return@withContext sendFailure("SLACK_COMPOSER_CLEAR_NOT_CONFIRMED")
                        }
                    }

                    try {
                        editor.fill(command.body)
                    } catch (_: Exception) {
                        clearExactDraft(editor, command.body)
                        return@withContext sendFailure("SLACK_COMPOSER_FILL_FAILED")
                    }
                    if (readEditorValue(editor) != command.body) {
                        clearExactDraft(editor, command.body)
                        return@withContext sendFailure("SLACK_COMPOSER_BODY_MISMATCH")
                    }

                    fun abortBeforeClick(
                        code: String,
                        editorWhoseExactDraftMayBeCleared: Locator? = null,
                    ): ConnectorResult.Failure {
                        editorWhoseExactDraftMayBeCleared?.let {
                            clearExactDraft(it, command.body)
                        }
                        return sendFailure(code)
                    }

                    // Revalidate the route, DM member and composer after fill and
                    // immediately before the only permitted provider-side click.
                    val recheckedTarget = resolveSendTarget(
                        page = activePage,
                        command = command,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                    )
                    if (recheckedTarget != target) {
                        return@withContext abortBeforeClick("SLACK_DESTINATION_CHANGED")
                    }
                    val recheckedRoot = uniqueVisibleComposerRoot(activePage)
                        ?: return@withContext abortBeforeClick("SLACK_COMPOSER_NOT_UNIQUE")
                    val recheckedComposer = uniqueComposer(recheckedRoot, target.conversationId)
                        ?: return@withContext abortBeforeClick("SLACK_COMPOSER_DESTINATION_MISMATCH")
                    val recheckedEditor = uniqueComposerEditor(recheckedComposer)
                        ?: return@withContext abortBeforeClick("SLACK_COMPOSER_NOT_UNIQUE")
                    if (readEditorValue(recheckedEditor) != command.body) {
                        return@withContext abortBeforeClick("SLACK_COMPOSER_BODY_MISMATCH")
                    }

                    val sendButton = uniqueSendButton(recheckedRoot)
                        ?: return@withContext abortBeforeClick("SLACK_SEND_CONTROL_NOT_UNIQUE", recheckedEditor)
                    if (!isSendButtonReady(sendButton)) {
                        return@withContext abortBeforeClick("SLACK_SEND_CONTROL_DISABLED", recheckedEditor)
                    }

                    // Final destination/body/button check immediately before the
                    // one allowed click; no browser navigation or further typing.
                    val finalTarget = resolveSendTarget(
                        page = activePage,
                        command = command,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                    )
                    if (finalTarget != target) {
                        return@withContext abortBeforeClick("SLACK_DESTINATION_CHANGED")
                    }
                    if (readEditorValue(recheckedEditor) != command.body) {
                        return@withContext abortBeforeClick("SLACK_COMPOSER_BODY_MISMATCH")
                    }
                    if (!isSendButtonReady(sendButton)) {
                        return@withContext abortBeforeClick("SLACK_SEND_CONTROL_DISABLED", recheckedEditor)
                    }

                    // Revalidate the active UI after the potentially suspending pre-click audit.
                    val postAuthorizationTarget = resolveSendTarget(
                        page = activePage,
                        command = command,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                    )
                    if (postAuthorizationTarget != target) {
                        return@withContext sendFailure("SLACK_DESTINATION_CHANGED")
                    }
                    val postAuthorizationRoot = uniqueVisibleComposerRoot(activePage)
                    if (postAuthorizationRoot == null) {
                        return@withContext sendFailure("SLACK_COMPOSER_NOT_UNIQUE")
                    }
                    val postAuthorizationComposer = uniqueComposer(postAuthorizationRoot, target.conversationId)
                    if (postAuthorizationComposer == null) {
                        return@withContext sendFailure("SLACK_COMPOSER_DESTINATION_MISMATCH")
                    }
                    val postAuthorizationEditor = uniqueComposerEditor(postAuthorizationComposer)
                    if (postAuthorizationEditor == null ||
                        readEditorValue(postAuthorizationEditor) != command.body
                    ) {
                        return@withContext sendFailure("SLACK_COMPOSER_BODY_MISMATCH")
                    }
                    val postAuthorizationButton = uniqueSendButton(postAuthorizationRoot)
                    if (postAuthorizationButton == null || !isSendButtonReady(postAuthorizationButton)) {
                        clearExactDraft(postAuthorizationEditor, command.body)
                        return@withContext sendFailure("SLACK_SEND_CONTROL_DISABLED")
                    }

                    // Final outbound policy check after every UI read, immediately before
                    // the single click. ALLOW returns without suspending; DENY is audited and
                    // notified, and the draft is cleared only after revalidating the same target.
                    val finalAuthorizationError = authorizeImmediatelyBeforeClick()
                    if (finalAuthorizationError != null) {
                        clearDraftIfStillTarget(
                            page = activePage,
                            command = command,
                            expectedWorkspaceId = expectedWorkspaceId,
                            target = target,
                        )
                        return@withContext ConnectorResult.Failure(finalAuthorizationError)
                    }

                    // A click exception can happen after the browser dispatched the
                    // click. Treat that as ambiguous and never try the send again.
                    try {
                        postAuthorizationButton.click(
                            Locator.ClickOptions().setTimeout(config.navigationTimeoutMillis),
                        )
                    } catch (_: Exception) {
                        return@withContext sendFailure("SEND_OUTCOME_UNKNOWN")
                    }

                    val deadline = System.nanoTime() +
                        (config.navigationTimeoutMillis * 1_000_000.0).toLong()
                    var confirmed: OutgoingMessageEvidence? = null
                    var ambiguous = false
                    while (System.nanoTime() < deadline) {
                        val matches = findNewOutgoingMessages(
                            page = activePage,
                            conversationId = target.conversationId,
                            body = command.body,
                            previousMessageIds = beforeMessageIds,
                            currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else activePage.url(),
                        )
                        if (matches.size == 1) {
                            confirmed = matches.single()
                            break
                        }
                        if (matches.size > 1) {
                            ambiguous = true
                            break
                        }
                        activePage.waitForTimeout(50.0)
                    }

                    val message = confirmed
                        ?: return@withContext sendFailure(
                            if (ambiguous) "SEND_OUTCOME_AMBIGUOUS" else "SEND_OUTCOME_UNKNOWN",
                        )
                    val conversation = ScopedConversationReference(
                        workspace = WorkspaceReference(
                            provider = ProviderReference(ProviderId("slack"), "Slack"),
                            id = WorkspaceId(expectedWorkspaceId),
                            displayName = command.destination.workspace.displayName,
                        ),
                        id = ConversationId(target.conversationId),
                        kind = target.kind,
                        displayName = command.destination.displayName,
                        permalink = message.permalink,
                    )
                    val sentMessage = SentMessage(
                        NormalizedMessage(
                            reference = MessageReference(conversation, MessageId(message.messageId)),
                            author = UserReference(
                                conversation.workspace,
                                UserId(config.currentUserId),
                            ),
                            sentAt = message.sentAt,
                            body = command.body,
                            permalink = message.permalink,
                        ),
                    )
                    // Persist inbound/outbound correlation while the profile operation queue is
                    // still held. The watcher cannot consume this echo before the row exists.
                    onMessageConfirmed(sentMessage)
                    ConnectorResult.Success(sentMessage)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Provider details and message content must not leak into errors/logs.
            sendFailure("SLACK_SEND_FAILED")
        }
    }



    /**
     * Sends only through the composer resolved from the explicit ThreadReference in the
     * currently visible global Threads view. This path is independently opt-in and performs
     * a baseline + post-send verification while retaining the profile operation queue.
     *
     * The canonical center-card Send control is clicked; Slack's right-hand mirrored composer
     * is observed for synchronized draft/disabled state but is never clicked. An ambiguous click
     * or unverified postcondition is terminal and is never retried.
     */
    /**
     * Sends a reply from the exact root message in the already-active channel, 1:1 DM or
     * Group DM. It opens the per-conversation thread pane from that message; the global
     * Threads feed is not required. The exact conversation/peer/member and READ evidence
     * are checked before opening the pane and again immediately before the single Send click.
     */
    private suspend fun sendThreadReplyFromActiveConversation(
        command: SendMessageCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        onMessageConfirmed: suspend (SentMessage) -> Unit,
    ): ConnectorResult<SentMessage> {
        val thread = command.thread ?: return sendFailure("THREAD_REPLY_REFERENCE_MISSING")
        return try {
            profileOperationQueue.withLock {
                withContext(browserDispatcher) {
                    val activePage = page?.takeIf {
                        runCatching { !it.isClosed }.getOrDefault(false)
                    } ?: return@withContext sendFailure("SLACK_BROWSER_NOT_OPEN")

                    val expectedWorkspaceId = config.workspaceId
                        ?: extractSlackWorkspaceId(config.workspaceUrl)
                        ?: return@withContext sendFailure("SLACK_WORKSPACE_NOT_CONFIRMED")
                    val destination = command.destination
                    if (destination is MessagingDestination.GroupDirectMessage &&
                        (!supportsGroupDirectMessageSend ||
                            !supportsGroupDirectMessageParticipantEvidence)
                    ) return@withContext sendFailure("GROUP_DM_THREAD_REPLY_NOT_SUPPORTED")
                    // Match ordinary sends: open only the unique exact destination row
                    // (or resolve the exact 1:1 DM) through the existing READ-gated path.
                    // Thread resolution itself never guesses or navigates to another target.
                    if (!ensureSendTargetConversation(
                            page = activePage,
                            command = command.copy(thread = null),
                            expectedWorkspaceId = expectedWorkspaceId,
                            traceId = "thread-send-${command.requestId}",
                        )
                    ) return@withContext sendFailure("SLACK_DESTINATION_NAVIGATION_NOT_CONFIRMED")

                    val initialPageUrl = if (config.mockFixturePath != null) {
                        config.workspaceUrl
                    } else {
                        activePage.url()
                    }
                    val target = resolveThreadSendTarget(
                        page = activePage,
                        command = command,
                        thread = thread,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = initialPageUrl,
                    ) ?: return@withContext sendFailure("THREAD_DESTINATION_NOT_CONFIRMED")

                    val threadSelectors = config.selectors.threads
                        ?: return@withContext sendFailure("THREAD_REPLY_SELECTORS_NOT_CONFIGURED")
                    val workspaceReference = command.destination.workspace

                    fun readThreadPane(openIfMissing: Boolean): SlackConversationThreadPaneReadResult =
                        SlackConversationThreadPaneResolver.openOrRead(
                            page = activePage,
                            thread = thread,
                            expectedWorkspace = workspaceReference,
                            currentPageUrl = if (config.mockFixturePath != null) {
                                config.workspaceUrl
                            } else {
                                activePage.url()
                            },
                            configuredWorkspaceUrl = config.workspaceUrl,
                            conversationMessageContainerSelector = config.selectors.messageContainers,
                            conversationMessageIdAttribute = config.selectors.messageIdAttribute,
                            conversationMessageConversationIdAttribute =
                                config.selectors.messageConversationIdAttribute
                                    ?: threadSelectors.messageConversationIdAttribute,
                            selectors = threadSelectors,
                            openIfMissing = openIfMissing,
                            timeoutMillis = config.navigationTimeoutMillis.toLong(),
                        )

                    // This operation is intentionally rooted in the active conversation.
                    // It never navigates to another channel/DM or to the global Threads view.
                    val baselineRead = readThreadPane(openIfMissing = true)
                    if (baselineRead.status != SlackConversationThreadPaneStatus.AVAILABLE) {
                        return@withContext sendFailure("THREAD_REPLY_TARGET_NOT_CONFIRMED")
                    }
                    val baseline = baselineRead.snapshot
                        ?: return@withContext sendFailure("THREAD_REPLY_TARGET_NOT_CONFIRMED")
                    if (baselineRead.rootObservationCount != 1) {
                        return@withContext sendFailure("THREAD_ROOT_NOT_CONFIRMED")
                    }
                    val baselineRoot = baseline.entries.singleOrNull {
                        it.conversationId == target.conversationId &&
                            it.rootMessageTs == thread.rootMessage.id.value
                    } ?: return@withContext sendFailure("THREAD_ROOT_NOT_CONFIRMED")
                    val initialResolution = baselineRead.composer
                        ?: return@withContext sendFailure("THREAD_REPLY_TARGET_NOT_CONFIRMED")
                    if (initialResolution.sendButton == null ||
                        initialResolution.renderings.size != 1 ||
                        initialResolution.renderings.any { it.sendButton == null }
                    ) return@withContext sendFailure("THREAD_SEND_CONTROL_NOT_CONFIRMED")
                    val editor = initialResolution.editor
                        ?: return@withContext sendFailure("THREAD_REPLY_EDITOR_NOT_CONFIRMED")
                    val initialEditorValue = readEditorValue(editor)
                        ?: return@withContext sendFailure("THREAD_COMPOSER_VALUE_UNAVAILABLE")

                    // A stale local draft is not part of this request. Clear only the one
                    // editor proved to belong to the exact conversation/root, then verify it.
                    if (initialEditorValue.isNotEmpty()) {
                        try {
                            editor.fill("")
                        } catch (_: Exception) {
                            return@withContext sendFailure("THREAD_COMPOSER_CLEAR_FAILED")
                        }
                    }
                    val clearDeadline = System.nanoTime() +
                        (config.navigationTimeoutMillis * 1_000_000.0).toLong()
                    var composerCleared = false
                    var currentResolution = initialResolution
                    while (System.nanoTime() < clearDeadline) {
                        val current = readThreadPane(openIfMissing = false)
                        val resolution = current.composer
                        if (current.status == SlackConversationThreadPaneStatus.AVAILABLE &&
                            current.rootObservationCount == 1 &&
                            resolution != null &&
                            threadReplyRenderingsAgree(
                                resolution,
                                expectedBody = "",
                                expectSendEnabled = null,
                            )
                        ) {
                            currentResolution = resolution
                            composerCleared = true
                            break
                        }
                        activePage.waitForTimeout(50.0)
                    }
                    if (!composerCleared) {
                        return@withContext sendFailure("THREAD_COMPOSER_CLEAR_NOT_CONFIRMED")
                    }

                    val clearedEditor = currentResolution.editor
                        ?: return@withContext sendFailure("THREAD_REPLY_EDITOR_NOT_CONFIRMED")
                    try {
                        clearedEditor.fill(command.body)
                    } catch (_: Exception) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext sendFailure("THREAD_COMPOSER_FILL_FAILED")
                    }

                    val fillDeadline = System.nanoTime() +
                        (config.navigationTimeoutMillis * 1_000_000.0).toLong()
                    var draftSynchronized = false
                    while (System.nanoTime() < fillDeadline) {
                        val current = readThreadPane(openIfMissing = false)
                        val resolution = current.composer
                        if (current.status == SlackConversationThreadPaneStatus.AVAILABLE &&
                            current.rootObservationCount == 1 &&
                            resolution != null &&
                            threadReplyRenderingsAgree(
                                resolution,
                                expectedBody = command.body,
                                expectSendEnabled = true,
                            )
                        ) {
                            currentResolution = resolution
                            draftSynchronized = true
                            break
                        }
                        activePage.waitForTimeout(50.0)
                    }
                    if (!draftSynchronized) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext sendFailure("THREAD_COMPOSER_DRAFT_NOT_SYNCHRONIZED")
                    }

                    // Revalidate active conversation, direct-message peer / group membership,
                    // READ evidence, root identity, editor body and Send control after audit.
                    val finalPageUrl = if (config.mockFixturePath != null) {
                        config.workspaceUrl
                    } else {
                        activePage.url()
                    }
                    val finalTarget = resolveThreadSendTarget(
                        page = activePage,
                        command = command,
                        thread = thread,
                        expectedWorkspaceId = expectedWorkspaceId,
                        currentPageUrl = finalPageUrl,
                    )
                    if (finalTarget != target) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext sendFailure("THREAD_DESTINATION_CHANGED")
                    }
                    val finalRead = readThreadPane(openIfMissing = false)
                    val finalResolution = finalRead.composer
                    if (finalRead.status != SlackConversationThreadPaneStatus.AVAILABLE ||
                        finalRead.rootObservationCount != 1 ||
                        finalResolution == null ||
                        !threadReplyRenderingsAgree(
                            finalResolution,
                            expectedBody = command.body,
                            expectSendEnabled = true,
                        )
                    ) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext sendFailure("THREAD_REPLY_TARGET_CHANGED")
                    }
                    val sendButton = finalResolution.sendButton
                        ?: return@withContext sendFailure("THREAD_SEND_CONTROL_NOT_CONFIRMED")
                    if (!isSendButtonReady(sendButton)) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext sendFailure("THREAD_SEND_CONTROL_DISABLED")
                    }

                    // Final allowlist revalidation and durable authorization are the last
                    // operation before the provider click. Do not read or mutate the UI between
                    // this check and the one permitted Send click.
                    val authorizationError = authorizeImmediatelyBeforeClick()
                    if (authorizationError != null) {
                        clearThreadReplyDraftIfStillTarget(
                            activePage, command, thread, expectedWorkspaceId, target, command.body,
                        )
                        return@withContext ConnectorResult.Failure(authorizationError)
                    }

                    // Never retry after the provider click: a timeout can follow a successful
                    // dispatch. The postcondition is read-only and bound to this root.
                    try {
                        sendButton.click(
                            Locator.ClickOptions().setTimeout(config.navigationTimeoutMillis),
                        )
                    } catch (_: Exception) {
                        return@withContext sendFailure("THREAD_REPLY_SEND_OUTCOME_UNKNOWN")
                    }

                    val verifyDeadline = System.nanoTime() +
                        (config.navigationTimeoutMillis * 1_000_000.0).toLong()
                    var verified: SlackThreadReplyPostSendVerification? = null
                    while (System.nanoTime() < verifyDeadline) {
                        val afterRead = readThreadPane(openIfMissing = false)
                        val afterSnapshot = afterRead.snapshot
                        if (afterRead.status == SlackConversationThreadPaneStatus.AVAILABLE &&
                            afterSnapshot != null
                        ) {
                            val attempt = SlackThreadReplyPostSendVerifier.verify(
                                conversationId = target.conversationId,
                                rootMessageTs = thread.rootMessage.id.value,
                                operatorUserId = config.currentUserId,
                                exactBody = command.body,
                                baseline = baseline,
                                baselineRootObservationCount = baselineRead.rootObservationCount,
                                after = afterSnapshot,
                                afterRootObservationCount = afterRead.rootObservationCount,
                            )
                            if (attempt.isVerified) {
                                verified = attempt
                                break
                            }
                        }
                        activePage.waitForTimeout(100.0)
                    }

                    val verifiedReply = verified
                        ?: return@withContext sendFailure("THREAD_REPLY_POST_SEND_UNVERIFIED")
                    val replyMessageId = verifiedReply.verifiedReplyMessageId
                        ?: return@withContext sendFailure("THREAD_REPLY_POST_SEND_UNVERIFIED")
                    val replyPermalink = verifiedReply.verifiedReplyPermalink
                    val conversation = ScopedConversationReference(
                        workspace = command.destination.workspace,
                        id = ConversationId(target.conversationId),
                        kind = target.kind,
                        displayName = command.destination.displayName,
                        permalink = replyPermalink,
                    )
                    val sentMessage = SentMessage(
                        NormalizedMessage(
                            reference = MessageReference(conversation, MessageId(replyMessageId)),
                            author = UserReference(command.destination.workspace, UserId(config.currentUserId)),
                            sentAt = parseSlackTimestamp(replyMessageId) ?: Instant.now(),
                            body = command.body,
                            thread = thread,
                            permalink = replyPermalink,
                        ),
                    )
                    onMessageConfirmed(sentMessage)
                    ConnectorResult.Success(sentMessage)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Provider details and message contents must not leak into logs or diagnostics.
            sendFailure("THREAD_REPLY_SEND_FAILED")
        }
    }

    private fun resolveThreadSendTarget(
        page: Page,
        command: SendMessageCommand,
        thread: ThreadReference,
        expectedWorkspaceId: String,
        currentPageUrl: String,
    ): SendTarget? {
        val destination = command.destination
        val rootConversation = thread.rootMessage.conversation
        if (destination.workspace.provider.id.value != "slack" ||
            destination.workspace.id.value != expectedWorkspaceId ||
            rootConversation.workspace.provider.id.value != "slack" ||
            rootConversation.workspace.id.value != expectedWorkspaceId
        ) return null

        if (destination is MessagingDestination.GroupDirectMessage &&
            (!supportsGroupDirectMessageSend ||
                !supportsGroupDirectMessageParticipantEvidence)
        ) return null

        // Reuse ordinary-send identity verification for all conversation kinds: USER peer
        // identity for a 1:1 DM, canonical conversation + complete participant set for a
        // Group DM, and canonical channel identity for public/private channels.
        val target = resolveSendTarget(
            page = page,
            command = command.copy(thread = null),
            expectedWorkspaceId = expectedWorkspaceId,
            currentPageUrl = currentPageUrl,
        ) ?: return null
        if (target.conversationId != rootConversation.id.value || target.kind != rootConversation.kind) {
            return null
        }
        val destinationKindMatches = when (destination) {
            is MessagingDestination.User ->
                target.kind == ConversationKind.DIRECT_MESSAGE && target.conversationId.startsWith("D")
            is MessagingDestination.Channel ->
                target.kind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL) &&
                    target.conversationId.startsWith("C")
            is MessagingDestination.GroupDirectMessage ->
                target.kind == ConversationKind.GROUP_DIRECT_MESSAGE && target.conversationId.startsWith("G")
        }
        return target.takeIf { destinationKindMatches }
    }

    private fun inspectThreadReplyRenderings(
        resolution: SlackThreadReplyComposerResolution,
        expectedBody: String,
        expectSendEnabled: Boolean?,
    ): SlackThreadReplyRenderingsAgreementStatus {
        if (resolution.status != SlackThreadReplyComposerResolutionStatus.RESOLVED ||
            resolution.renderings.isEmpty() ||
            resolution.renderings.any { it.sendButton == null }
        ) return SlackThreadReplyRenderingsAgreementStatus.RENDERING_SET_INVALID

        val states = resolution.renderings.map { rendering ->
            val button = rendering.sendButton
                ?: return SlackThreadReplyRenderingsAgreementStatus.RENDERING_SET_INVALID
            val nativeDisabled = runCatching {
                button.evaluate("(element) => Boolean(element.disabled)") as? Boolean
            }.getOrNull() ?: return SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_STATE_UNREADABLE
            SlackThreadReplyRenderingState(
                draft = readEditorValue(rendering.editor),
                ariaDisabled = button.getAttribute("aria-disabled"),
                nativeDisabled = nativeDisabled,
                playwrightEnabled = button.isEnabled,
                sendReady = isSendButtonReady(button),
            )
        }
        return SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = states,
            expectedBody = expectedBody,
            expectSendEnabled = expectSendEnabled,
        )
    }

    private fun threadReplyRenderingsAgree(
        resolution: SlackThreadReplyComposerResolution,
        expectedBody: String,
        expectSendEnabled: Boolean?,
    ): Boolean = inspectThreadReplyRenderings(
        resolution = resolution,
        expectedBody = expectedBody,
        expectSendEnabled = expectSendEnabled,
    ) == SlackThreadReplyRenderingsAgreementStatus.AGREED

    /** Clears only when the explicit thread identity is still current and the editor still has this exact draft. */
    private fun clearThreadReplyDraftIfStillTarget(
        page: Page,
        command: SendMessageCommand,
        thread: ThreadReference,
        expectedWorkspaceId: String,
        target: SendTarget,
        exactBody: String,
    ) {
        val currentUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        if (resolveThreadSendTarget(
                page = page,
                command = command,
                thread = thread,
                expectedWorkspaceId = expectedWorkspaceId,
                currentPageUrl = currentUrl,
            ) != target
        ) return
        val selectors = config.selectors.threads ?: return
        val read = SlackConversationThreadPaneResolver.openOrRead(
            page = page,
            thread = thread,
            expectedWorkspace = command.destination.workspace,
            currentPageUrl = currentUrl,
            configuredWorkspaceUrl = config.workspaceUrl,
            conversationMessageContainerSelector = config.selectors.messageContainers,
            conversationMessageIdAttribute = config.selectors.messageIdAttribute,
            conversationMessageConversationIdAttribute =
                config.selectors.messageConversationIdAttribute ?: selectors.messageConversationIdAttribute,
            selectors = selectors,
            openIfMissing = false,
            timeoutMillis = config.navigationTimeoutMillis.toLong(),
        )
        val resolution = read.composer ?: return
        resolution.renderings.forEach { rendering ->
            if (readEditorValue(rendering.editor) == exactBody) {
                runCatching { rendering.editor.fill("") }
            }
        }
    }


    /**
     * Modifies the operator's emoji reaction on the exact message already open
     * in the active Slack UI session.
     *
     * This deliberately never launches a browser, navigates, opens a
     * conversation, or retries. It operates only in the currently visible
     * conversation, confirms the exact workspace/conversation/message
     * identity, requires a positive READ-state gate, and fails closed whenever
     * the target, the pre-click state or the post-click outcome cannot be
     * confirmed. Idempotent calls that already hold the requested post-state
     * never perform a provider-side click.
     */
    override suspend fun resolveReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? {
        if (!supportsEmojiReactions) return null
        return try {
            profileOperationQueue.withLock {
                withContext(browserDispatcher) {
                    val activePage = page?.takeIf {
                        runCatching { !it.isClosed }.getOrDefault(false)
                    } ?: return@withContext null
                    val expectedWorkspaceId = config.workspaceId
                        ?: extractSlackWorkspaceId(config.workspaceUrl)
                        ?: return@withContext null
                    val currentPageUrl = if (config.mockFixturePath != null) {
                        config.workspaceUrl
                    } else {
                        activePage.url()
                    }
                    val target = resolveReactionTarget(
                        activePage,
                        command,
                        expectedWorkspaceId,
                        currentPageUrl,
                    ) ?: return@withContext null
                    if (!activeConversationIsRead(activePage, target.conversationId)) {
                        return@withContext null
                    }
                    if (!ensureReactionThreadPane(activePage, target, command)) {
                        return@withContext null
                    }
                    if (findVisibleMessageContainer(
                            activePage,
                            target.conversationId,
                            target.messageId,
                            target.threadRootMessageId,
                        ) == null
                    ) {
                        return@withContext null
                    }
                    reactionAuthorizationDestinationOnPage(activePage, target, command)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun modifyReactionFromActiveConversation(
        command: EmojiReactionCommand,
        authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
    ): ConnectorResult<EmojiReactionResult> =
        modifyReactionFromActiveConversation(
            command = command,
            expectedAuthorizationDestination = resolveReactionAuthorizationDestination(command),
        ) {
            authorizeImmediatelyBeforeClick()
        }

    override suspend fun modifyReactionFromActiveConversation(
        command: EmojiReactionCommand,
        expectedAuthorizationDestination: MessagingDestination?,
        authorizeImmediatelyBeforeClick: suspend (MessagingDestination?) -> ConnectorError?,
    ): ConnectorResult<EmojiReactionResult> {
        if (command.requestId.isBlank()) return reactionFailure("SLACK_REACTION_INVALID_REQUEST_ID")
        if (command.emoji.isBlank()) return reactionFailure("SLACK_REACTION_INVALID_EMOJI")
        if (!supportsEmojiReactions) return reactionFailure("SLACK_EMOJI_REACTIONS_NOT_CONFIGURED")

        return try {
            profileOperationQueue.withLock {
                withContext(browserDispatcher) {
                    val activePage = page?.takeIf {
                        runCatching { !it.isClosed }.getOrDefault(false)
                    } ?: return@withContext reactionFailure("SLACK_BROWSER_NOT_OPEN")

                    val expectedWorkspaceId = config.workspaceId
                        ?: extractSlackWorkspaceId(config.workspaceUrl)
                        ?: return@withContext reactionFailure("SLACK_WORKSPACE_NOT_CONFIRMED")
                    val currentPageUrl = if (config.mockFixturePath != null) {
                        config.workspaceUrl
                    } else {
                        activePage.url()
                    }

                    val target = resolveReactionTarget(activePage, command, expectedWorkspaceId, currentPageUrl)
                        ?: return@withContext reactionTargetFailure(
                            command,
                            "SLACK_REACTION_TARGET_NOT_CONFIRMED",
                        )

                    if (!activeConversationIsRead(activePage, target.conversationId)) {
                        return@withContext reactionTargetFailure(
                            command,
                            "SLACK_REACTION_CONVERSATION_NOT_READ",
                        )
                    }
                    if (!ensureReactionThreadPane(activePage, target, command)) {
                        return@withContext reactionTargetFailure(command, "SLACK_REACTION_THREAD_NOT_CONFIRMED")
                    }

                    val initialMessage = findVisibleMessageContainer(
                        activePage,
                        target.conversationId,
                        target.messageId,
                        target.threadRootMessageId,
                    ) ?: return@withContext reactionTargetFailure(command, "SLACK_REACTION_MESSAGE_NOT_VISIBLE")
                    val initialState = readOperatorReactionState(initialMessage, command.emoji)
                        ?: return@withContext reactionOutcomeUnknown(command, "SLACK_REACTION_STATE_UNCONFIRMED")

                    val expectedState = when (command.action) {
                        EmojiReactionAction.ADD -> true
                        EmojiReactionAction.REMOVE -> false
                    }

                    if (initialState == expectedState) {
                        // Idempotent no-op: the requested post-state already holds,
                        // so no provider-side click happens and no re-authorization
                        // is required.
                        return@withContext ConnectorResult.Success(
                            EmojiReactionResult(
                                message = command.message,
                                emoji = command.emoji,
                                action = command.action,
                                changed = false,
                                postActionState = postStateName(expectedState),
                            ),
                        )
                    }

                    // The picker-opening click is not a provider mutation. Re-check policy
                    // immediately before the one click that actually adds/removes the reaction.
                    val step = when (command.action) {
                        EmojiReactionAction.ADD -> addReactionThroughPicker(
                            activePage,
                            target,
                            command,
                            command.emoji,
                            expectedAuthorizationDestination,
                            authorizeImmediatelyBeforeClick,
                        )
                        EmojiReactionAction.REMOVE -> removeReactionByChipClick(
                            activePage,
                            target,
                            command,
                            command.emoji,
                            expectedAuthorizationDestination,
                            authorizeImmediatelyBeforeClick,
                        )
                    }
                    step.denial?.let { return@withContext ConnectorResult.Failure(it) }
                    if (step.postState != expectedState) {
                        return@withContext ConnectorResult.Failure(
                            ConnectorError.SlackReactionOutcomeUnknown(
                                emoji = command.emoji,
                                action = command.action,
                                reason = "SLACK_REACTION_OUTCOME_UNCONFIRMED",
                            ),
                        )
                    }
                    ConnectorResult.Success(
                        EmojiReactionResult(
                            message = command.message,
                            emoji = command.emoji,
                            action = command.action,
                            changed = step.changed,
                            postActionState = postStateName(expectedState),
                        ),
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ConnectorResult.Failure(
                ConnectorError.ProviderUnavailable(
                    detail = error::class.simpleName ?: "SLACK_REACTION_PROVIDER_ERROR",
                    retryable = true,
                ),
            )
        }
    }

    private fun resolveReactionTarget(
        page: Page,
        command: EmojiReactionCommand,
        expectedWorkspaceId: String,
        currentPageUrl: String,
    ): ReactionTarget? {
        val conversation = command.message.conversation
        if (conversation.workspace.provider.id.value != "slack" ||
            conversation.workspace.id.value != expectedWorkspaceId
        ) return null

        val conversationId = currentConversationIdForSend(page, expectedWorkspaceId, currentPageUrl)
            ?: return null
        if (conversationId != conversation.id.value) return null

        val visibleKind = activeConversationKind(page, conversationId) ?: return null
        if (visibleKind != conversation.kind) return null

        val threadRootMessageId = command.message.threadRootMessageId?.value
        if (threadRootMessageId != null &&
            (!isValidMessageId(threadRootMessageId) || threadRootMessageId == command.message.id.value)
        ) return null

        return ReactionTarget(
            workspaceId = expectedWorkspaceId,
            conversationId = conversationId,
            conversationKind = conversation.kind,
            messageId = command.message.id.value,
            threadRootMessageId = threadRootMessageId,
        )
    }

    /**
     * Opens or verifies only the exact conversation thread identified by the reply reference.
     * This never changes the active conversation or falls back to a top-level message.
     */
    private fun ensureReactionThreadPane(
        page: Page,
        target: ReactionTarget,
        command: EmojiReactionCommand,
    ): Boolean {
        val rootMessageId = target.threadRootMessageId ?: return true
        val threadSelectors = config.selectors.threads ?: return false
        val currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        val thread = ThreadReference(
            rootMessage = MessageReference(
                conversation = command.message.conversation,
                id = MessageId(rootMessageId),
            ),
        )
        val observation = SlackConversationThreadPaneResolver.openOrRead(
            page = page,
            thread = thread,
            expectedWorkspace = command.message.conversation.workspace,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = config.workspaceUrl,
            conversationMessageContainerSelector = config.selectors.messageContainers,
            conversationMessageIdAttribute = config.selectors.messageIdAttribute,
            conversationMessageConversationIdAttribute =
                config.selectors.messageConversationIdAttribute ?: threadSelectors.messageConversationIdAttribute,
            selectors = threadSelectors,
            openIfMissing = true,
            timeoutMillis = config.navigationTimeoutMillis.toLong(),
        )
        if (observation.status != SlackConversationThreadPaneStatus.AVAILABLE ||
            observation.rootObservationCount != 1
        ) return false
        val entry = observation.snapshot?.entries?.singleOrNull() ?: return false
        return entry.conversationId == target.conversationId &&
            entry.rootMessageTs == rootMessageId &&
            target.messageId in entry.observedReplyMessageIds
    }

    /**
     * Return a typed name identity only from the currently active, positively READ
     * conversation and the exact message target. The sidebar route/kind and message
     * container are confirmed independently before a channel title or DM peer is read.
     */
    private fun reactionAuthorizationDestinationOnPage(
        page: Page,
        target: ReactionTarget,
        command: EmojiReactionCommand,
    ): MessagingDestination? {
        if (confirmedReactionMessage(page, target) == null) return null
        val conversation = command.message.conversation
        return when (conversation.kind) {
            ConversationKind.PUBLIC_CHANNEL,
            ConversationKind.PRIVATE_CHANNEL -> {
                val titles = page.locator(config.selectors.conversationTitle)
                if (titles.count() != 1) return null
                val title = titles.first()
                if (!runCatching { title.isVisible }.getOrDefault(false)) return null
                val channelName = runCatching {
                    title.innerText().trim().removePrefix("#").trim()
                }.getOrNull()?.takeIf(String::isNotBlank) ?: return null
                MessagingDestination.Channel(
                    workspace = conversation.workspace,
                    conversationId = ConversationId(target.conversationId),
                    channelName = channelName,
                )
            }
            ConversationKind.DIRECT_MESSAGE -> {
                val peer = activeDirectMessagePeer(page, target.conversationId) ?: return null
                MessagingDestination.User(
                    workspace = conversation.workspace,
                    userId = UserId(peer.first),
                    username = peer.second,
                )
            }
            // Group DMs authorize against the exact group conversation ID. They never
            // resolve to an individual participant or use a member's name as identity.
            ConversationKind.GROUP_DIRECT_MESSAGE -> MessagingDestination.GroupDirectMessage(
                workspace = conversation.workspace,
                conversationId = ConversationId(target.conversationId),
            )
        }
    }

    /**
     * Exact peer evidence from the configured DM introduction row, or (only when
     * those selectors are absent/unusable) the unique non-operator sender ID among
     * message containers bound to this exact 1:1 conversation.
     */
    private fun activeDirectMessagePeer(page: Page, conversationId: String): Pair<String, String?>? {
        val selectors = config.selectors
        val rowSelector = selectors.directMessagePeerRowSelector
        val memberSelector = selectors.directMessagePeerMemberSelector
        val memberIdAttribute = selectors.directMessagePeerMemberIdAttribute

        // Prefer the dedicated introduction-row proof when it has been captured.
        // This is the strongest signal because it is scoped to Slack's DM peer header.
        if (!rowSelector.isNullOrBlank() &&
            !memberSelector.isNullOrBlank() &&
            !memberIdAttribute.isNullOrBlank()
        ) {
            val introRows = page.locator(rowSelector)
            if (introRows.count() == 1) {
                val introRow = introRows.first()
                if (runCatching { introRow.isVisible }.getOrDefault(false)) {
                    val memberLinks = introRow.locator(memberSelector)
                    if (memberLinks.count() == 1) {
                        val peerLink = memberLinks.first()
                        if (runCatching { peerLink.isVisible }.getOrDefault(false)) {
                            val userId = peerLink.getAttribute(memberIdAttribute)
                                ?.takeIf(SlackUserIdFormat::isValid)
                            if (userId != null) {
                                // Username is optional metadata; canonical allowlist
                                // authorization relies on the stable Slack user ID.
                                val username = selectors.directMessagePeerUsernameSelector?.let { usernameSelector ->
                                    val usernameNodes = peerLink.locator(usernameSelector)
                                    if (usernameNodes.count() != 1) null else {
                                        val usernameNode = usernameNodes.first()
                                        if (!runCatching { usernameNode.isVisible }.getOrDefault(false)) null
                                        else runCatching {
                                            usernameNode.innerText().trim().removePrefix("@").trim()
                                        }.getOrNull()?.takeIf(String::isNotBlank)
                                    }
                                }
                                return userId to username
                            }
                        }
                    }
                }
            }
        }

        // Fallback proof: a 1:1 DM has exactly one participant other than the
        // configured operator. Use only author IDs from message containers explicitly
        // bound to this exact conversation; never use display names, arbitrary page
        // links, or the D… conversation ID as a user identity.
        val messageConversationAttribute = selectors.messageConversationIdAttribute
            ?.takeIf(String::isNotBlank) ?: return null
        if (!SlackUserIdFormat.isValid(config.currentUserId)) return null
        val messages = page.locator(selectors.messageContainers)
        val participantIds = mutableListOf<String>()
        for (index in 0 until messages.count()) {
            val message = messages.nth(index)
            if (message.getAttribute(messageConversationAttribute) != conversationId) continue
            val senderNodes = message.locator(selectors.senderIdSelector)
            if (senderNodes.count() != 1) continue
            val senderId = senderNodes.first().getAttribute(selectors.senderIdAttribute)
                ?.takeIf(SlackUserIdFormat::isValid)
                ?: continue
            participantIds += senderId
        }
        return resolveOneToOneDmPeerId(config.currentUserId, participantIds)?.let { it to null }
    }

    private fun reactionTargetFailure(command: EmojiReactionCommand, reason: String): ConnectorResult.Failure =
        ConnectorResult.Failure(
            ConnectorError.SlackReactionTargetNotConfirmed(
                workspaceId = command.message.conversation.workspace.id.value,
                conversationId = command.message.conversation.id.value,
                messageId = command.message.id.value,
                reason = reason,
            ),
        )

    private fun reactionOutcomeUnknown(
        command: EmojiReactionCommand,
        reason: String,
    ): ConnectorResult.Failure =
        ConnectorResult.Failure(
            ConnectorError.SlackReactionOutcomeUnknown(
                emoji = command.emoji,
                action = command.action,
                reason = reason,
            ),
        )

    private fun reactionFailure(code: String): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code, code, retryable = false))

    private fun postStateName(operatorReacted: Boolean): String =
        if (operatorReacted) POST_STATE_ADDED else POST_STATE_REMOVED

    /**
     * Confirms the currently open conversation row carries a positive READ state.
     * Fails closed when the read-state evidence is absent, the row is not visible
     * or the explicit attribute is configured but does not match the read value.
     */
    private fun activeConversationIsRead(page: Page, conversationId: String): Boolean {
        val selectors = config.selectors
        val rows = page.locator(selectors.conversationItems)
        val matchingRows = buildList {
            for (index in 0 until rows.count()) {
                val row = rows.nth(index)
                if (row.getAttribute(selectors.conversationIdAttribute) != conversationId) continue
                if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                add(row)
            }
        }
        // Duplicate visible navigation rows are ambiguous evidence, not a reason to
        // select the first matching conversation and authorize a provider mutation.
        val row = matchingRows.singleOrNull() ?: return false
        // An explicit UNREAD marker always blocks. When Slack exposes no dedicated
        // read-state attribute, the selected sidebar row is positive evidence that this
        // exact conversation is already open (and therefore has been marked read by Slack).
        // Keep this fallback scoped to the active conversation only; it is never used to
        // authorize navigation to another row.
        return when (explicitConversationReadState(row, selectors)) {
            SlackConversationReadState.READ -> true
            SlackConversationReadState.UNREAD -> false
            SlackConversationReadState.UNKNOWN ->
                // The selected-row fallback is valid only when the repository profile
                // has no read-state selector at all. If Slack exposes the attribute but
                // its value is missing/unrecognized, that is UNKNOWN evidence and must
                // remain fail-closed rather than being upgraded to READ by selection.
                selectors.conversationReadStateAttribute.isNullOrBlank() &&
                    runCatching {
                        row.getAttribute("data-qa-channel-sidebar-channel-is-selected") == "true"
                    }.getOrDefault(false)
        }
    }

    /**
     * Finds the exact visible message container inside the open conversation.
     * The message must carry both the message identity and the conversation scope
     * attribute; a missing scope keeps the target unconfirmed.
     */
    private fun findVisibleMessageContainer(
        page: Page,
        conversationId: String,
        messageId: String,
        threadRootMessageId: String? = null,
    ): Locator? {
        if (threadRootMessageId != null) {
            val threadSelectors = config.selectors.threads ?: return null
            val panes = page.locator(threadSelectors.conversationThreadPaneSelector)
            val matchingMessages = buildList {
                for (paneIndex in 0 until panes.count()) {
                    val pane = panes.nth(paneIndex)
                    if (!runCatching { pane.isVisible }.getOrDefault(false)) continue

                    // The pane is bound by both conversation and exact root timestamp.
                    val composers = pane.locator(threadSelectors.replyComposerSelector)
                    val owningComposers = buildList {
                        for (composerIndex in 0 until composers.count()) {
                            val composer = composers.nth(composerIndex)
                            if (!runCatching { composer.isVisible }.getOrDefault(false)) continue
                            if (composer.getAttribute(threadSelectors.replyComposerChannelIdAttribute) == conversationId &&
                                composer.getAttribute(threadSelectors.replyComposerRootTimestampAttribute) == threadRootMessageId
                            ) add(composer)
                        }
                    }
                    if (owningComposers.size != 1) continue

                    val messages = pane.locator(threadSelectors.messageContainer)
                    for (messageIndex in 0 until messages.count()) {
                        val message = messages.nth(messageIndex)
                        if (!runCatching { message.isVisible }.getOrDefault(false)) continue
                        if (message.getAttribute(threadSelectors.messageConversationIdAttribute) != conversationId) continue
                        if (message.getAttribute(threadSelectors.messageIdAttribute) != messageId) continue
                        add(message)
                    }
                }
            }
            // Never use a similarly numbered top-level message or a different thread pane.
            return matchingMessages.singleOrNull()
        }

        val conversationAttribute = config.selectors.messageConversationIdAttribute ?: return null
        val messages = page.locator(config.selectors.messageContainers)
        val matchingMessages = buildList {
            for (index in 0 until messages.count()) {
                val message = messages.nth(index)
                if (message.getAttribute(conversationAttribute) != conversationId) continue
                if (message.getAttribute(config.selectors.messageIdAttribute) != messageId) continue
                if (!runCatching { message.isVisible }.getOrDefault(false)) continue
                add(message)
            }
        }
        // Slack may render hidden/virtualized duplicates. Only one visible exact
        // message container is sufficient evidence for an outbound mutation.
        return matchingMessages.singleOrNull()
    }

    /** Read the emoji identity from the chip itself or its uniquely captured child element. */
    private fun reactionEmojiValue(chip: Locator, selectors: SlackReactionsDomSelectors): String? {
        val attribute = selectors.reactionEmojiAttribute ?: return null
        val elementSelector = selectors.reactionEmojiElementSelector ?: return chip.getAttribute(attribute)
        val elements = chip.locator(elementSelector)
        if (elements.count() != 1) return null
        val element = elements.first()
        if (!runCatching { element.isVisible }.getOrDefault(false)) return null
        return element.getAttribute(attribute)
    }

    /** Parse only exact captured operator-state values; missing or unfamiliar values stay unknown. */
    private fun operatorReactedState(chip: Locator, selectors: SlackReactionsDomSelectors): Boolean? {
        val stateAttribute = selectors.operatorReactedAttribute
        if (!stateAttribute.isNullOrBlank()) {
            val value = chip.getAttribute(stateAttribute) ?: return null
            return when (value) {
                selectors.operatorReactedValue -> true
                selectors.operatorNotReactedValue -> false
                else -> null
            }
        }

        val indicatorSelector = selectors.operatorReactedIndicatorSelector ?: return null
        val indicators = chip.locator(indicatorSelector)
        if (indicators.count() > 1) return null
        return when (indicators.count()) {
            1 -> if (runCatching { indicators.first().isVisible }.getOrNull() == true) true else null
            else -> false
        }
    }

    /**
     * Reads whether the operator currently carries the exact emoji reaction on
     * the message. Returns null when the state cannot be confirmed (ambiguous
     * chips or indicators) instead of guessing.
     */
    private fun readOperatorReactionState(message: Locator, emoji: String): Boolean? {
        val reactions = config.selectors.reactions ?: return null
        val containerSelector = reactions.containerSelector ?: return null
        val buttonSelector = reactions.reactionButtonSelector ?: return null

        val containers = message.locator(containerSelector)
        if (containers.count() != 1) return null

        val buttons = containers.first().locator(buttonSelector)
        var matched: Locator? = null
        var matching = 0
        for (index in 0 until buttons.count()) {
            val button = buttons.nth(index)
            val chipEmoji = reactionEmojiValue(button, reactions) ?: return null
            if (chipEmoji == emoji) {
                matching += 1
                matched = button
            }
        }
        if (matching == 0) return false
        if (matching > 1) return null
        return operatorReactedState(matched!!, reactions)
    }

    /**
     * Opens the add-reaction picker for the exact message, selects the exact
     * emoji entry and confirms the post-click state on the same message.
     * Closes the picker explicitly when no selection could be made.
     */
    private suspend fun addReactionThroughPicker(
        page: Page,
        target: ReactionTarget,
        command: EmojiReactionCommand,
        emoji: String,
        expectedAuthorizationDestination: MessagingDestination?,
        authorizeImmediatelyBeforeClick: suspend (MessagingDestination?) -> ConnectorError?,
    ): ReactionStepResult {
        val reactions = config.selectors.reactions ?: return ReactionStepResult()
        val addButtonSelector = reactions.addReactionButtonSelector ?: return ReactionStepResult()

        // Reconfirm the exact route, conversation kind, positive READ state and
        // visible message immediately before opening the picker too.
        val message = confirmedReactionMessage(page, target) ?: return ReactionStepResult()
        val addButtons = message.locator(addButtonSelector)
        if (addButtons.count() != 1) return ReactionStepResult()
        val addControl = addButtons.first()
        if (!runCatching { addControl.isVisible }.getOrDefault(false) ||
            runCatching { addControl.isDisabled() }.getOrDefault(true)
        ) return ReactionStepResult()

        // A causal singleton is safe only when no picker is already visible before
        // this exact message's add-reaction trigger is clicked.
        val causalOwnership =
            reactions.pickerOwnershipMode == SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON
        if (causalOwnership && visibleReactionPickerRoots(page).isNotEmpty()) {
            return ReactionStepResult()
        }

        // Opening the picker reveals options; it does not add a reaction.
        try {
            addControl.click()
        } catch (_: Exception) {
            dismissReactionPicker(page)
            return ReactionStepResult()
        }

        // The binding is created only after the exact click above. In causal mode it
        // retains the actual DOM node so a replacement dialog cannot inherit ownership.
        val pickerBinding = awaitReactionPickerBinding(page, target)
            ?: run {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }
        try {
            val picker = resolveReactionPicker(page, target, pickerBinding)
                ?: run {
                    dismissReactionPicker(page)
                    return ReactionStepResult()
                }
            if (findUniqueEnabledPickerEntry(picker, emoji) == null) {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }

            // Reconfirm workspace route, exact visible message and positive READ state
            // after opening the picker. Never navigate or restore a conversation to find it.
            val refreshedMessage = confirmedReactionMessage(page, target)
            if (refreshedMessage == null) {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }
            val refreshedPicker = resolveReactionPicker(page, target, pickerBinding)
            if (refreshedPicker == null || findUniqueEnabledPickerEntry(refreshedPicker, emoji) == null) {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }
            val refreshedState = readOperatorReactionState(refreshedMessage, emoji)
                ?: run {
                    dismissReactionPicker(page)
                    return ReactionStepResult()
                }
            if (refreshedState) {
                // Another actor reached the requested state while the picker was open.
                dismissReactionPicker(page)
                return ReactionStepResult(postState = true, changed = false)
            }

            val authorizationDestination = reactionAuthorizationDestinationOnPage(page, target, command)
            authorizeImmediatelyBeforeClick(authorizationDestination)?.let { denial ->
                dismissReactionPicker(page)
                return ReactionStepResult(denial = denial)
            }

            // Authorization persists an audit record and suspends. During that gap Slack
            // UI state can change. Re-resolve the typed destination from the same active
            // conversation, and require it to match both the pre-audit evidence and the
            // destination that was evaluated before entering the provider adapter.
            val finalAuthorizationDestination = reactionAuthorizationDestinationOnPage(page, target, command)
            if (finalAuthorizationDestination != authorizationDestination ||
                (expectedAuthorizationDestination != null &&
                    finalAuthorizationDestination != expectedAuthorizationDestination)
            ) {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }

            // Revalidate the route, exact message, READ signal, picker DOM identity and
            // emoji entry immediately before the single provider-side click.
            val finalMessage = confirmedReactionMessage(page, target)
            if (finalMessage == null) {
                dismissReactionPicker(page)
                return ReactionStepResult()
            }
            val finalState = readOperatorReactionState(finalMessage, emoji)
                ?: run {
                    dismissReactionPicker(page)
                    return ReactionStepResult()
                }
            if (finalState) {
                dismissReactionPicker(page)
                return ReactionStepResult(postState = true, changed = false)
            }
            val finalPicker = resolveReactionPicker(page, target, pickerBinding)
                ?: run {
                    dismissReactionPicker(page)
                    return ReactionStepResult()
                }
            val finalEntry = findUniqueEnabledPickerEntry(finalPicker, emoji)
                ?: run {
                    dismissReactionPicker(page)
                    return ReactionStepResult()
                }

            // A click exception can occur after the browser delivered the click. Observe the
            // resulting state, but never retry: a duplicate click would toggle the reaction off.
            val clicked = runCatching { finalEntry.click() }.isSuccess
            val postState = awaitReactionState(page, target, emoji, expectedState = true)
            return if (clicked && postState == true) {
                ReactionStepResult(postState = true, changed = true)
            } else {
                // If Playwright reported a click failure, the state may have changed because
                // another actor reacted. Never claim our operation succeeded or retry it.
                ReactionStepResult()
            }
        } finally {
            pickerBinding.dispose()
        }
    }

    /**
     * Return only visible picker roots. Hidden stale overlays are not ownership evidence.
     */
    private fun visibleReactionPickerRoots(page: Page): List<Locator> {
        val selectors = config.selectors.reactions ?: return emptyList()
        val rootSelector = selectors.pickerRootSelector ?: return emptyList()
        val roots = page.locator(rootSelector)
        return buildList {
            for (index in 0 until roots.count()) {
                val root = roots.nth(index)
                if (runCatching { root.isVisible }.getOrDefault(false)) add(root)
            }
        }
    }

    /**
     * Resolve a picker only after the configured ownership proof is available.
     * The causal mode retains an ElementHandle to the unique node created after the
     * trigger click, then requires that exact node to remain the sole visible picker.
     */
    private fun awaitReactionPickerBinding(page: Page, target: ReactionTarget): ReactionPickerBinding? {
        val reactions = config.selectors.reactions ?: return null
        val deadline = System.nanoTime() + (config.navigationTimeoutMillis * 1_000_000.0).toLong()
        while (true) {
            when (reactions.pickerOwnershipMode) {
                SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES -> {
                    if (findBoundReactionPicker(page, target) != null) {
                        return ReactionPickerBinding(reactions.pickerOwnershipMode)
                    }
                }
                SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON -> {
                    val visible = visibleReactionPickerRoots(page)
                    if (visible.size > 1) return null
                    if (visible.size == 1) {
                        val handle = runCatching { visible.single().elementHandle() }.getOrNull() ?: return null
                        return ReactionPickerBinding(reactions.pickerOwnershipMode, handle)
                    }
                }
            }
            if (System.nanoTime() >= deadline) return null
            try {
                page.waitForTimeout(50.0)
            } catch (_: Exception) {
                return null
            }
        }
    }

    /** Re-resolve the exact picker and, in causal mode, verify DOM-node identity. */
    private fun resolveReactionPicker(
        page: Page,
        target: ReactionTarget,
        binding: ReactionPickerBinding,
    ): Locator? {
        return when (binding.mode) {
            SlackReactionPickerOwnershipMode.EXPLICIT_TARGET_ATTRIBUTES ->
                findBoundReactionPicker(page, target)
            SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON -> {
                val original = binding.elementHandle ?: return null
                val visible = visibleReactionPickerRoots(page)
                if (visible.size != 1) return null
                val current = runCatching { visible.single().elementHandle() }.getOrNull() ?: return null
                val sameNode = try {
                    (original.evaluate("(original, candidate) => original === candidate", current) as? Boolean) == true
                } catch (_: Exception) {
                    false
                } finally {
                    runCatching { current.dispose() }
                }
                if (sameNode) visible.single() else null
            }
        }
    }

    /**
     * Resolve exactly one visible picker and require that its captured owner attributes
     * identify this exact message and conversation. A merely unique global picker is
     * not accepted in explicit-owner mode.
     */
    private fun findBoundReactionPicker(page: Page, target: ReactionTarget): Locator? {
        val selectors = config.selectors.reactions ?: return null
        val messageIdAttribute = selectors.pickerMessageIdAttribute ?: return null
        val conversationIdAttribute = selectors.pickerConversationIdAttribute ?: return null
        val visibleRoots = visibleReactionPickerRoots(page)
        if (visibleRoots.size != 1) return null
        val root = visibleRoots.single()
        if (root.getAttribute(messageIdAttribute) != target.messageId) return null
        if (root.getAttribute(conversationIdAttribute) != target.conversationId) return null
        return root
    }

    /** Return one visible, enabled, exact emoji entry from an already-bound picker. */
    private fun findUniqueEnabledPickerEntry(picker: Locator, emoji: String): Locator? {
        val selectors = config.selectors.reactions ?: return null
        val entrySelector = selectors.pickerEmojiSelector ?: return null
        val emojiAttribute = selectors.pickerEmojiAttribute ?: return null
        val entries = picker.locator(entrySelector)
        val matches = buildList {
            for (index in 0 until entries.count()) {
                val candidate = entries.nth(index)
                if (candidate.getAttribute(emojiAttribute) == emoji) add(candidate)
            }
        }
        if (matches.size != 1) return null
        val entry = matches.single()
        if (!runCatching { entry.isVisible }.getOrDefault(false)) return null
        if (runCatching { entry.isDisabled() }.getOrDefault(true)) return null
        return entry
    }

    /**
     * Removes only the exact, uniquely identified chip on the already-open READ conversation.
     * The click is not retried when its outcome is ambiguous.
     */
    private suspend fun removeReactionByChipClick(
        page: Page,
        target: ReactionTarget,
        command: EmojiReactionCommand,
        emoji: String,
        expectedAuthorizationDestination: MessagingDestination?,
        authorizeImmediatelyBeforeClick: suspend (MessagingDestination?) -> ConnectorError?,
    ): ReactionStepResult {
        val reactions = config.selectors.reactions ?: return ReactionStepResult()
        val buttonSelector = reactions.reactionButtonSelector ?: return ReactionStepResult()
        val containerSelector = reactions.containerSelector ?: return ReactionStepResult()

        val message = confirmedReactionMessage(page, target) ?: return ReactionStepResult()
        val initialState = readOperatorReactionState(message, emoji) ?: return ReactionStepResult()
        if (!initialState) return ReactionStepResult(postState = false, changed = false)

        val containers = message.locator(containerSelector)
        if (containers.count() != 1) return ReactionStepResult()
        val buttons = containers.first().locator(buttonSelector)
        var entry: Locator? = null
        var matches = 0
        for (index in 0 until buttons.count()) {
            val button = buttons.nth(index)
            val chipEmoji = reactionEmojiValue(button, reactions) ?: return ReactionStepResult()
            if (chipEmoji == emoji) {
                matches += 1
                entry = button
            }
        }
        if (matches != 1) return ReactionStepResult()
        val chip = entry!!
        if (!runCatching { chip.isVisible }.getOrDefault(false) ||
            runCatching { chip.isDisabled() }.getOrDefault(true)
        ) return ReactionStepResult()
        if (operatorReactedState(chip, reactions) != true) return ReactionStepResult()

        val refreshedMessage = confirmedReactionMessage(page, target) ?: return ReactionStepResult()
        val refreshedState = readOperatorReactionState(refreshedMessage, emoji) ?: return ReactionStepResult()
        if (!refreshedState) return ReactionStepResult(postState = false, changed = false)

        val authorizationDestination = reactionAuthorizationDestinationOnPage(page, target, command)
        authorizeImmediatelyBeforeClick(authorizationDestination)?.let { denial ->
            return ReactionStepResult(denial = denial)
        }

        // The authorization/audit callback suspends. Re-resolve the name and exact
        // conversation peer after it returns; a rename or peer switch invalidates
        // the approval even when the canonical conversation ID remains the same.
        val finalAuthorizationDestination = reactionAuthorizationDestinationOnPage(page, target, command)
        if (finalAuthorizationDestination != authorizationDestination ||
            (expectedAuthorizationDestination != null &&
                finalAuthorizationDestination != expectedAuthorizationDestination)
        ) return ReactionStepResult()

        // Re-read the route, positive READ state and exact message after authorization,
        // then resolve the operator's own reaction chip again instead of a stale locator.
        val finalMessage = confirmedReactionMessage(page, target) ?: return ReactionStepResult()
        val finalState = readOperatorReactionState(finalMessage, emoji) ?: return ReactionStepResult()
        if (!finalState) return ReactionStepResult(postState = false, changed = false)

        val finalContainers = finalMessage.locator(containerSelector)
        if (finalContainers.count() != 1) return ReactionStepResult()
        val finalButtons = finalContainers.first().locator(buttonSelector)
        var finalChip: Locator? = null
        var finalMatches = 0
        for (index in 0 until finalButtons.count()) {
            val button = finalButtons.nth(index)
            val chipEmoji = reactionEmojiValue(button, reactions) ?: return ReactionStepResult()
            if (chipEmoji == emoji) {
                finalMatches += 1
                finalChip = button
            }
        }
        if (finalMatches != 1) return ReactionStepResult()
        val confirmedChip = finalChip!!
        if (!runCatching { confirmedChip.isVisible }.getOrDefault(false) ||
            runCatching { confirmedChip.isDisabled() }.getOrDefault(true)
        ) return ReactionStepResult()
        if (operatorReactedState(confirmedChip, reactions) != true) return ReactionStepResult()

        val clicked = runCatching { confirmedChip.click() }.isSuccess
        val postState = awaitReactionState(page, target, emoji, expectedState = false)
        return if (clicked && postState == false) {
            ReactionStepResult(postState = false, changed = true)
        } else {
            // An uncertain click is never reported as a successful removal.
            ReactionStepResult()
        }
    }

    private fun confirmedReactionMessage(page: Page, target: ReactionTarget): Locator? {
        val currentPageUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        if (currentConversationIdForSend(page, target.workspaceId, currentPageUrl) != target.conversationId) return null
        if (activeConversationKind(page, target.conversationId) != target.conversationKind) return null
        if (!activeConversationIsRead(page, target.conversationId)) return null
        return findVisibleMessageContainer(
            page,
            target.conversationId,
            target.messageId,
            target.threadRootMessageId,
        )
    }

    /** Return the unique visible navigation-row kind for an exact conversation ID. */
    private fun activeConversationKind(page: Page, conversationId: String): ConversationKind? {
        val rows = page.locator(config.selectors.conversationItems)
        val matchingRows = buildList {
            for (index in 0 until rows.count()) {
                val row = rows.nth(index)
                if (row.getAttribute(config.selectors.conversationIdAttribute) != conversationId) continue
                if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                add(row)
            }
        }
        val row = matchingRows.singleOrNull() ?: return null
        val kindText = row.getAttribute(config.selectors.conversationKindAttribute) ?: return null
        return runCatching { parseConversationKind(kindText) }.getOrNull()
    }

    /** Escape closes the picker without introducing another provider-side click. */
    private fun dismissReactionPicker(page: Page) {
        runCatching { page.keyboard().press("Escape") }
    }

    /**
     * Re-reads the exact message until the operator reaction state is
     * unambiguously confirmed. Returns the confirmed operator state
     * (true = operator carries the emoji, false = not) or null when the state
     * stays ambiguous past the settle window. The caller compares the confirmed
     * state against the action's expected post-state. Runs on the shared
     * browser dispatcher thread.
     */
    private fun awaitReactionState(
        page: Page,
        target: ReactionTarget,
        emoji: String,
        expectedState: Boolean,
    ): Boolean? {
        val deadline = System.currentTimeMillis() + REACTION_SETTLE_TIMEOUT_MILLIS
        var lastKnownState: Boolean? = null
        while (System.currentTimeMillis() < deadline) {
            val message = confirmedReactionMessage(page, target) ?: return null
            val state = readOperatorReactionState(message, emoji)
            if (state == expectedState) return state
            if (state != null) lastKnownState = state
            try {
                Thread.sleep(REACTION_SETTLE_POLL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        // A known but unexpected state is returned only so the caller can fail closed;
        // it must never be treated as confirmation of the requested action.
        return lastKnownState
    }

    private data class ReactionTarget(
        val workspaceId: String,
        val conversationId: String,
        val conversationKind: ConversationKind,
        val messageId: String,
        val threadRootMessageId: String? = null,
    )

    private data class ReactionPickerBinding(
        val mode: SlackReactionPickerOwnershipMode,
        val elementHandle: ElementHandle? = null,
    ) {
        fun dispose() {
            runCatching { elementHandle?.dispose() }
        }
    }

    private data class ReactionStepResult(
        val postState: Boolean? = null,
        val changed: Boolean = false,
        val denial: ConnectorError? = null,
    )


    /**
     * Navigate only to the exact workspace-scoped destination requested by the caller.
     * A 1:1 DM may be located by a stable sidebar peer USER ID, or by a unique visible
     * name-matched candidate row when that selector is unavailable. The active conversation's
     * exact peer USER ID must then be verified before sending; names never authorize a send.
     * Group DMs are located by exact conversation ID and use their separate identity rules.
     */
    private fun ensureSendTargetConversation(
        page: Page,
        command: SendMessageCommand,
        expectedWorkspaceId: String,
        traceId: String,
    ): Boolean {
        val destination = command.destination
        if (destination.workspace.provider.id.value != "slack" ||
            destination.workspace.id.value != expectedWorkspaceId
        ) return false
        val currentUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        val currentId = currentConversationIdForSend(page, expectedWorkspaceId, currentUrl)
        if (currentId != null) {
            if (resolveSendTarget(page, command, expectedWorkspaceId, currentUrl) != null) return true

            // If the exact requested channel/group is already open but its live identity
            // evidence is incomplete or inconsistent, fail closed in place. Clicking the
            // same sidebar row cannot repair a missing peer/member proof and may change
            // read state as a side effect.
            val requestedConversationId = when (destination) {
                is MessagingDestination.Channel -> destination.conversationId.value
                is MessagingDestination.GroupDirectMessage -> destination.conversationId.value
                is MessagingDestination.User -> null
            }
            if (requestedConversationId != null && currentId == requestedConversationId) return false
        }

        val selectors = config.selectors
        val hasSidebarPeerIdentitySelectors =
            !selectors.directMessageSidebarPeerSelector.isNullOrBlank() &&
                !selectors.directMessageSidebarPeerMemberIdAttribute.isNullOrBlank()
        val rows = page.locator(selectors.conversationItems)
        val matchingRows = buildList {
            for (index in 0 until rows.count()) {
                val row = rows.nth(index)
                if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                val id = row.getAttribute(selectors.conversationIdAttribute)
                    ?.takeIf(::isValidConversationId) ?: continue
                val kindText = row.getAttribute(selectors.conversationKindAttribute) ?: continue
                val rowKind = runCatching { parseConversationKind(kindText) }.getOrNull() ?: continue
                val matchesDestination = when (destination) {
                    is MessagingDestination.User -> {
                        if (rowKind != ConversationKind.DIRECT_MESSAGE) {
                            false
                        } else {
                            val peerByStableId = if (hasSidebarPeerIdentitySelectors) {
                                val peerNodes = row.locator(requireNotNull(selectors.directMessageSidebarPeerSelector))
                                peerNodes.count() == 1 &&
                                    peerNodes.first().getAttribute(
                                        requireNotNull(selectors.directMessageSidebarPeerMemberIdAttribute),
                                    ) == destination.userId.value
                            } else {
                                false
                            }
                            val labelCandidate = if (hasSidebarPeerIdentitySelectors) {
                                false
                            } else {
                                directMessageSidebarNameMatches(
                                    rowLabel = runCatching { row.innerText().trim() }.getOrDefault(""),
                                    displayName = destination.displayName,
                                    username = destination.username,
                                )
                            }
                            peerByStableId || labelCandidate
                        }
                    }
                    is MessagingDestination.Channel ->
                        id == destination.conversationId.value &&
                            rowKind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
                    is MessagingDestination.GroupDirectMessage ->
                        supportsGroupDirectMessageSend &&
                            id == destination.conversationId.value &&
                            rowKind == ConversationKind.GROUP_DIRECT_MESSAGE
                }
                if (matchesDestination) add(row)
            }
        }
        if (matchingRows.isEmpty() && destination is MessagingDestination.User) {
            return openDirectMessageFromPeopleSearch(
                page = page,
                destination = destination,
                expectedWorkspaceId = expectedWorkspaceId,
                traceId = traceId,
            )
        }
        val row = matchingRows.singleOrNull() ?: return false
        val id = row.getAttribute(selectors.conversationIdAttribute)
            ?.takeIf(::isValidConversationId) ?: return false
        val kindText = row.getAttribute(selectors.conversationKindAttribute) ?: return false
        val kind = runCatching { parseConversationKind(kindText) }.getOrNull() ?: return false
        val target = SlackConversationTarget(
            id = id,
            name = runCatching { row.innerText().trim() }.getOrDefault(id),
            kind = kind,
            hasHref = !row.getAttribute("href").isNullOrBlank(),
            readState = explicitConversationReadState(row, selectors),
            isStarred = explicitConversationStarredState(row, selectors),
            sectionId = explicitConversationSectionId(row, selectors),
        )
        val navigationSucceeded = if (config.mockFixturePath != null) {
            val mockWorkspaceId = extractMockWorkspaceId(config.workspaceUrl) ?: return false
            activateMockFixtureConversation(traceId, page, row, target, mockWorkspaceId)
        } else {
            activateLiveConversation(traceId, page, row, target, expectedWorkspaceId)
        }
        if (!navigationSucceeded) return false
        val navigatedUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        val actualId = currentConversationIdForSend(page, expectedWorkspaceId, navigatedUrl) ?: return false
        val userPeerVerified = when (destination) {
            is MessagingDestination.User -> {
                val sidebarPeerId = if (hasSidebarPeerIdentitySelectors) {
                    val peerNodes = row.locator(requireNotNull(selectors.directMessageSidebarPeerSelector))
                    if (peerNodes.count() == 1) {
                        peerNodes.first().getAttribute(
                            requireNotNull(selectors.directMessageSidebarPeerMemberIdAttribute),
                        )
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (hasSidebarPeerIdentitySelectors) {
                    sidebarPeerId == destination.userId.value
                } else {
                    activeDirectMessagePeer(page, id)?.first == destination.userId.value
                }
            }
            else -> true
        }
        return actualId == id &&
            activeConversationKind(page, id) == kind &&
            activeConversationIsRead(page, id) &&
            userPeerVerified
    }

    /**
     * Primary recipient navigation flow: click "+" beside Direct messages, type in
     * the New message "To" field, then select the exact canonical user suggestion.
     * This is Slack's workspace people-recipient search and does not submit a global search.
     */
    private fun openDirectMessageFromNewMessageComposer(
        page: Page,
        destination: MessagingDestination.User,
        expectedWorkspaceId: String,
        traceId: String,
    ): Boolean {
        val search = config.selectors.userSearch ?: return false
        val buttonSelector = search.newMessageButtonSelector ?: return false
        val inputSelector = search.newMessageRecipientInputSelector ?: return false
        val resultSelector = search.newMessageRecipientResultItemsSelector ?: return false
        val idAttribute = search.newMessageRecipientUserIdAttribute ?: return false
        if (!SlackUserIdFormat.isValid(destination.userId.value)) return false

        val originalConversationId = currentConversationIdForSend(
            page,
            expectedWorkspaceId,
            if (config.mockFixturePath != null) config.workspaceUrl else page.url(),
        )
        return try {
            val input = uniqueVisibleRecipientInput(page, inputSelector)
                ?: run {
                    val button = uniqueVisibleEnabledAction(
                        page = page,
                        preferredSelector = buttonSelector,
                    ) ?: return false
                    button.click()
                    uniqueVisibleRecipientInput(page, inputSelector) ?: return false
                }
            input.waitFor(
                Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout(config.navigationTimeoutMillis),
            )
            val query = sequenceOf(destination.username, destination.displayName)
                .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
                .firstOrNull()
                ?: destination.userId.value
            input.fill(query)
            val appliedQuery = runCatching { input.inputValue() }
                .getOrElse { runCatching { input.innerText() }.getOrDefault("") }
            if (appliedQuery.trim() != query.trim()) return false

            val rows = page.locator(resultSelector)
            waitForVisiblePeopleSearchResults(rows)
            val visibleRows = (0 until rows.count().coerceAtMost(100))
                .map { rows.nth(it) }
                .filter { runCatching { it.isVisible && it.isEnabled }.getOrDefault(false) }
            val exactRows = visibleRows.filter { row ->
                findUserIdOnResultOrAncestors(row, idAttribute) == destination.userId.value
            }
            val row = exactRows.singleOrNull() ?: return false

            // Selection is a navigation-only click. It is never followed by Enter or Send
            // here; the route and DM peer must independently prove the selected identity.
            row.click()
            val deadline = System.nanoTime() + (config.navigationTimeoutMillis * 1_000_000).toLong()
            var openedConversationId: String? = null
            while (System.nanoTime() < deadline) {
                val route = currentConversationIdForSend(
                    page,
                    expectedWorkspaceId,
                    if (config.mockFixturePath != null) config.workspaceUrl else page.url(),
                )
                if (route != null && route != originalConversationId &&
                    route.startsWith("D") &&
                    activeConversationKind(page, route) == ConversationKind.DIRECT_MESSAGE &&
                    activeDirectMessagePeer(page, route)?.first == destination.userId.value &&
                    activeConversationIsRead(page, route)
                ) {
                    openedConversationId = route
                    break
                }
                page.waitForTimeout(50.0)
            }
            val confirmed = openedConversationId != null &&
                (config.mockFixturePath != null || isConfiguredWorkspacePage(page.url()))
            emitDiagnostic(
                traceId = traceId,
                stage = "DM_NEW_MESSAGE_RECIPIENT_OPEN",
                outcome = if (confirmed) "SUCCEEDED" else "NOT_CONFIRMED",
                conversationId = openedConversationId,
                reasonCode = if (confirmed) null else "NEW_MESSAGE_SELECTION_DID_NOT_OPEN_VERIFIED_DM",
            )
            confirmed
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "DM_NEW_MESSAGE_RECIPIENT_OPEN",
                outcome = "FAILED",
                reasonCode = error.message?.takeIf { it.matches(Regex("^[A-Z0-9_]{1,80}$")) }
                    ?: error::class.simpleName ?: "NEW_MESSAGE_RECIPIENT_OPEN_FAILED",
            )
            false
        }
    }

    /**
     * Opens a 1:1 DM from the capture-backed people search when the exact peer is not
     * already represented in the visible sidebar. The result row is selected by canonical
     * Slack USER ID, never by display-name ordering. A captured per-result action opens the
     * conversation; the resulting workspace route and DM header peer are revalidated before
     * the caller proceeds to the composer and final outbound authorization boundary.
     */
    private fun openDirectMessageFromPeopleSearch(
        page: Page,
        destination: MessagingDestination.User,
        expectedWorkspaceId: String,
        traceId: String,
    ): Boolean {
        val search = config.selectors.userSearch ?: return false
        // An explicit action selector is preferred when captured. Slack's autocomplete
        // also supports delegated clicks on the exact member-name result itself, so the
        // result node is a safe fallback when no dedicated action was captured.
        val openActionSelector = search.openDirectMessageSelector
        if (!runCatching { search.validate() }.isSuccess) return false
        if (!SlackUserIdFormat.isValid(destination.userId.value)) return false
        if (config.mockFixturePath == null && !isConfiguredWorkspacePage(page.url())) return false

        // Preferred navigation route: Direct messages "+" -> New message -> To.
        // Slack resolves the recipient from the contextual To menu without Enter.
        if (openDirectMessageFromNewMessageComposer(
                page = page,
                destination = destination,
                expectedWorkspaceId = expectedWorkspaceId,
                traceId = traceId,
            )
        ) {
            return true
        }

        val originalConversationId = currentConversationIdForSend(
            page,
            expectedWorkspaceId,
            if (config.mockFixturePath != null) config.workspaceUrl else page.url(),
        )
        return try {
            val trigger = page.locator(search.searchTriggerSelector)
            if (trigger.count() != 1 || !runCatching { trigger.first().isVisible }.getOrDefault(false)) {
                return false
            }
            trigger.first().click()
            val input = page.locator(search.searchInputSelector)
            if (input.count() != 1) return false
            input.first().waitFor(
                Locator.WaitForOptions()
                    .setState(WaitForSelectorState.VISIBLE)
                    .setTimeout(config.navigationTimeoutMillis),
            )
            val query = sequenceOf(destination.username, destination.displayName)
                .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
                .firstOrNull()
                ?: destination.userId.value
            input.first().fill(query)
            val appliedQuery = runCatching { input.first().inputValue() }
                .getOrElse { runCatching { input.first().innerText() }.getOrDefault("") }
            if (appliedQuery.trim() != query.trim()) return false

            // Select from the contextual user suggestions while the query is still
            // in the global search dropdown. Do not submit Enter: that opens general Slack
            // search (messages/files/channels), not the all-users recipient directory.
            val rows = page.locator(search.userResultItemsSelector)
            waitForVisiblePeopleSearchResults(rows)
            val visibleRows = (0 until rows.count().coerceAtMost(100))
                .map { rows.nth(it) }
                .filter { runCatching { it.isVisible }.getOrDefault(false) }
            val exactMatches = visibleRows.filter { result ->
                findUserIdOnResultOrAncestors(result, search.userIdAttribute) == destination.userId.value
            }
            val queryLabel = normalizeSlackSearchLabel(query)
            val resultRow = when {
                exactMatches.size == 1 -> exactMatches.single()
                exactMatches.isNotEmpty() -> return false
                // Some Slack global-search surfaces expose only a member_name node and
                // do not render any canonical member ID in the suggestion DOM. In that
                // case, a single exact name match may be clicked as navigation only;
                // the opened DM header must still prove the requested U... ID below.
                visibleRows.none { findUserIdOnResultOrAncestors(it, search.userIdAttribute) != null } -> {
                    val exactNameRows = visibleRows.filter { result ->
                        normalizeSlackSearchLabel(
                            runCatching { result.innerText().trim() }.getOrDefault(""),
                        ) == queryLabel
                    }
                    when {
                        exactNameRows.size == 1 -> exactNameRows.single()
                        // The submitted People page has already filtered by the username.
                        // A sole rendered display-name row is only a navigation candidate;
                        // the opened 1:1 DM header must still prove the canonical user ID.
                        exactNameRows.isEmpty() && visibleRows.size == 1 -> visibleRows.single()
                        else -> return false
                    }
                }
                else -> return false
            }
            val openAction = openActionSelector?.let { resultRow.locator(it) } ?: resultRow
            if (openAction.count() != 1 ||
                !runCatching { openAction.first().isVisible && openAction.first().isEnabled }.getOrDefault(false)
            ) return false

            // Click only the unique result carrying the requested canonical member ID.
            // If Slack opens a profile rather than a DM, the route/peer checks below fail
            // and no message is sent. Never retry an ambiguous navigation click.
            openAction.first().click()
            val deadline = System.nanoTime() + (config.navigationTimeoutMillis * 1_000_000).toLong()
            var openedConversationId: String? = null
            while (System.nanoTime() < deadline) {
                val route = currentConversationIdForSend(
                    page,
                    expectedWorkspaceId,
                    if (config.mockFixturePath != null) config.workspaceUrl else page.url(),
                )
                if (route != null && route != originalConversationId &&
                    route.startsWith("D") &&
                    activeConversationKind(page, route) == ConversationKind.DIRECT_MESSAGE &&
                    activeDirectMessagePeer(page, route)?.first == destination.userId.value &&
                    activeConversationIsRead(page, route)
                ) {
                    openedConversationId = route
                    break
                }
                page.waitForTimeout(50.0)
            }
            val confirmed = openedConversationId != null &&
                (config.mockFixturePath != null || isConfiguredWorkspacePage(page.url()))
            emitDiagnostic(
                traceId = traceId,
                stage = "DM_PEOPLE_SEARCH_OPEN",
                outcome = if (confirmed) "SUCCEEDED" else "FAILED",
                conversationId = openedConversationId,
                reasonCode = if (confirmed) null else "DM_ROUTE_OR_PEER_NOT_CONFIRMED",
            )
            confirmed
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "DM_PEOPLE_SEARCH_OPEN",
                outcome = "FAILED",
                reasonCode = error::class.simpleName ?: "DM_PEOPLE_SEARCH_FAILED",
            )
            false
        } finally {
            // Search UI dismissal is safe only when it does not navigate away from the newly
            // opened DM. Escape is not used after a successful route transition.
            val current = currentConversationIdForSend(
                page,
                expectedWorkspaceId,
                if (config.mockFixturePath != null) config.workspaceUrl else page.url(),
            )
            if (current == originalConversationId) runCatching { page.keyboard().press("Escape") }
        }
    }

    /**
     * Optional defense-in-depth check for destinations that carry an approved member set.
     * When configured, the complete member list must be visible, unique, count-matched and
     * bound to the exact conversation. Canonical-ID group sends do not require this optional
     * profile: the exact workspace conversation ID, active route/kind, READ gate and composer
     * binding identify the recipient without inferring members from message authors or names.
     */
    private fun readGroupDirectMessageParticipantIds(page: Page, conversationId: String): List<String>? {
        val selectors = config.selectors
        val containerSelector = selectors.groupDmParticipantsContainerSelector ?: return null
        val conversationIdAttribute = selectors.groupDmParticipantsConversationIdAttribute ?: return null
        val countAttribute = selectors.groupDmParticipantsCountAttribute ?: return null
        val memberSelector = selectors.groupDmParticipantMemberSelector ?: return null
        val memberIdAttribute = selectors.groupDmParticipantMemberIdAttribute ?: return null
        val containers = page.locator(containerSelector)
        val matches = buildList {
            for (index in 0 until containers.count()) {
                val container = containers.nth(index)
                if (runCatching { container.isVisible }.getOrDefault(false) &&
                    container.getAttribute(conversationIdAttribute) == conversationId
                ) add(container)
            }
        }
        val container = matches.singleOrNull() ?: return null
        val expectedCount = container.getAttribute(countAttribute)?.toIntOrNull()
            ?.takeIf { it >= 2 } ?: return null
        val nodes = container.locator(memberSelector)
        if (nodes.count() != expectedCount) return null
        val members = buildList {
            for (index in 0 until nodes.count()) {
                val node = nodes.nth(index)
                if (!runCatching { node.isVisible }.getOrDefault(false)) return null
                val id = node.getAttribute(memberIdAttribute)
                    ?.takeIf(SlackUserIdFormat::isValid) ?: return null
                add(id)
            }
        }
        if (members.size != expectedCount || members.distinct().size != expectedCount) return null
        return members.sorted()
    }

    private fun resolveSendTarget(
        page: Page,
        command: SendMessageCommand,
        expectedWorkspaceId: String,
        currentPageUrl: String,
    ): SendTarget? {
        val destination = command.destination
        if (destination.workspace.provider.id.value != "slack" ||
            destination.workspace.id.value != expectedWorkspaceId
        ) return null
        val conversationId = currentConversationIdForSend(page, expectedWorkspaceId, currentPageUrl)
            ?: return null
        val navigationRows = page.locator(config.selectors.conversationItems)
        val matchingRows = buildList {
            for (index in 0 until navigationRows.count()) {
                val row = navigationRows.nth(index)
                if (row.getAttribute(config.selectors.conversationIdAttribute) == conversationId &&
                    runCatching { row.isVisible }.getOrDefault(false)
                ) add(row)
            }
        }
        val row = matchingRows.singleOrNull() ?: return null
        val kindText = row.getAttribute(config.selectors.conversationKindAttribute) ?: return null
        val kind = runCatching { parseConversationKind(kindText) }.getOrNull() ?: return null
        if (!activeConversationIsRead(page, conversationId)) return null

        return when (destination) {
            is MessagingDestination.User -> {
                if (!conversationId.startsWith("D") || kind != ConversationKind.DIRECT_MESSAGE) return null
                if (!hasConfirmedDirectMessagePeer(page, conversationId, destination.userId.value, destination.username)) return null
                SendTarget(conversationId, kind)
            }
            is MessagingDestination.Channel -> {
                if (conversationId != destination.conversationId.value ||
                    !conversationId.startsWith("C") ||
                    kind !in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
                ) return null
                val requestedChannelName = destination.channelName
                if (requestedChannelName != null) {
                    val titles = page.locator(config.selectors.conversationTitle)
                    if (titles.count() != 1) return null
                    if (!runCatching { titles.first().isVisible }.getOrDefault(false)) return null
                    val currentName = runCatching {
                        titles.first().innerText().trim().removePrefix("#").trim()
                    }.getOrNull()?.takeIf(String::isNotBlank) ?: return null
                    val approvedName = requestedChannelName.trim().removePrefix("#").trim()
                    if (currentName != approvedName) return null
                }
                SendTarget(conversationId, kind)
            }
            is MessagingDestination.GroupDirectMessage -> {
                if (!supportsGroupDirectMessageSend ||
                    conversationId != destination.conversationId.value ||
                    kind != ConversationKind.GROUP_DIRECT_MESSAGE
                ) return null
                val actualParticipants = if (supportsGroupDirectMessageParticipantEvidence) {
                    readGroupDirectMessageParticipantIds(page, conversationId) ?: return null
                } else {
                    null
                }
                val expectedParticipants = destination.participants?.map { it.id.value }?.sorted()
                // If the caller supplied an approved participant set, it must still be
                // verifiable; absence of the optional DOM profile never overrides that claim.
                if (expectedParticipants != null && expectedParticipants != actualParticipants) return null
                SendTarget(conversationId, kind, actualParticipants)
            }
        }
    }

    private fun currentConversationIdForSend(
        page: Page,
        expectedWorkspaceId: String,
        currentPageUrl: String,
    ): String? {
        if (config.mockFixturePath == null) {
            return currentSlackConversationId(currentPageUrl, expectedWorkspaceId)
        }
        // Mock-only route marker. It is never queried in a live Slack session.
        val route = runCatching {
            page.locator("[data-sphinx-current-route]").first().getAttribute("data-sphinx-current-route")
        }.getOrNull() ?: return null
        val match = Regex(
            "^/client/" + Regex.escape(expectedWorkspaceId) + "/([CDG][A-Z0-9]{4,30})$",
        ).matchEntire(route) ?: return null
        return match.groupValues[1]
    }

    private fun hasConfirmedDirectMessagePeer(
        page: Page,
        conversationId: String,
        userId: String,
        expectedUsername: String? = null,
    ): Boolean {
        if (!SlackUserIdFormat.isValid(userId)) return false
        val selectors = config.selectors
        val sidebarPeerSelector = selectors.directMessageSidebarPeerSelector
        val sidebarPeerIdAttribute = selectors.directMessageSidebarPeerMemberIdAttribute
        if (!sidebarPeerSelector.isNullOrBlank() && !sidebarPeerIdAttribute.isNullOrBlank()) {
            val rows = page.locator(selectors.conversationItems)
            val matchingRows = buildList {
                for (index in 0 until rows.count()) {
                    val row = rows.nth(index)
                    if (!runCatching { row.isVisible }.getOrDefault(false)) continue
                    if (row.getAttribute(selectors.conversationIdAttribute) != conversationId) continue
                    val kind = row.getAttribute(selectors.conversationKindAttribute)
                        ?.let { runCatching { parseConversationKind(it) }.getOrNull() }
                    if (kind == ConversationKind.DIRECT_MESSAGE) add(row)
                }
            }
            val row = matchingRows.singleOrNull() ?: return false
            val peerNodes = row.locator(sidebarPeerSelector)
            if (peerNodes.count() != 1) return false
            val sidebarPeerId = peerNodes.first().getAttribute(sidebarPeerIdAttribute)
            if (sidebarPeerId != userId) return false
            if (expectedUsername == null) return true
            val peer = activeDirectMessagePeer(page, conversationId) ?: return false
            return peer.first == userId &&
                peer.second?.equals(expectedUsername.trim().removePrefix("@"), ignoreCase = true) == true
        }

        val peer = activeDirectMessagePeer(page, conversationId) ?: return false
        if (peer.first != userId) return false
        // The canonical USER ID is authoritative. When a typed username rule requires
        // a username, that additional metadata must also be present and match exactly.
        return expectedUsername == null ||
            peer.second?.equals(expectedUsername.trim().removePrefix("@"), ignoreCase = true) == true
    }

    private fun uniqueVisibleComposerRoot(page: Page): Locator? {
        // The captured DM/channel structure has a semantic group containing
        // the message_input wrapper and a sibling toolbar/send control.
        val rootSelector = config.selectors.sendComposerRootSelector ?: return null
        val composerSelector = config.selectors.sendComposerSelector ?: return null
        val conversationIdAttribute = config.selectors.sendComposerConversationIdAttribute ?: return null
        val editorSelector = config.selectors.sendComposerEditorSelector ?: return null
        val groups = page.locator(rootSelector)
        val matches = buildList {
            for (index in 0 until groups.count()) {
                val group = groups.nth(index)
                if (!runCatching { group.isVisible }.getOrDefault(false)) continue
                val composers = group.locator(composerSelector)
                if (composers.count() != 1) continue
                if (composers.first().getAttribute(conversationIdAttribute).isNullOrBlank()) continue
                val editors = composers.first().locator(editorSelector)
                if (editors.count() != 1) continue
                if (uniqueSendButton(group) == null) continue
                add(group)
            }
        }
        return matches.singleOrNull()
    }

    private fun uniqueComposer(root: Locator, conversationId: String): Locator? {
        val selector = config.selectors.sendComposerSelector ?: return null
        val conversationIdAttribute = config.selectors.sendComposerConversationIdAttribute ?: return null
        val candidates = root.locator(selector)
        val matches = buildList {
            for (index in 0 until candidates.count()) {
                val candidate = candidates.nth(index)
                if (candidate.getAttribute(conversationIdAttribute) == conversationId &&
                    runCatching { candidate.isVisible }.getOrDefault(false)
                ) {
                    add(candidate)
                }
            }
        }
        return matches.singleOrNull()
    }

    private fun uniqueComposerEditor(composer: Locator): Locator? {
        val selector = config.selectors.sendComposerEditorSelector ?: return null
        val editors = composer.locator(selector)
        if (editors.count() != 1) return null
        return editors.first().takeIf { runCatching { it.isVisible }.getOrDefault(false) }
    }

    private fun clearDraftIfStillTarget(
        page: Page,
        command: SendMessageCommand,
        expectedWorkspaceId: String,
        target: SendTarget,
    ): Boolean {
        val currentUrl = if (config.mockFixturePath != null) config.workspaceUrl else page.url()
        if (resolveSendTarget(page, command, expectedWorkspaceId, currentUrl) != target) return false
        val root = uniqueVisibleComposerRoot(page) ?: return false
        val composer = uniqueComposer(root, target.conversationId) ?: return false
        val editor = uniqueComposerEditor(composer) ?: return false
        if (readEditorValue(editor) != command.body) return false
        return runCatching {
            editor.fill("")
            true
        }.getOrDefault(false)
    }

    private fun clearExactDraft(editor: Locator, expectedBody: String) {
        if (readEditorValue(editor) == expectedBody) {
            runCatching { editor.fill("") }
        }
    }

    private fun readEditorValue(editor: Locator): String? = runCatching {
        editor.evaluate(
            "element => element.isContentEditable ? element.innerText : element.value",
        ) as? String
    }.getOrNull()

    private fun uniqueSendButton(root: Locator): Locator? {
        val buttonSelector = config.selectors.sendButtonSelector ?: return null
        val labelAttribute = config.selectors.sendButtonLabelAttribute ?: return null
        val exactLabels = config.selectors.sendButtonExactLabels
            .map { it.trim().lowercase().replace(Regex("\\s+"), " ") }
            .toSet()
        if (exactLabels.isEmpty()) return null
        val buttons = root.locator(buttonSelector)
        val matches = buildList {
            for (index in 0 until buttons.count()) {
                val button = buttons.nth(index)
                val label = button.getAttribute(labelAttribute)
                    ?.trim()
                    ?.lowercase()
                    ?.replace(Regex("\\s+"), " ")
                if (label != null && label in exactLabels &&
                    runCatching { button.isVisible }.getOrDefault(false)
                ) {
                    add(button)
                }
            }
        }
        return matches.singleOrNull()
    }

    private fun hasDisabledAriaAncestor(button: Locator): Boolean = runCatching {
        button.evaluate(
            """
                element => {
                  let current = element.parentElement;
                  while (current) {
                    if ((current.getAttribute('aria-disabled') || '').toLowerCase() === 'true') {
                      return true;
                    }
                    current = current.parentElement;
                  }
                  return false;
                }
            """.trimIndent(),
        ) as? Boolean == true
    }.getOrDefault(true)

    private fun isSendButtonReady(button: Locator): Boolean = runCatching {
        button.isVisible &&
            button.isEnabled &&
            button.getAttribute("aria-disabled")?.equals("false", ignoreCase = true) == true &&
            !hasDisabledAriaAncestor(button)
    }.getOrDefault(false)

    private fun visibleMessageIds(page: Page, conversationId: String): Set<String>? {
        val conversationAttribute = config.selectors.messageConversationIdAttribute ?: return null
        if (config.selectors.messageIdAttribute.isBlank()) return null
        val messages = page.locator(config.selectors.messageContainers)
        return buildSet {
            for (index in 0 until messages.count()) {
                val message = messages.nth(index)
                if (message.getAttribute(conversationAttribute) != conversationId) continue
                message.getAttribute(config.selectors.messageIdAttribute)
                    ?.takeIf(String::isNotBlank)
                    ?.let(::add)
            }
        }
    }

    private fun findNewOutgoingMessages(
        page: Page,
        conversationId: String,
        body: String,
        previousMessageIds: Set<String>,
        currentPageUrl: String,
    ): List<OutgoingMessageEvidence> {
        val conversationAttribute = config.selectors.messageConversationIdAttribute ?: return emptyList()
        val messages = page.locator(config.selectors.messageContainers)
        return buildList {
            for (index in 0 until messages.count()) {
                val message = messages.nth(index)
                if (message.getAttribute(conversationAttribute) != conversationId) continue
                val id = message.getAttribute(config.selectors.messageIdAttribute)
                    ?.takeIf(String::isNotBlank) ?: continue
                if (id in previousMessageIds) continue
                val senders = message.locator(config.selectors.senderIdSelector)
                if (senders.count() != 1 ||
                    senders.first().getAttribute(config.selectors.senderIdAttribute) != config.currentUserId
                ) continue
                val textNodes = message.locator(config.selectors.messageText)
                if (textNodes.count() != 1 || textNodes.first().innerText() != body) continue
                val timestampNodes = message.locator(config.selectors.timestampSelector)
                if (timestampNodes.count() != 1) continue
                val sentAt = timestampNodes.first()
                    .getAttribute(config.selectors.timestampAttribute)
                    ?.let(::parseSlackTimestamp) ?: continue
                val rawPermalink = config.selectors.permalinkSelector?.let { selector ->
                    val links = message.locator(selector)
                    if (links.count() == 1) links.first().getAttribute("href") else null
                }
                add(
                    OutgoingMessageEvidence(
                        messageId = id,
                        sentAt = sentAt,
                        permalink = SlackPermalinkResolver.resolve(
                            currentPageUrl = currentPageUrl,
                            rawHref = rawPermalink,
                            expectedConversationId = conversationId,
                            expectedMessageTimestamp = id,
                        ),
                    ),
                )
            }
        }
    }

    private fun sendFailure(code: String): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code, code, retryable = false))

    private data class SendTarget(
        val conversationId: String,
        val kind: ConversationKind,
        /** Sorted exact membership snapshot for group DMs; null for other destinations. */
        val participantIds: List<String>? = null,
    )

    private data class OutgoingMessageEvidence(
        val messageId: String,
        val sentAt: Instant,
        val permalink: String?,
    )

    private suspend fun scanAndEmit(onMessage: suspend (SlackMessageSnapshot) -> Unit) {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        var cursorPersisted = false
        var scannedConversationCount = 0
        var trackedMessageCount = 0
        reportScanStarted()
        emitDiagnostic(traceId, "WATCHER_SCAN_STARTED", "STARTED")
        try {
            profileOperationQueue.withLock {
                // Reload while holding the profile lock so another source instance
                // cannot make this instance work from a stale in-memory cursor.
                val cursor = withContext(browserDispatcher) { loadCursor() }
                emitDiagnostic(
                    traceId = traceId,
                    stage = "WATCHER_CURSOR_LOADED",
                    outcome = "SUCCEEDED",
                    conversationCount = cursor.size,
                    messageCount = cursor.values.sumOf { it.size },
                )
                val scan = withContext(browserDispatcher) { scanOnce(traceId, preserveActiveConversation = true) }
                try {
                    onUsersObserved(scan.messages)
                    onUserDirectoryEntriesObserved(withContext(browserDispatcher) { readVisibleDirectMessagePeerEntries() })
                } catch (indexError: CancellationException) {
                    throw indexError
                } catch (indexError: Exception) {
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "USER_DIRECTORY_INDEX_FAILED",
                        outcome = "DEGRADED",
                        reasonCode = indexError::class.simpleName ?: "UNKNOWN_ERROR",
                    )
                }
                scannedConversationCount = scan.conversationIds.size
                for (conversationId in scan.conversationIds) {
                    val messages = scan.messages
                        .asSequence()
                        .filter { it.conversationId == conversationId }
                        .sortedBy { it.sentAt }
                        .toList()
                    val knownIds = cursor[conversationId]
                    if (knownIds == null) {
                        // First observation establishes a baseline. Historical
                        // messages are not replayed unless fixture mode explicitly
                        // asks for it; messages newer than process start are emitted.
                        val baselineIds = if (config.emitExistingMessagesOnFirstScan) {
                            linkedSetOf()
                        } else {
                            messages
                                .filter { it.sentAt.isBefore(watcherStartedAt) }
                                .takeLast(config.maxTrackedMessageIdsPerConversation)
                                .mapTo(linkedSetOf()) { it.messageTs }
                        }
                        cursor[conversationId] = baselineIds
                        withContext(browserDispatcher) { persistCursor(cursor) }
                        cursorPersisted = true
                    }

                    val seen = cursor.getValue(conversationId)
                    val eligible = if (knownIds == null) {
                        if (config.emitExistingMessagesOnFirstScan) messages
                        else messages.filter { !it.sentAt.isBefore(watcherStartedAt) }
                    } else {
                        messages
                    }

                    for (message in eligible) {
                        if (message.messageTs in seen) {
                            emitDiagnostic(
                                traceId = traceId,
                                stage = "WATCHER_MESSAGE_SKIPPED",
                                outcome = "SKIPPED",
                                conversationId = conversationId,
                                messageId = message.messageTs,
                                reasonCode = "ALREADY_IN_CURSOR",
                            )
                            continue
                        }
                        // The callback is the persistence/processing boundary. A
                        // failed callback leaves this message absent from the cursor
                        // so the next scan retries it rather than losing it.
                        emitDiagnostic(
                            traceId = traceId,
                            stage = "WATCHER_MESSAGE_DELIVERY",
                            outcome = "STARTED",
                            conversationId = conversationId,
                            messageId = message.messageTs,
                        )
                        try {
                            onMessage(message.copy(traceId = traceId))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            emitDiagnostic(
                                traceId = traceId,
                                stage = "WATCHER_MESSAGE_DELIVERY",
                                outcome = "FAILED",
                                conversationId = conversationId,
                                messageId = message.messageTs,
                                reasonCode = error::class.simpleName ?: "CALLBACK_FAILED",
                            )
                            throw error
                        }
                        emitDiagnostic(
                            traceId = traceId,
                            stage = "WATCHER_MESSAGE_DELIVERY",
                            outcome = "SUCCEEDED",
                            conversationId = conversationId,
                            messageId = message.messageTs,
                        )
                        seen += message.messageTs
                        while (seen.size > config.maxTrackedMessageIdsPerConversation) {
                            seen.remove(seen.first())
                        }
                        withContext(browserDispatcher) { persistCursor(cursor) }
                        cursorPersisted = true
                        emitDiagnostic(
                            traceId = traceId,
                            stage = "WATCHER_CURSOR_PERSISTED",
                            outcome = "SUCCEEDED",
                            conversationId = conversationId,
                            messageId = message.messageTs,
                            cursorPersisted = true,
                            messageCount = seen.size,
                        )
                    }
                }
                trackedMessageCount = cursor.values.sumOf { it.size }
            }
            reportScanSucceeded(cursorPersisted)
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_SCAN_COMPLETED",
                outcome = "SUCCEEDED",
                conversationCount = scannedConversationCount,
                messageCount = trackedMessageCount,
                cursorPersisted = cursorPersisted,
                durationMillis = elapsedMillis(startedAt),
            )
        } catch (error: CancellationException) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_SCAN_CANCELLED",
                outcome = "CANCELLED",
                durationMillis = elapsedMillis(startedAt),
            )
            throw error
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_SCAN_FAILED",
                outcome = "FAILED",
                reasonCode = error::class.simpleName ?: "SCAN_FAILED",
                durationMillis = elapsedMillis(startedAt),
                cursorPersisted = cursorPersisted,
            )
            throw error
        }
    }

    private fun emitDiagnostic(
        traceId: String,
        stage: String,
        outcome: String,
        conversationId: String? = null,
        messageId: String? = null,
        reasonCode: String? = null,
        durationMillis: Long? = null,
        conversationCount: Int? = null,
        messageCount: Int? = null,
        mentionCount: Int? = null,
        threadReplyCount: Int? = null,
        attachmentCount: Int? = null,
        cursorPersisted: Boolean? = null,
        operationName: String? = null,
        hasHereMention: Boolean? = null,
        expectedWorkspaceId: String? = null,
        actualWorkspaceId: String? = null,
        expectedConversationId: String? = null,
        actualConversationId: String? = null,
    ) {
        runCatching {
            diagnostics.record(
                SlackDiagnosticEvent(
                    occurredAt = Instant.now(),
                    traceId = traceId,
                    component = "SLACK_PLAYWRIGHT",
                    stage = stage,
                    outcome = outcome,
                    sourceMode = if (config.mockFixturePath != null) "MOCK" else "LIVE",
                    workspaceId = (
                        config.workspaceId
                            ?: if (config.mockFixturePath != null) extractMockWorkspaceId(config.workspaceUrl)
                            else extractSlackWorkspaceId(config.workspaceUrl)
                        )?.takeIf(::isValidWorkspaceId),
                    conversationId = conversationId?.takeIf(::isValidConversationId),
                    messageId = messageId?.takeIf(::isValidMessageId),
                    reasonCode = reasonCode,
                    durationMillis = durationMillis,
                    conversationCount = conversationCount,
                    messageCount = messageCount,
                    mentionCount = mentionCount,
                    threadReplyCount = threadReplyCount,
                    attachmentCount = attachmentCount,
                    cursorPersisted = cursorPersisted,
                    operationName = operationName,
                    hasHereMention = hasHereMention,
                    expectedWorkspaceId = expectedWorkspaceId?.takeIf(::isValidWorkspaceId),
                    actualWorkspaceId = actualWorkspaceId?.takeIf(::isValidWorkspaceId),
                    expectedConversationId = expectedConversationId?.takeIf(::isValidConversationId),
                    actualConversationId = actualConversationId?.takeIf(::isValidConversationId),
                ),
            )
        }
    }

    private fun isValidWorkspaceId(value: String): Boolean =
        if (config.mockFixturePath != null) MOCK_WORKSPACE_ID.matches(value)
        else SLACK_WORKSPACE_ID.matches(value)

    private fun isValidConversationId(value: String): Boolean =
        if (config.mockFixturePath != null) MOCK_CONVERSATION_ID.matches(value)
        else SLACK_CONVERSATION_ID.matches(value)

    private fun isValidMessageId(value: String): Boolean = SLACK_MESSAGE_ID.matches(value)

    private fun routeWorkspaceId(url: String): String? =
        if (config.mockFixturePath != null) extractMockWorkspaceId(url)
        else extractSlackWorkspaceId(url)

    private fun routeConversationId(url: String): String? {
        if (config.mockFixturePath != null) return extractMockConversationId(url)
        val workspaceId = extractSlackWorkspaceId(url) ?: return null
        return currentSlackConversationId(url, workspaceId)
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        ((System.nanoTime() - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L

    private fun reportScanStarted() {
        runCatching { onScanStarted() }
    }

    private fun reportScanSucceeded(cursorPersisted: Boolean) {
        runCatching { onScanSucceeded(cursorPersisted) }
    }

    private fun reportScanError(error: Throwable) {
        onScanError(error)
    }

    override fun observeMessages(): Flow<IncomingMessage> = flow {
        val mapper = SlackMessageMapper(config.currentUserId)
        observeSnapshots().collect { emit(mapper.map(it)) }
    }

    private fun scanOnce(
        traceId: String,
        preserveActiveConversation: Boolean = false,
    ): SlackScanResult {
        val activePage = ensureBrowser(traceId)
        val originalUrl = if (preserveActiveConversation) {
            activePage.url().takeIf { routeWorkspaceId(it) != null }
        } else {
            null
        }
        scanNavigatedConversationIds.clear()
        scanInProgress = true
        currentScanTraceId = traceId
        return try {
            scanOnceOnPage(traceId, activePage)
        } finally {
            if (preserveActiveConversation && originalUrl != null) {
                runCatching {
                    restoreWatcherActiveConversation(traceId, activePage, originalUrl)
                }.onFailure { error ->
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                        outcome = "BLOCKED",
                        reasonCode = error::class.simpleName ?: "RESTORATION_FAILED",
                        operationName = "watcher_route_restore",
                    )
                }
            }
            scanNavigatedConversationIds.clear()
            scanInProgress = false
            currentScanTraceId = null
        }
    }

    /**
     * Restore the exact conversation that was active before a watcher cycle, but only
     * when the current route is one the watcher itself visited and the original sidebar
     * identity is unique. The normal read-only navigation safety policy still applies.
     * This keeps background polling from stealing the route required by an interactive
     * MCP action; it does not navigate on behalf of a reaction or authorize a mutation.
     */
    private fun restoreWatcherActiveConversation(
        traceId: String,
        activePage: Page,
        originalUrl: String,
    ) {
        if (runCatching { activePage.isClosed }.getOrDefault(true)) return

        val expectedWorkspaceId = config.workspaceId ?: (
            if (config.mockFixturePath != null) {
                extractMockWorkspaceId(config.workspaceUrl)
            } else {
                extractSlackWorkspaceId(config.workspaceUrl)
            }
        ) ?: return
        val originalWorkspaceId = routeWorkspaceId(originalUrl)
        val originalConversationId = routeConversationId(originalUrl)
        val currentUrl = activePage.url()
        val currentWorkspaceId = routeWorkspaceId(currentUrl)
        val currentConversationId = routeConversationId(currentUrl)

        if (originalWorkspaceId != expectedWorkspaceId || currentWorkspaceId != expectedWorkspaceId) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                outcome = "BLOCKED",
                reasonCode = "WORKSPACE_ROUTE_NOT_CONFIRMED",
                expectedWorkspaceId = expectedWorkspaceId,
                actualWorkspaceId = currentWorkspaceId,
                expectedConversationId = originalConversationId,
                actualConversationId = currentConversationId,
                operationName = "watcher_route_restore",
            )
            return
        }
        if (originalConversationId == null) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                outcome = "SKIPPED",
                reasonCode = "ORIGINAL_ROUTE_NOT_A_CONVERSATION",
                expectedWorkspaceId = expectedWorkspaceId,
                actualWorkspaceId = currentWorkspaceId,
                operationName = "watcher_route_restore",
            )
            return
        }
        if (currentConversationId == originalConversationId) return
        if (currentConversationId == null || currentConversationId !in scanNavigatedConversationIds) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                outcome = "SKIPPED",
                reasonCode = "CURRENT_ROUTE_NOT_CHANGED_BY_WATCHER",
                expectedWorkspaceId = expectedWorkspaceId,
                actualWorkspaceId = currentWorkspaceId,
                expectedConversationId = originalConversationId,
                actualConversationId = currentConversationId,
                operationName = "watcher_route_restore",
            )
            return
        }

        val selectors = config.selectors
        val rows = activePage.locator(
            selectors.conversationItems + "[" + selectors.conversationIdAttribute + "='" + originalConversationId + "']",
        )
        if (rows.count() != 1 || !runCatching { rows.first().isVisible }.getOrDefault(false)) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                outcome = "BLOCKED",
                reasonCode = if (rows.count() == 0) "ORIGINAL_CONVERSATION_NOT_VISIBLE" else
                    "ORIGINAL_CONVERSATION_IDENTITY_AMBIGUOUS",
                expectedWorkspaceId = expectedWorkspaceId,
                actualWorkspaceId = currentWorkspaceId,
                expectedConversationId = originalConversationId,
                actualConversationId = currentConversationId,
                operationName = "watcher_route_restore",
            )
            return
        }

        val item = rows.first()
        val kindText = item.getAttribute(selectors.conversationKindAttribute)
            ?.takeIf(String::isNotBlank)
        if (kindText == null) {
            emitDiagnostic(
                traceId = traceId,
                stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
                outcome = "BLOCKED",
                reasonCode = "ORIGINAL_CONVERSATION_KIND_MISSING",
                expectedWorkspaceId = expectedWorkspaceId,
                actualWorkspaceId = currentWorkspaceId,
                expectedConversationId = originalConversationId,
                actualConversationId = currentConversationId,
                operationName = "watcher_route_restore",
            )
            return
        }

        val target = SlackConversationTarget(
            id = originalConversationId,
            name = runCatching { item.innerText().trim() }.getOrDefault(originalConversationId),
            kind = parseConversationKind(kindText),
            hasHref = item.getAttribute("href") != null,
            readState = conversationReadState(item, selectors),
            isStarred = explicitConversationStarredState(item, selectors),
            sectionId = explicitConversationSectionId(item, selectors),
        )
        val opened = if (config.mockFixturePath != null) {
            activateMockFixtureConversation(traceId, activePage, item, target, expectedWorkspaceId)
        } else {
            activateLiveConversation(traceId, activePage, item, target, expectedWorkspaceId)
        }
        val restoredUrl = activePage.url()
        val restored = opened &&
            routeWorkspaceId(restoredUrl) == expectedWorkspaceId &&
            routeConversationId(restoredUrl) == originalConversationId
        emitDiagnostic(
            traceId = traceId,
            stage = "WATCHER_ACTIVE_ROUTE_RESTORATION",
            outcome = if (restored) "SUCCEEDED" else "BLOCKED",
            reasonCode = if (restored) "ACTIVE_CONVERSATION_RESTORED" else "ACTIVE_CONVERSATION_RESTORE_UNCONFIRMED",
            expectedWorkspaceId = expectedWorkspaceId,
            actualWorkspaceId = routeWorkspaceId(restoredUrl),
            expectedConversationId = originalConversationId,
            actualConversationId = routeConversationId(restoredUrl),
            operationName = "watcher_route_restore",
        )
    }

    private fun scanOnceOnPage(traceId: String, activePage: Page): SlackScanResult {
        val scanStartedAt = System.nanoTime()
        emitDiagnostic(traceId, "BROWSER_READY", "SUCCEEDED")
        if (config.mockFixturePath == null && isSlackAuthenticationOrChallengePage(activePage)) {
            emitDiagnostic(
                traceId = traceId,
                stage = "BROWSER_AUTHENTICATION_GATE",
                outcome = "BLOCKED",
                reasonCode = "SLACK_SIGN_IN_OR_CHALLENGE",
            )
            // Leave the operator's sign-in/CAPTCHA page untouched until authentication
            // completes. In particular, do not inspect sidebar selectors or click rows.
            return SlackScanResult(
                conversationIds = emptySet(),
                messages = emptyList(),
                discoveredConversationIds = emptySet(),
                globalBlockReason = "SLACK_SIGN_IN_OR_CHALLENGE",
            )
        }
        if (config.mockFixturePath == null && !isConfiguredWorkspacePage(activePage.url())) {
            emitDiagnostic(
                traceId = traceId,
                stage = "BROWSER_WORKSPACE_GATE",
                outcome = "BLOCKED",
                reasonCode = "NOT_CONFIGURED_WORKSPACE",
            )
            return SlackScanResult(
                conversationIds = emptySet(),
                messages = emptyList(),
                discoveredConversationIds = emptySet(),
                globalBlockReason = "NOT_CONFIGURED_WORKSPACE",
            )
        }
        val selectors = config.selectors
        config.mockFixturePath?.let { fixture ->
            require(Files.isRegularFile(fixture)) { "Configured Slack mock fixture does not exist: $fixture" }
            if (mockFixtureLoadedPage !== activePage) {
                activePage.setContent(Files.readString(fixture))
                mockFixtureLoadedPage = activePage
                emitDiagnostic(traceId, "MOCK_FIXTURE_LOADED", "SUCCEEDED")
            }
        }

        val navigation = activePage.locator(selectors.conversationItems)
        val navigationCount = navigation.count()
        emitDiagnostic(
            traceId = traceId,
            stage = "CONVERSATION_CANDIDATES_DISCOVERED",
            outcome = "SUCCEEDED",
            conversationCount = navigationCount,
        )
        if (navigationCount == 0) {
            emitDiagnostic(traceId, "CONVERSATION_CANDIDATES_DISCOVERED", "FAILED", reasonCode = "NO_MATCHING_ROWS")
            throw IllegalStateException(
                "No Slack conversation items matched the configured DOM selector. Confirm that Slack is signed in and re-check the selector profile.",
            )
        }

        // Discover the visible sidebar rows before applying the per-cycle limit so
        // explicitly starred rows can be prioritized even when they appear later in DOM order.
        val targets = buildList {
            for (index in 0 until navigationCount) {
                val item = navigation.nth(index)
                val href = item.getAttribute("href")?.takeIf(String::isNotBlank)
                val id = item.getAttribute(selectors.conversationIdAttribute)
                    ?.takeIf(String::isNotBlank)
                    ?: href?.let { value ->
                        runCatching {
                            URI(config.workspaceUrl).resolve(value).path.substringAfterLast('/')
                                .takeIf(String::isNotBlank)
                        }.getOrNull()
                    }
                if (id == null) {
                    emitDiagnostic(traceId, "CONVERSATION_CANDIDATE_SKIPPED", "SKIPPED", reasonCode = "MISSING_CONVERSATION_ID")
                    continue
                }
                if (!isValidConversationId(id)) {
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "CONVERSATION_CANDIDATE_SKIPPED",
                        outcome = "SKIPPED",
                        reasonCode = "INVALID_CONVERSATION_ID",
                    )
                    continue
                }
                val kindText = item.getAttribute(selectors.conversationKindAttribute)
                    ?.takeIf(String::isNotBlank)
                if (kindText == null) {
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "CONVERSATION_CANDIDATE_SKIPPED",
                        outcome = "SKIPPED",
                        conversationId = id,
                        reasonCode = "MISSING_CONVERSATION_KIND",
                    )
                    continue
                }
                val name = runCatching { item.innerText().trim() }.getOrDefault(id)
                add(
                    SlackConversationTarget(
                        id = id,
                        name = name,
                        kind = parseConversationKind(kindText),
                        hasHref = href != null,
                        readState = explicitConversationReadState(item, selectors),
                        isStarred = explicitConversationStarredState(item, selectors),
                        sectionId = explicitConversationSectionId(item, selectors),
                    ),
                )
            }
        }

        val collected = ArrayList<SlackMessageSnapshot>()
        val visitedConversationIds = linkedSetOf<String>()
        val blockedConversationReasons = linkedMapOf<String, String>()
        val expectedWorkspaceId = if (config.mockFixturePath == null) {
            extractSlackWorkspaceId(config.workspaceUrl) ?: extractSlackWorkspaceId(activePage.url())
        } else {
            null
        }
        val expectedMockWorkspaceId = if (config.mockFixturePath != null) {
            extractMockWorkspaceId(config.workspaceUrl)
        } else {
            null
        }

        val uniqueTargets = targets.groupBy { it.id }.map { (_, matches) ->
            val states = matches.map { it.readState }.distinct()
            val starredStates = matches.map { it.isStarred }.distinct()
            val sectionIds = matches.map { it.sectionId }.distinct()
            matches.first().copy(
                hasHref = matches.any { it.hasHref },
                readState = if (states.size == 1) states.single() else SlackConversationReadState.UNKNOWN,
                isStarred = if (starredStates.size == 1) starredStates.single() else null,
                sectionId = if (sectionIds.size == 1) sectionIds.single() else null,
            )
        }.sortedByDescending { it.isStarred == true }
        val selectedTargets = uniqueTargets.take(config.maxConversationsPerCycle)
        if (uniqueTargets.size > selectedTargets.size) {
            emitDiagnostic(
                traceId = traceId,
                stage = "CONVERSATION_SCAN_LIMIT",
                outcome = "PARTIAL",
                conversationCount = uniqueTargets.size,
                messageCount = selectedTargets.size,
                reasonCode = "MAX_CONVERSATIONS_PER_CYCLE",
            )
        }

        for (target in selectedTargets) {
            val expectedRouteWorkspaceId = expectedWorkspaceId ?: expectedMockWorkspaceId
            emitDiagnostic(
                traceId = traceId,
                stage = "CONVERSATION_NAVIGATION",
                outcome = "STARTED",
                conversationId = target.id,
                expectedWorkspaceId = expectedRouteWorkspaceId,
                actualWorkspaceId = routeWorkspaceId(activePage.url()),
                expectedConversationId = target.id,
                actualConversationId = routeConversationId(activePage.url()),
            )
            val lookup = findConversationItem(activePage, target, selectors)
            val item = lookup.item
            if (lookup.reasonCode != null) {
                emitDiagnostic(
                    traceId = traceId,
                    stage = "CONVERSATION_CANDIDATE_SKIPPED",
                    outcome = "SKIPPED",
                    conversationId = target.id,
                    reasonCode = lookup.reasonCode,
                )
            }
            val navigationSucceeded = when {
                item == null -> false
                config.mockFixturePath != null && target.hasHref -> true
                config.mockFixturePath != null -> expectedMockWorkspaceId?.let {
                    activateMockFixtureConversation(traceId, activePage, item, target, it)
                } ?: false
                expectedWorkspaceId == null -> false
                else -> activateLiveConversation(traceId, activePage, item, target, expectedWorkspaceId)
            }
            val actualRouteWorkspaceId = routeWorkspaceId(activePage.url())
            val actualRouteConversationId = routeConversationId(activePage.url())
            val routeWorkspaceMismatch = expectedRouteWorkspaceId != null &&
                actualRouteWorkspaceId != null &&
                actualRouteWorkspaceId != expectedRouteWorkspaceId
            val routeConversationMismatch = actualRouteConversationId != null &&
                actualRouteConversationId != target.id
            if (!navigationSucceeded) {
                val readState = item?.let { conversationReadState(it, selectors) }
                val reasonCode = lookup.reasonCode ?: when {
                    item == null -> "NAVIGATION_ITEM_NOT_FOUND"
                    readState == SlackConversationReadState.UNREAD -> "READ_STATE_UNREAD_OR_BADGE"
                    readState == SlackConversationReadState.UNKNOWN -> "READ_STATE_UNKNOWN"
                    !config.leaveUnseenMessagesUnreadPreferenceConfirmed -> "LEAVE_UNSEEN_PREFERENCE_UNCONFIRMED"
                    routeWorkspaceMismatch -> "ROUTE_WORKSPACE_MISMATCH"
                    routeConversationMismatch -> "ROUTE_CONVERSATION_MISMATCH"
                    else -> "ROUTE_NOT_VERIFIED_OR_CLICK_FAILED"
                }
                blockedConversationReasons[target.id] = reasonCode
                emitDiagnostic(
                    traceId = traceId,
                    stage = "CONVERSATION_NAVIGATION",
                    outcome = "BLOCKED",
                    conversationId = target.id,
                    reasonCode = reasonCode,
                    expectedWorkspaceId = expectedRouteWorkspaceId,
                    actualWorkspaceId = actualRouteWorkspaceId,
                    expectedConversationId = target.id,
                    actualConversationId = actualRouteConversationId,
                )
                continue
            }
            emitDiagnostic(
                traceId = traceId,
                stage = "CONVERSATION_NAVIGATION",
                outcome = "SUCCEEDED",
                conversationId = target.id,
                expectedWorkspaceId = expectedRouteWorkspaceId,
                actualWorkspaceId = actualRouteWorkspaceId,
                expectedConversationId = target.id,
                actualConversationId = actualRouteConversationId,
            )
            visitedConversationIds += target.id
            activePage.setDefaultTimeout(config.navigationTimeoutMillis)
            val allContainers = activePage.locator(selectors.messageContainers)
            val containers = buildList {
                for (index in 0 until allContainers.count()) {
                    val candidate = allContainers.nth(index)
                    val conversationAttribute = selectors.messageConversationIdAttribute
                    if (conversationAttribute == null ||
                        candidate.getAttribute(conversationAttribute) == target.id
                    ) {
                        add(candidate)
                    }
                }
            }
            val count = containers.size
            if (count == 0) {
                emitDiagnostic(
                    traceId = traceId,
                    stage = "CONVERSATION_MESSAGES_READ",
                    outcome = "EMPTY",
                    conversationId = target.id,
                    messageCount = 0,
                    reasonCode = "NO_MESSAGE_CONTAINERS",
                )
                continue
            }

            val title = activePage.locator(selectors.conversationTitle)
            val conversationName = if (config.mockFixturePath != null) {
                target.name
            } else if (title.count() > 0) {
                runCatching { title.first().innerText().trim() }.getOrDefault(target.name).ifBlank { target.name }
            } else {
                target.name
            }

            if (count > config.maxMessagesPerConversation) {
                emitDiagnostic(
                    traceId = traceId,
                    stage = "CONVERSATION_MESSAGE_WINDOW_LIMIT",
                    outcome = "PARTIAL",
                    conversationId = target.id,
                    messageCount = count,
                    reasonCode = "MAX_MESSAGES_PER_CONVERSATION",
                )
            }
            // This source is a bounded watcher over the currently rendered DOM,
            // not a historical archive exporter. Make truncation explicit rather
            // than silently treating the last N visible messages as a full scan.
            val startIndex = maxOf(0, count - config.maxMessagesPerConversation)
            for (index in startIndex until count) {
                val message = containers[index]
                val rawMessageId = message.getAttribute(selectors.messageIdAttribute)
                val messageId = rawMessageId?.takeIf(::isValidMessageId)
                if (messageId == null) {
                    emitDiagnostic(
                        traceId = traceId,
                        stage = "MESSAGE_SKIPPED",
                        outcome = "SKIPPED",
                        conversationId = target.id,
                        reasonCode = if (rawMessageId == null) "MISSING_MESSAGE_ID" else "INVALID_MESSAGE_ID",
                    )
                    continue
                }
                val text = innerText(message, selectors.messageText)
                if (text.isBlank()) {
                    emitDiagnostic(traceId, "MESSAGE_SKIPPED", "SKIPPED", conversationId = target.id, messageId = messageId, reasonCode = "EMPTY_MESSAGE_TEXT")
                    continue
                }

                val senderId = attribute(message, selectors.senderIdSelector, selectors.senderIdAttribute)?.takeIf(String::isNotBlank)
                if (senderId == null) {
                    emitDiagnostic(traceId, "MESSAGE_SKIPPED", "SKIPPED", conversationId = target.id, messageId = messageId, reasonCode = "MISSING_SENDER_ID")
                    continue
                }
                val senderName = innerText(message, selectors.senderName).ifBlank { "Unknown sender" }
                val timestampValue = attribute(message, selectors.timestampSelector, selectors.timestampAttribute)
                if (timestampValue == null) {
                    emitDiagnostic(traceId, "MESSAGE_SKIPPED", "SKIPPED", conversationId = target.id, messageId = messageId, reasonCode = "MISSING_TIMESTAMP")
                    continue
                }
                val sentAt = parseSlackTimestamp(timestampValue)
                if (sentAt == null) {
                    emitDiagnostic(traceId, "MESSAGE_SKIPPED", "SKIPPED", conversationId = target.id, messageId = messageId, reasonCode = "INVALID_TIMESTAMP")
                    continue
                }
                val rawPermalink = selectors.permalinkSelector?.let { href(message, it) }
                val permalink = if (config.mockFixturePath != null) {
                    rawPermalink
                } else {
                    SlackPermalinkResolver.resolve(
                        currentPageUrl = activePage.url(),
                        rawHref = rawPermalink,
                        expectedConversationId = target.id,
                        expectedMessageTimestamp = messageId,
                    )
                }
                val threadRoot = selectors.threadRootAttribute?.let { message.getAttribute(it) }
                val renderedThreadMessages = readThreadMessages(message, selectors) { replyId, rawHref ->
                    if (config.mockFixturePath != null) {
                        rawHref
                    } else {
                        replyId?.let {
                            SlackPermalinkResolver.resolve(
                                currentPageUrl = activePage.url(),
                                rawHref = rawHref,
                                expectedConversationId = target.id,
                                expectedMessageTimestamp = it,
                            )
                        }
                    }
                }
                val threadContext = selectors.threadContextSelector
                    ?.let { innerText(message, it).ifBlank { null } }
                    ?: renderedThreadMessages.takeIf { it.isNotEmpty() }
                        ?.joinToString("\\n") { "${it.senderName ?: it.senderId ?: "Unknown"}: ${it.text}" }
                val mentionIds = selectorAttributeValues(
                    message,
                    selectors.mentionTargetSelector,
                    selectors.mentionTargetAttribute,
                )
                val attachments = readAttachments(message, selectors)
                val threadMessages = when {
                    renderedThreadMessages.isNotEmpty() -> renderedThreadMessages
                    threadContext != null -> listOf(
                        SlackThreadMessageSnapshot(
                            messageId = threadRoot,
                            senderId = null,
                            senderName = null,
                            sentAt = null,
                            text = threadContext,
                            permalink = null,
                        ),
                    )
                    else -> emptyList()
                }

                val rootSnapshot = SlackMessageSnapshot(
                    workspaceName = config.workspaceName,
                    workspaceUrl = config.workspaceUrl,
                    conversationId = target.id,
                    conversationName = conversationName,
                    conversationKind = target.kind,
                    messageTs = messageId,
                    senderId = senderId,
                    senderDisplayName = senderName,
                    senderUsername = selectors.senderUsernameSelector
                        ?.let { exactlyOneVisibleText(message, it)?.removePrefix("@") },
                    text = text,
                    sentAt = sentAt,
                    collectedAt = Instant.now(),
                    permalink = permalink,
                    threadRootTs = threadRoot,
                    threadContextText = threadContext,
                    threadMessages = threadMessages,
                    mentionedUserIds = mentionIds,
                    hasHereMention = HERE_MENTION.containsMatchIn(text),
                    attachments = attachments,
                    traceId = traceId,
                    sourceMode = if (config.mockFixturePath != null) "MOCK" else "LIVE",
                    conversationReadState = target.readState,
                    conversationIsStarred = target.isStarred,
                    conversationSectionId = target.sectionId,
                )
                collected += rootSnapshot
                emitDiagnostic(
                    traceId = traceId,
                    stage = "MESSAGE_PARSED",
                    outcome = "SUCCEEDED",
                    conversationId = target.id,
                    messageId = messageId,
                    mentionCount = mentionIds.size,
                    threadReplyCount = renderedThreadMessages.size,
                    attachmentCount = attachments.size,
                    hasHereMention = rootSnapshot.hasHereMention,
                )

                // A thread reply is a message in its own right. Emit it with
                // its own timestamp/ID so a new @mention in an old thread is
                // not hidden behind an already-seen root message ID.
                for (reply in renderedThreadMessages) {
                    val replyId = reply.messageId?.takeIf(String::isNotBlank) ?: continue
                    if (replyId == messageId) continue
                    val replySenderId = reply.senderId?.takeIf(String::isNotBlank) ?: continue
                    val replySentAt = reply.sentAt?.let(::parseSlackTimestamp) ?: continue
                    val replyName = reply.senderName?.takeIf(String::isNotBlank) ?: "Unknown sender"
                    val replyContext = buildString {
                        append("Parent message: ")
                        append(text)
                        if (threadMessages.isNotEmpty()) {
                            append("\\nThread replies:")
                            threadMessages.forEach { threadMessage ->
                                append("\\n")
                                append(threadMessage.senderName ?: threadMessage.senderId ?: "Unknown sender")
                                append(": ")
                                append(threadMessage.text)
                            }
                        }
                    }
                    collected += rootSnapshot.copy(
                        messageTs = replyId,
                        senderId = replySenderId,
                        senderDisplayName = replyName,
                        // Thread reply snapshots do not currently capture a validated member handle.
                        // Never inherit the root author's username for a different reply author.
                        senderUsername = null,
                        text = reply.text,
                        sentAt = replySentAt,
                        permalink = reply.permalink ?: permalink,
                        threadRootTs = threadRoot ?: messageId,
                        threadContextText = replyContext,
                        mentionedUserIds = reply.mentionedUserIds,
                        hasHereMention = reply.hasHereMention,
                        attachments = reply.attachments,
                    )
                }
            }
        }

        emitDiagnostic(
            traceId = traceId,
            stage = "SCAN_DOM_PARSED",
            outcome = "SUCCEEDED",
            conversationCount = visitedConversationIds.size,
            messageCount = collected.size,
            durationMillis = elapsedMillis(scanStartedAt),
        )
        return SlackScanResult(
            conversationIds = visitedConversationIds,
            messages = collected,
            discoveredConversationIds = uniqueTargets.mapTo(linkedSetOf()) { it.id },
            blockedConversationReasons = blockedConversationReasons,
        )
    }

    private data class SlackScanResult(
        val conversationIds: Set<String>,
        val messages: List<SlackMessageSnapshot>,
        val discoveredConversationIds: Set<String> = conversationIds,
        val blockedConversationReasons: Map<String, String> = emptyMap(),
        val globalBlockReason: String? = null,
    )

    private fun loadCursor(): MutableMap<String, LinkedHashSet<String>> {
        if (!Files.isRegularFile(config.cursorFile)) return linkedMapOf()
        val parsed = Json.parseToJsonElement(config.cursorFile.toFile().readText()).jsonObject
        return parsed.mapValuesTo(linkedMapOf()) { (_, value) ->
            value.jsonArray.mapNotNullTo(linkedSetOf()) { it.jsonPrimitive.contentOrNull }
        }
    }

    private fun persistCursor(cursor: Map<String, Set<String>>) {
        val target = config.cursorFile.toAbsolutePath()
        Files.createDirectories(target.parent)
        val json = buildJsonObject {
            cursor.forEach { (conversationId, messageIds) ->
                put(
                    conversationId,
                    JsonArray(messageIds.map(::JsonPrimitive)),
                )
            }
        }.toString()
        val temporary = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.writeString(temporary, json)
        runCatching {
            Files.setPosixFilePermissions(target.parent, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        }
        try {
            Files.move(
                temporary,
                target,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun ensureBrowser(traceId: String? = null): Page {
        val existingPage = page
        val existingContext = context
        val wasRecovering = existingPage != null || existingContext != null || playwright != null

        if (existingContext != null) {
            // A closed persistent context may still return an empty pages() list.
            // Treat page lookup/creation as one recoverable operation: if newPage()
            // reports TargetClosedError, discard the stale handles and relaunch below.
            val reusableSelection = runCatching {
                val openPages = existingContext.pages()
                val openPageUrls = openPages.map { candidate ->
                    runCatching { if (candidate.isClosed) null else candidate.url() }.getOrNull()
                }
                val openPageNames = openPages.map(::readPageWindowName)
                // Never commandeer an operator tab. The watcher owns a dedicated tab
                // identified by window.name; a blank startup tab is safe to claim.
                val watcherPageIndex = selectWatcherPageIndex(openPageNames)
                val watcherPage = watcherPageIndex?.let(openPages::get)
                // window.name is not a durable ownership marker: Chromium may clear it
                // on cross-origin authentication redirects. The Page handle is the
                // strongest ownership signal while this source instance is alive.
                val previouslyOwnedPage = existingPage?.takeIf { owned ->
                    runCatching { !owned.isClosed && openPages.any { it === owned } }.getOrDefault(false)
                }
                val blankPage = openPages.firstOrNull { candidate ->
                    runCatching { !candidate.isClosed && candidate.url() == "about:blank" }
                        .getOrDefault(false)
                }
                val existingSlackPage = openPages.firstOrNull { candidate ->
                    runCatching { !candidate.isClosed && isReusableSlackLandingUrl(candidate.url()) }
                        .getOrDefault(false)
                }
                val activePage = previouslyOwnedPage
                    ?: watcherPage
                    ?: blankPage
                    ?: existingSlackPage
                    ?: existingContext.newPage()
                markWatcherPage(activePage)
                activePage.setDefaultNavigationTimeout(config.navigationTimeoutMillis)
                Triple(
                    activePage,
                    openPageUrls.getOrNull(openPages.indexOf(activePage)),
                    watcherPageIndex != null,
                )
            }.getOrNull()

            if (reusableSelection != null) {
                val (activePage, selectedLandingUrl, reusedWatcherPage) = reusableSelection
                traceId?.let {
                    emitDiagnostic(
                        traceId = it,
                        stage = "BROWSER_LANDING_SURFACE_SELECTED",
                        outcome = "SUCCEEDED",
                        reasonCode = when {
                            reusedWatcherPage -> "EXISTING_WATCHER_PAGE"
                            selectedLandingUrl == null -> "NEW_OR_BLANK_PAGE"
                            else -> "CLAIMED_BLANK_PAGE"
                        },
                    )
                    emitDiagnostic(it, "BROWSER_SESSION_REUSED", "SUCCEEDED")
                }
                initializeWorkspacePageIfBlank(activePage, traceId)
                repairMismatchedWorkspaceSignIn(activePage, traceId)
                page = activePage
                installUnexpectedPopupGuard(activePage)
                return activePage
            }

            // The context itself has gone away or cannot create a usable page. Discard
            // stale handles and let the normal recovery path below create a new context.
            closeBrowserSession()
        }

        // A persistent context can disappear when Chromium exits or the user
        // closes the browser window. Do not keep returning its stale Page;
        // release the dead Playwright connection and create a fresh session.
        traceId?.let {
            emitDiagnostic(
                traceId = it,
                stage = "BROWSER_SESSION_CREATE",
                outcome = "STARTED",
                reasonCode = if (wasRecovering) "STALE_SESSION_RECOVERY" else "INITIAL_SESSION",
            )
        }
        closeBrowserSession()

        Files.createDirectories(config.profileDirectory)
        val pw = Playwright.create()
        playwright = pw
        try {
            // The opt-in macOS path uses Launch Services with -n -g and attaches to
            // the dedicated persistent profile over loopback CDP. Other platforms retain
            // Playwright's native persistent-context connection.
            val browserContext = if (config.macOsBackgroundLaunch) {
                traceId?.let {
                    emitDiagnostic(
                        traceId = it,
                        stage = "BROWSER_BACKGROUND_LAUNCH",
                        outcome = "STARTED",
                        reasonCode = "MACOS_LAUNCH_SERVICES",
                    )
                }
                val session = MacOsBackgroundChromiumLauncher.launch(
                    playwright = pw,
                    profileDirectory = config.profileDirectory,
                    timeoutMillis = config.navigationTimeoutMillis.toLong().coerceAtLeast(1L),
                )
                attachedBrowser = session.browser
                browserCdpSession = session.browserCdpSession
                traceId?.let {
                    emitDiagnostic(
                        traceId = it,
                        stage = "BROWSER_BACKGROUND_LAUNCH",
                        outcome = "SUCCEEDED",
                        reasonCode = "MACOS_LAUNCH_SERVICES",
                    )
                }
                session.context
            } else {
                val options = com.microsoft.playwright.BrowserType.LaunchPersistentContextOptions()
                    .setHeadless(config.headless)
                pw.chromium().launchPersistentContext(config.profileDirectory, options)
            }
            val openPages = browserContext.pages()
            val openPageUrls = openPages.map { candidate ->
                runCatching { if (candidate.isClosed) null else candidate.url() }.getOrNull()
            }
            val openPageNames = openPages.map(::readPageWindowName)
            // Reuse only the page explicitly marked as Sphinx's watcher tab. Never
            // navigate an existing Slack tab belonging to the operator.
            val watcherPageIndex = selectWatcherPageIndex(openPageNames)
            val watcherPage = watcherPageIndex?.let(openPages::get)
            val existingSlackPage = openPages.firstOrNull { candidate ->
                runCatching { !candidate.isClosed && isReusableSlackLandingUrl(candidate.url()) }
                    .getOrDefault(false)
            }
            val blankPage = openPages.firstOrNull { candidate ->
                runCatching { !candidate.isClosed && candidate.url() == "about:blank" }
                    .getOrDefault(false)
            }
            // On process restart the in-memory Page handle is gone; recover the
            // existing Slack tab (including the sign-in page) before creating one.
            val activePage = watcherPage ?: existingSlackPage ?: blankPage ?: browserContext.newPage()
            markWatcherPage(activePage)
            activePage.setDefaultNavigationTimeout(config.navigationTimeoutMillis)
            val selectedLandingUrl = watcherPageIndex?.let(openPageUrls::getOrNull)
            traceId?.let {
                emitDiagnostic(
                    traceId = it,
                    stage = "BROWSER_LANDING_SURFACE_SELECTED",
                    outcome = "SUCCEEDED",
                    reasonCode = when {
                        watcherPageIndex != null -> "EXISTING_WATCHER_PAGE"
                        selectedLandingUrl == null -> "NEW_OR_BLANK_PAGE"
                        else -> "CLAIMED_BLANK_PAGE"
                    },
                )
            }
            initializeWorkspacePageIfBlank(activePage, traceId)
            repairMismatchedWorkspaceSignIn(activePage, traceId)

            context = browserContext
            page = activePage
            installUnexpectedPopupGuard(activePage)
            traceId?.let {
                emitDiagnostic(
                    traceId = it,
                    stage = "BROWSER_SESSION_CREATE",
                    outcome = "SUCCEEDED",
                    reasonCode = if (wasRecovering) "RECONNECTED" else "INITIALIZED",
                )
            }
            return activePage
        } catch (error: Exception) {
            closeBrowserSession()
            traceId?.let {
                emitDiagnostic(
                    traceId = it,
                    stage = "BROWSER_SESSION_CREATE",
                    outcome = "FAILED",
                    reasonCode = error::class.simpleName ?: "BROWSER_CREATE_FAILED",
                )
            }
            throw error
        }
    }

    /**
     * Returns true only for a Slack page belonging to this source's configured workspace.
     * Any route inside that workspace is valid, including the operator's global Threads view.
     */
    internal fun isConfiguredWorkspacePage(url: String): Boolean {
        val expectedWorkspaceId = config.workspaceId
            ?: extractSlackWorkspaceId(config.workspaceUrl)
            ?: return false
        return isSlackPage(url) && extractSlackWorkspaceId(url) == expectedWorkspaceId
    }

    /** True only for the configured workspace's global Threads route. */
    internal fun isGlobalThreadsPage(url: String): Boolean {
        val expectedWorkspaceId = config.workspaceId
            ?: extractSlackWorkspaceId(config.workspaceUrl)
            ?: return false
        if (!isConfiguredWorkspacePage(url)) return false
        val path = runCatching { URI(url).path.orEmpty().trimEnd('/') }.getOrDefault("")
        val expectedPath = "/client/$expectedWorkspaceId/threads"
        return path == expectedPath || path.startsWith("$expectedPath/")
    }

    private fun isSlackAuthenticationOrChallengePage(candidate: Page): Boolean {
        if (isReusableSlackLandingUrl(candidate.url()) && !isConfiguredWorkspacePage(candidate.url())) return true
        return runCatching {
            candidate.evaluate(
                """
                () => {
                  const visible = node => {
                    const style = getComputedStyle(node);
                    return style.display !== 'none' && style.visibility !== 'hidden' &&
                      node.getClientRects().length > 0;
                  };
                  const text = [
                    document.title || '',
                    (document.body?.innerText || '').slice(0, 10000),
                    ...[...document.querySelectorAll('iframe')].filter(visible)
                      .map(frame => [frame.title, frame.src].join(' '))
                  ].join(' ').toLowerCase();
                  return /captcha|verify (that )?you are human|prove you are human|security challenge|checking your browser|sign in to your workspace|enter your workspace.s slack url|recaptcha|hcaptcha/.test(text);
                }
                """.trimIndent(),
            ) as? Boolean ?: true
        }.getOrDefault(true)
    }

    /**
     * The persistent profile is dedicated to this watcher. Reuse its Slack page
     * even if the browser cleared window.name during Slack's auth redirect.
     */
    private fun isReusableSlackLandingUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        isSlackPage(url) && (
            isConfiguredWorkspacePage(url) ||
                uri.path.orEmpty().equals("/workspace-signin", ignoreCase = true) ||
                uri.path.orEmpty().contains("signin", ignoreCase = true) ||
                uri.path.orEmpty().contains("login", ignoreCase = true)
            )
    }.getOrDefault(false)

    /** Select only a tab explicitly marked as owned by this Slack watcher. */
    internal fun selectWatcherPageIndex(windowNames: List<String?>): Int? =
        windowNames.indexOfFirst { it == watcherPageMarker }.takeIf { it >= 0 }

    private fun readPageWindowName(candidate: Page): String? =
        runCatching { candidate.evaluate("() => window.name") as? String }.getOrNull()

    private fun markWatcherPage(candidate: Page) {
        candidate.evaluate("marker => { window.name = marker; return window.name; }", watcherPageMarker)
    }

    /**
     * Slack can persist an obsolete workspace ID inside the nested return_to query
     * of /workspace-signin. If it points at a different team, restart the sign-in
     * handoff at the explicitly configured destination instead of preserving the
     * stale redirect forever. Do not touch CAPTCHA/challenge pages or valid redirects.
     */
    private fun repairMismatchedWorkspaceSignIn(activePage: Page, traceId: String?) {
        if (config.mockFixturePath != null) return
        val currentUrl = runCatching { activePage.url() }.getOrNull() ?: return
        val uri = runCatching { URI(currentUrl) }.getOrNull() ?: return
        if (!isSlackPage(currentUrl) || !uri.path.equals("/workspace-signin", ignoreCase = true)) return
        val expectedWorkspaceId = config.workspaceId
            ?: extractSlackWorkspaceId(config.workspaceUrl)
            ?: return
        val returnTarget = uri.rawQuery.orEmpty()
            .split('&')
            .firstOrNull { it.substringBefore('=').equals("redir", ignoreCase = true) }
            ?.substringAfter('=', "")
            ?.let(::decodeNestedQueryValue)
            ?: return
        val returnedWorkspaceId = Regex("""/client/(T[A-Z0-9]{6,30})(?:/|$)""")
            .find(returnTarget)?.groupValues?.get(1)
            ?: return
        if (returnedWorkspaceId == expectedWorkspaceId) return

        val destination = config.initialConversationUrl ?: config.workspaceUrl
        val navigation = runCatching {
            activePage.navigate(destination)
        }
        traceId?.let {
            emitDiagnostic(
                traceId = it,
                stage = "BROWSER_SIGNIN_REDIRECT_REPAIRED",
                outcome = if (navigation.isSuccess) "SUCCEEDED" else "FAILED",
                reasonCode = "STALE_RETURN_TO_WORKSPACE_ID",
            )
        }
        navigation.getOrThrow()
    }

    private fun decodeNestedQueryValue(value: String): String {
        var decoded = value
        repeat(3) {
            val next = runCatching {
                java.net.URLDecoder.decode(decoded, Charsets.UTF_8)
            }.getOrDefault(decoded)
            if (next == decoded) return decoded
            decoded = next
        }
        return decoded
    }

    /**
     * Only a newly claimed blank tab may be navigated to the configured workspace.
     * Existing watcher tabs are left exactly where Slack (including its sign-in flow)
     * has placed them. Re-navigating an auth redirect every polling cycle creates a
     * reload loop when the operator is signed out.
     */
    internal fun shouldNavigateToWorkspace(url: String): Boolean = url == "about:blank"

    private fun initializeWorkspacePageIfBlank(activePage: Page, traceId: String?) {
        if (config.mockFixturePath != null) return
        val currentUrl = runCatching { activePage.url() }.getOrNull() ?: return
        if (!shouldNavigateToWorkspace(currentUrl)) return

        val navigation = runCatching { activePage.navigate(config.workspaceUrl) }
        traceId?.let {
            emitDiagnostic(
                traceId = it,
                stage = "BROWSER_WORKSPACE_INITIAL_NAVIGATION",
                outcome = if (navigation.isSuccess) "SUCCEEDED" else "FAILED",
                reasonCode = if (navigation.isSuccess) "NEW_BLANK_PAGE" else
                    navigation.exceptionOrNull()?.let { error -> error::class.simpleName } ?: "NAVIGATION_FAILED",
            )
        }
        navigation.getOrThrow()
    }

    /**
     * Closes the current browser window without deleting the persistent profile
     * or message cursor. The next scan detects the closed Page and reconnects.
     * This is also the supported recovery action after an expired browser session.
     */
    suspend fun resetBrowserSession() {
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                if (browserCdpSession != null) {
                    // In CDP mode Playwright is attached to Chromium's default persistent
                    // context, which cannot be closed independently. Close the browser
                    // process that Sphinx launched, then reconnect on the next scan.
                    closeBrowserSession()
                } else {
                    runCatching { context?.close() }
                }
            }
        }
    }

    /** Page-count seam used by offline regression tests for watcher-owned popup cleanup. */
    internal suspend fun currentBrowserPageCountForTesting(): Int =
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                context?.pages()?.size ?: 0
            }
        }

    /** Test seam for proving that the watcher restores a previously active mock conversation. */
    internal suspend fun setMockActiveConversationForTesting(conversationId: String) {
        require(config.mockFixturePath != null) { "Mock-only test helper" }
        require(isValidConversationId(conversationId)) { "Invalid mock conversation ID" }
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                val activePage = page?.takeIf { !it.isClosed } ?: error("Mock browser page is not open")
                val rows = activePage.locator(
                    config.selectors.conversationItems + "[" +
                        config.selectors.conversationIdAttribute + "='" + conversationId + "']",
                )
                require(rows.count() == 1) { "Mock conversation identity is missing or ambiguous" }
                rows.first().click()
                val workspaceId = extractMockWorkspaceId(config.workspaceUrl)
                    ?: error("Mock workspace ID is unavailable")
                check(
                    extractMockWorkspaceId(activePage.url()) == workspaceId &&
                        extractMockConversationId(activePage.url()) == conversationId,
                ) { "Mock conversation route did not update to the exact target" }
            }
        }
    }

    /** Test seam for reading the active mock route after a serialized operation. */
    internal suspend fun currentPageUrlForTesting(): String? =
        profileOperationQueue.withLock {
            withContext(browserDispatcher) {
                page?.takeIf { !it.isClosed }?.url()
            }
        }

    /**
     * The Slack watcher owns one persistent page. Popups created while a scan is
     * navigating the sidebar are not needed for read-only collection and otherwise
     * accumulate as unbounded Chromium tabs. Only close pages created during a scan;
     * manually opened pages outside a scan are left untouched.
     */
    private fun installUnexpectedPopupGuard(managedPage: Page) {
        if (guardedPopupPage === managedPage) return
        guardedPopupPage = managedPage
        // Page.onPopup is scoped to popups created by the Sphinx-managed Slack page.
        // Do not subscribe to BrowserContext.onPage: that would also observe and possibly
        // close unrelated pages opened manually by the operator in the same context.
        managedPage.onPopup { popup ->
            if (shouldCloseUnexpectedPopup(
                    scanActive = scanInProgress,
                    isManagedPopup = popup !== managedPage,
                ) &&
                runCatching { !popup.isClosed }.getOrDefault(false)
            ) {
                currentScanTraceId?.let { activeTraceId ->
                    emitDiagnostic(
                        traceId = activeTraceId,
                        stage = "BROWSER_POPUP",
                        outcome = "BLOCKED",
                        reasonCode = "UNEXPECTED_POPUP_CLOSED",
                    )
                }
                runCatching { popup.close() }
            }
        }
        // Pre-existing pages are never closed; only popups emitted by this page
        // during a watcher scan are eligible for cleanup.
        page = managedPage
    }

    internal fun shouldCloseUnexpectedPopup(scanActive: Boolean, isManagedPopup: Boolean): Boolean =
        scanActive && isManagedPopup

    private fun closeBrowserSession() {
        if (browserCdpSession != null) {
            // BrowserContext.close() cannot close the default persistent context exposed
            // by connectOverCDP. Browser.close is sent through our browser-level session
            // so the Sphinx-owned Chromium process exits while retaining its profile.
            runCatching { browserCdpSession?.send("Browser.close") }
            runCatching { browserCdpSession?.detach() }
            runCatching { attachedBrowser?.close() }
        } else {
            runCatching { context?.close() }
        }
        runCatching { playwright?.close() }
        attachedBrowser = null
        browserCdpSession = null
        context = null
        playwright = null
        page = null
        guardedPopupPage = null
        scanInProgress = false
        currentScanTraceId = null
        mockFixtureLoadedPage = null
    }

    private data class SlackConversationTarget(
        val id: String,
        val name: String,
        val kind: ConversationKind,
        val hasHref: Boolean,
        val readState: SlackConversationReadState = SlackConversationReadState.UNKNOWN,
        val isStarred: Boolean? = null,
        val sectionId: String? = null,
    )

    private data class ConversationItemLookup(
        val item: Locator?,
        val reasonCode: String? = null,
    )

    private fun findConversationItem(
        page: Page,
        target: SlackConversationTarget,
        selectors: SlackDomSelectors,
    ): ConversationItemLookup {
        // Re-select by stable ID because Slack may recycle virtual-list nodes after
        // route changes. Never fall back to an index when the stable match is absent
        // or ambiguous: doing so could read a different conversation.
        val id = target.id
        if (!isValidConversationId(id)) {
            return ConversationItemLookup(null, "INVALID_CONVERSATION_ID")
        }
        val byId = page.locator(
            selectors.conversationItems + "[" + selectors.conversationIdAttribute + "='" + id + "']",
        )
        return when (byId.count()) {
            0 -> ConversationItemLookup(null, "CONVERSATION_SELECTOR_NOT_FOUND")
            1 -> ConversationItemLookup(byId.first())
            else -> ConversationItemLookup(null, "AMBIGUOUS_CONVERSATION_SELECTOR")
        }
    }

    private fun activateMockFixtureConversation(
        traceId: String,
        page: Page,
        item: Locator,
        target: SlackConversationTarget,
        expectedWorkspaceId: String,
    ): Boolean {
        // Reading the conversation already active in the dedicated mock page is
        // passive and must not be blocked as a navigation to an unread target.
        // The guard remains mandatory before switching to any other conversation.
        if (isMockFixtureRoute(page.url(), expectedWorkspaceId, target.id)) {
            if (scanInProgress) scanNavigatedConversationIds += target.id
            return true
        }
        if (!mayNavigateToConversation(item, config.selectors)) return false
        if (scanInProgress) scanNavigatedConversationIds += target.id
        return try {
            item.scrollIntoViewIfNeeded()
            item.click(Locator.ClickOptions().setTimeout(config.navigationTimeoutMillis))
            val deadline = System.nanoTime() + (config.navigationTimeoutMillis * 1_000_000).toLong()
            while (System.nanoTime() < deadline) {
                if (isMockFixtureRoute(page.url(), expectedWorkspaceId, target.id)) return true
                page.waitForTimeout(50.0)
            }
            emitDiagnostic(traceId, "CONVERSATION_NAVIGATION", "FAILED", target.id, reasonCode = "NAVIGATION_TIMEOUT")
            false
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "CONVERSATION_NAVIGATION",
                outcome = "FAILED",
                conversationId = target.id,
                reasonCode = if (error::class.simpleName.orEmpty().contains("Timeout", ignoreCase = true)) "NAVIGATION_TIMEOUT" else "NAVIGATION_FAILED",
            )
            false
        }
    }

    private fun activateLiveConversation(
        traceId: String,
        page: Page,
        item: Locator,
        target: SlackConversationTarget,
        expectedWorkspaceId: String,
    ): Boolean {
        if (!target.id.matches(SLACK_CONVERSATION_ID)) return false
        if (!isSlackPage(page.url())) return false
        // Reading the already-active conversation does not trigger a navigation
        // side effect. The guard applies before every actual conversation switch.
        if (currentSlackConversationId(page.url(), expectedWorkspaceId) == target.id) {
            if (scanInProgress) scanNavigatedConversationIds += target.id
            return true
        }
        if (!mayNavigateToConversation(item, config.selectors)) return false
        if (scanInProgress) scanNavigatedConversationIds += target.id

        return try {
            item.scrollIntoViewIfNeeded()
            item.click(Locator.ClickOptions().setTimeout(config.navigationTimeoutMillis))
            val deadline = System.nanoTime() + (config.navigationTimeoutMillis * 1_000_000).toLong()
            while (System.nanoTime() < deadline) {
                if (currentSlackConversationId(page.url(), expectedWorkspaceId) == target.id) return true
                page.waitForTimeout(50.0)
            }
            emitDiagnostic(traceId, "CONVERSATION_NAVIGATION", "FAILED", target.id, reasonCode = "NAVIGATION_TIMEOUT")
            false
        } catch (error: Exception) {
            emitDiagnostic(
                traceId = traceId,
                stage = "CONVERSATION_NAVIGATION",
                outcome = "FAILED",
                conversationId = target.id,
                reasonCode = if (error::class.simpleName.orEmpty().contains("Timeout", ignoreCase = true)) "NAVIGATION_TIMEOUT" else "NAVIGATION_FAILED",
            )
            false
        }
    }

    private fun mayNavigateToConversation(item: Locator, selectors: SlackDomSelectors): Boolean =
        SlackObservationSafetyPolicy.mayNavigateToConversation(
            readState = conversationReadState(item, selectors),
            leaveUnseenMessagesUnreadPreferenceConfirmed = config.leaveUnseenMessagesUnreadPreferenceConfirmed,
            workspaceReadAttestationMatches =
                config.readOnlyNavigationAttestationWorkspaceId != null &&
                    config.readOnlyNavigationAttestationWorkspaceId == config.workspaceId,
        )

    /**
     * User-visible conversation state must come only from the explicitly configured
     * attribute and exact operator-supplied values. Generic badges and styling are
     * intentionally excluded; they are used only by the separate navigation guard.
     */
    private fun explicitConversationStarredState(
        item: Locator,
        selectors: SlackDomSelectors,
    ): Boolean? {
        val attribute = selectors.conversationStarredAttribute ?: return null
        return when (runCatching { item.getAttribute(attribute) }.getOrNull()?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    /**
     * Preserve only a bounded, identifier-shaped value from the explicit Slack
     * sidebar section attribute. Arbitrary DOM text is never persisted as metadata.
     */
    private fun explicitConversationSectionId(
        item: Locator,
        selectors: SlackDomSelectors,
    ): String? {
        val attribute = selectors.conversationSectionIdAttribute ?: return null
        val value = runCatching { item.getAttribute(attribute) }.getOrNull()?.trim() ?: return null
        return value.takeIf { SECTION_ID_PATTERN.matches(it) }
    }

    private fun explicitConversationReadState(
        item: Locator,
        selectors: SlackDomSelectors,
    ): SlackConversationReadState {
        val attribute = selectors.conversationReadStateAttribute ?: return SlackConversationReadState.UNKNOWN
        val value = runCatching { item.getAttribute(attribute) }.getOrNull()
            ?: return SlackConversationReadState.UNKNOWN
        return when (value) {
            selectors.conversationReadValue -> SlackConversationReadState.READ
            selectors.conversationUnreadValue -> SlackConversationReadState.UNREAD
            else -> SlackConversationReadState.UNKNOWN
        }
    }

    private fun conversationReadState(item: Locator, selectors: SlackDomSelectors): SlackConversationReadState {
        if (hasUnreadOrBadgeMarker(item)) return SlackConversationReadState.UNREAD
        return explicitConversationReadState(item, selectors)
    }

    private fun hasUnreadOrBadgeMarker(item: Locator): Boolean = runCatching {
        item.evaluate(
            """
            element => {
              const markerText = node => [
                node.getAttribute('aria-label') || '',
                node.getAttribute('data-qa') || '',
                node.getAttribute('data-testid') || '',
                node.getAttribute('class') || ''
              ].join(' ').toLowerCase();
              const unreadMarker = /(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/;
              const badgeMarker = /(^|[\s_-])badge([\s_-]|$)|badge[_-](count|indicator)/;

              // Slack's observed virtual-list wrapper groups the clickable row
              // and its unread/badge decorations. Inspect that exact row scope,
              // not unrelated neighboring conversations.
              const row = element.closest('[data-qa="virtual-list-item"]') || element;

              // Unread state can be marked on the row or one of its ancestors.
              let current = element;
              for (let depth = 0; current && depth < 6; depth += 1, current = current.parentElement) {
                if (unreadMarker.test(markerText(current))) return true;
              }

              // Slack may render the indicator as a descendant class rather than
              // an aria-label/data-qa attribute. Include descendants in the
              // virtual-list item and fail closed on generic badge decorations.
              const descendants = [row, ...row.querySelectorAll('*')].slice(0, 250);
              for (const node of descendants) {
                if (node !== row) {
                  const style = getComputedStyle(node);
                  if (style.display === 'none' || style.visibility === 'hidden' ||
                      node.getClientRects().length === 0) continue;
                }
                const marker = markerText(node);
                if (unreadMarker.test(marker) || badgeMarker.test(marker)) return true;
              }
              return false;
            }
            """.trimIndent(),
        ) as? Boolean ?: true
    }.getOrDefault(true)

    private fun isMockFixtureRoute(
        url: String,
        expectedWorkspaceId: String,
        expectedConversationId: String,
    ): Boolean = runCatching {
        val fragment = URI(url).fragment ?: return false
        Regex(
            "^/client/" + Regex.escape(expectedWorkspaceId) + "/" +
                Regex.escape(expectedConversationId) + "$",
        ).matches(fragment)
    }.getOrDefault(false)

    private fun extractMockWorkspaceId(url: String): String? = runCatching {
        val uri = URI(url)
        val route = if (uri.scheme == "https") {
            if (uri.userInfo != null || (uri.port != -1 && uri.port != 443)) return null
            uri.path.orEmpty()
        } else {
            // The mock browser uses about:blank; fixture clicks can encode its
            // synthetic route in the fragment so workspace transitions are testable.
            uri.rawFragment?.substringBefore('?') ?: return null
        }
        Regex("^/?client/(T[A-Z0-9-]{4,30})(?:/.*)?$")
            .matchEntire(route)
            ?.groupValues
            ?.get(1)
    }.getOrNull()

    private fun extractMockConversationId(url: String): String? = runCatching {
        val uri = URI(url)
        val route = if (uri.scheme == "https") {
            if (uri.userInfo != null || (uri.port != -1 && uri.port != 443)) return null
            uri.path.orEmpty()
        } else {
            uri.rawFragment?.substringBefore('?') ?: return null
        }
        Regex("^/?client/(T[A-Z0-9-]{4,30})/([CDG][A-Z0-9-]{4,30})(?:/.*)?$")
            .matchEntire(route)
            ?.groupValues
            ?.get(2)
    }.getOrNull()

    private fun extractSlackWorkspaceId(url: String): String? = runCatching {
        val uri = URI(url)
        if (uri.scheme != "https" || !isSlackHost(uri.host.orEmpty()) ||
            uri.userInfo != null || (uri.port != -1 && uri.port != 443)
        ) return null
        Regex("^/client/(T[A-Z0-9]{6,30})(?:/.*)?$")
            .matchEntire(uri.path.orEmpty())
            ?.groupValues
            ?.get(1)
    }.getOrNull()

    private fun currentSlackConversationId(url: String, workspaceId: String): String? = runCatching {
        val uri = URI(url)
        if (uri.scheme != "https" || !isSlackHost(uri.host.orEmpty()) ||
            uri.userInfo != null || (uri.port != -1 && uri.port != 443)
        ) return null
        Regex("^/client/" + Regex.escape(workspaceId) + "/([CDG][A-Z0-9]{4,30})(?:/.*)?$")
            .matchEntire(uri.path.orEmpty())
            ?.groupValues
            ?.get(1)
    }.getOrNull()

    private fun isSlackPage(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && isSlackHost(uri.host.orEmpty()) &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443)
    }.getOrDefault(false)

    private fun isSlackHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "slack.com" || normalized.endsWith(".slack.com")
    }

    private fun parseConversationKind(value: String): ConversationKind = when (value.lowercase()) {
        "im", "dm", "direct_message", "direct-message" -> ConversationKind.DIRECT_MESSAGE
        "mpim", "group_dm", "group-direct-message", "group_direct_message" -> ConversationKind.GROUP_DIRECT_MESSAGE
        "private_channel", "private-channel", "private" -> ConversationKind.PRIVATE_CHANNEL
        "channel", "public_channel", "public-channel", "public" -> ConversationKind.PUBLIC_CHANNEL
        else -> throw IllegalArgumentException("Unsupported Slack conversation kind '$value' from configured DOM attribute")
    }

    private fun innerText(parent: Locator, selector: String): String =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) "" else locator.first().innerText().trim()
        }.getOrDefault("")

    /** Read one visible semantic value only; ambiguous matches never become an authorization input. */
    private fun exactlyOneVisibleText(parent: Locator, selector: String): String? = runCatching {
        val nodes = parent.locator(selector)
        if (nodes.count() != 1) return null
        val node = nodes.first()
        if (!node.isVisible) return null
        node.innerText().trim().takeIf(String::isNotBlank)
    }.getOrNull()

    private fun attribute(parent: Locator, selector: String, name: String): String? =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) null else locator.first().getAttribute(name)
        }.getOrNull()

    private fun href(parent: Locator, selector: String): String? =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) null else locator.first().getAttribute("href")
        }.getOrNull()

    private fun selectorAttributeValues(
        parent: Locator,
        selector: String?,
        attribute: String?,
    ): Set<String> {
        if (selector == null || attribute == null) return emptySet()
        val locator = parent.locator(selector)
        return buildSet {
            for (index in 0 until locator.count()) {
                locator.nth(index).getAttribute(attribute)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    private fun readThreadMessages(
        parent: Locator,
        selectors: SlackDomSelectors,
        resolvePermalink: (messageId: String?, rawHref: String?) -> String?,
    ): List<SlackThreadMessageSnapshot> {
        val containersSelector = selectors.threadMessageContainers ?: return emptyList()
        val messageIdAttribute = selectors.threadMessageIdAttribute ?: return emptyList()
        val senderIdSelector = selectors.threadMessageSenderIdSelector ?: return emptyList()
        val senderIdAttribute = selectors.threadMessageSenderIdAttribute ?: return emptyList()
        val senderNameSelector = selectors.threadMessageSenderNameSelector ?: return emptyList()
        val timestampSelector = selectors.threadMessageTimestampSelector ?: return emptyList()
        val timestampAttribute = selectors.threadMessageTimestampAttribute ?: return emptyList()
        val textSelector = selectors.threadMessageTextSelector ?: return emptyList()
        val containers = parent.locator(containersSelector)
        return buildList {
            for (index in 0 until containers.count()) {
                val item = containers.nth(index)
                val text = innerText(item, textSelector)
                if (text.isBlank()) continue
                val rawReplyId = item.getAttribute(messageIdAttribute)
                val replyId = rawReplyId?.takeIf(::isValidMessageId)
                if (replyId == null) {
                    // Skip invalid thread reply IDs to prevent text-like or overlong IDs
                    // from entering production JSONL output
                    continue
                }
                val rawPermalink = selectors.threadMessagePermalinkSelector?.let { href(item, it) }
                add(
                    SlackThreadMessageSnapshot(
                        messageId = replyId,
                        senderId = attribute(item, senderIdSelector, senderIdAttribute),
                        senderName = innerText(item, senderNameSelector).ifBlank { null },
                        sentAt = attribute(item, timestampSelector, timestampAttribute),
                        text = text,
                        permalink = resolvePermalink(replyId, rawPermalink),
                        mentionedUserIds = selectorAttributeValues(
                            item,
                            selectors.mentionTargetSelector,
                            selectors.mentionTargetAttribute,
                        ),
                        hasHereMention = HERE_MENTION.containsMatchIn(text),
                        attachments = readAttachments(item, selectors),
                    ),
                )
            }
        }
    }

    private fun readAttachments(
        parent: Locator,
        selectors: SlackDomSelectors,
    ): List<SlackAttachmentSnapshot> {
        val selector = selectors.attachmentSelector ?: return emptyList()
        val nameSelector = selectors.attachmentNameSelector
        val locator = parent.locator(selector)
        return buildList {
            for (index in 0 until locator.count()) {
                val item = locator.nth(index)
                val url = item.getAttribute("href")?.takeIf(String::isNotBlank) ?: continue
                val name = nameSelector?.let { innerText(item, it).ifBlank { null } }
                val id = selectors.attachmentIdAttribute
                    ?.let { item.getAttribute(it)?.takeIf(String::isNotBlank) }
                add(SlackAttachmentSnapshot(name = name, url = url, id = id))
            }
        }
    }

    private fun parseSlackTimestamp(value: String): Instant? {
        runCatching { Instant.parse(value) }.getOrNull()?.let { return it }
        runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()?.let { return it }
        val epoch = value.toDoubleOrNull() ?: return null
        val seconds = epoch.toLong()
        val nanos = ((epoch - seconds) * 1_000_000_000).toLong().coerceIn(0, 999_999_999)
        return runCatching { Instant.ofEpochSecond(seconds, nanos) }.getOrNull()
    }

    override fun close() {
        runBlocking {
            profileOperationQueue.withLock {
                withContext(browserDispatcher) {
                    closeBrowserSession()
                }
            }
        }
        browserDispatcher.close()
    }

    private companion object {
        val HERE_MENTION = Regex("(?i)(?:^|\\s)@here\\b")
        val SLACK_WORKSPACE_ID = Regex("^T[A-Z0-9]{6,30}$")
        val MOCK_WORKSPACE_ID = Regex("^T[A-Z0-9-]{4,30}$")
        val SLACK_CONVERSATION_ID = Regex("^[CDG][A-Z0-9]{4,30}$")
        val MOCK_CONVERSATION_ID = Regex("^[CDG][A-Z0-9-]{4,30}$")
        val SLACK_MESSAGE_ID = Regex("^\\d{10}\\.\\d{6}$")
        val PROFILE_OPERATION_QUEUES = ConcurrentHashMap<Path, Mutex>()

        const val REACTION_SETTLE_TIMEOUT_MILLIS = 3_000L
        const val REACTION_SETTLE_POLL_MILLIS = 100L
        const val POST_STATE_ADDED = "added"
        const val POST_STATE_REMOVED = "removed"

        fun sharedProfileOperationQueue(profileDirectory: Path): Mutex =
            PROFILE_OPERATION_QUEUES.computeIfAbsent(profileDirectory.toAbsolutePath().normalize()) { Mutex() }
    }
}
