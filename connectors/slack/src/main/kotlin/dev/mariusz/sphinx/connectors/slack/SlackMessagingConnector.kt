package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.application.CapabilityAwareMessagingConnector
import dev.mariusz.sphinx.application.ConnectorHealthTracker
import dev.mariusz.sphinx.application.OutboundAuditUnavailableException
import dev.mariusz.sphinx.application.NoOpSlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.automation.AutomationDecision
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.AutomationTriggerContext
import dev.mariusz.sphinx.automation.AutomationType
import dev.mariusz.sphinx.automation.DenialReason as AutomationDenialReason
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.domain.AttachmentMetadata
import dev.mariusz.sphinx.domain.AttachmentId
import dev.mariusz.sphinx.domain.ConnectorCapabilities
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorDescriptor
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessageReadFreshness
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessageReadState
import dev.mariusz.sphinx.domain.MentionKind
import dev.mariusz.sphinx.domain.MentionTarget
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.ThreadContext
import dev.mariusz.sphinx.domain.ThreadContextCompleteness
import dev.mariusz.sphinx.domain.ThreadMessageContext
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Provider-neutral adapter over the Slack Playwright source.
 *
 * Reads are passive and never call SlackIntakeService or create Manul/Todo tasks. Every refresh
 * uses the same profile lock as the background watcher but does not advance the watcher's cursor.
 * DM, Group DM and @here intake filters are always enabled at the connector boundary.
 * Every domain capability is advertised optimistically so MCP agents can discover and attempt
 * every operation. Missing UI selectors or provider implementations are reported at invocation
 * time. Provider mutations still require exact target evidence, READ proof, allowlist authorization,
 * durable audit and post-action verification; advertising a capability does not bypass those gates.
 * Automatic messaging and replies are also force-enabled; the emergency-disable kill switch,
 * outbound allowlist, rate limits and durable audit gates remain authoritative.
 */
class SlackMessagingConnector(
    private val source: SlackSnapshotReader,
    workspaceName: String,
    workspaceUrl: String,
    private val currentUserId: String,
    @Suppress("UNUSED_PARAMETER")
    includeDirectMessages: Boolean = true,
    @Suppress("UNUSED_PARAMETER")
    includeGroupDirectMessages: Boolean = true,
    @Suppress("UNUSED_PARAMETER")
    includeHereMentions: Boolean = true,
    @Suppress("UNUSED_PARAMETER")
    threadContextSupported: Boolean = true,
    private val healthTracker: ConnectorHealthTracker? = null,
    private val maxFreshnessAgeMillis: Long = 120_000,
    private val clock: Clock = Clock.systemUTC(),
    @Suppress("UNUSED_PARAMETER")
    sendMessagesEnabled: Boolean = true,
    private val outboundPolicy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(),
    private val outboundAuditRecorder: OutboundAuditRecorder = OutboundAuditRecorder.NoOp,
    private val outboundDenialNotifier: OutboundDenialNotifier = OutboundDenialNotifier.NoOp,
    private val diagnostics: SlackDiagnosticLogger = NoOpSlackDiagnosticLogger,
    private val userDirectoryStore: SlackUserDirectoryStore? = null,
) : CapabilityAwareMessagingConnector(
    // Capability advertisement is intentionally optimistic: every known capability is
    // exposed to MCP so agents attempt it. Unsupported paths return explicit runtime errors;
    // they are never silently hidden or downgraded to a different operation.
    descriptor = createDescriptor(),
    outboundPolicy = outboundPolicy,
    outboundAuditRecorder = outboundAuditRecorder,
    outboundDenialNotifier = outboundDenialNotifier,
) {
    private val configuredWorkspaceUrl = workspaceUrl
    private val conversationReadStateSupported = source.supportsConversationReadState &&
        source is SlackConversationReadStateReader
    private val provider = descriptor.provider
    private val workspace = providerWorkspace(descriptor, workspaceName, workspaceUrl)
    private val operator = UserReference(workspace, UserId(currentUserId))
    private val threadsViewReader = source as? SlackThreadsViewReader
    private val threadsNavigationReader = source as? SlackThreadsNavigationReader
    private val uiMessageSender = source as? SlackUiMessageSender
    private val uiEmojiReactionSource = source as? SlackUiEmojiReactionSource
    /** True only when the configured Playwright source supports passive global Threads reads. */
    val supportsGlobalThreadsView: Boolean get() = threadsViewReader != null
    /** True only when the current UI profile can safely address a specific thread root. */
    val supportsThreadSend: Boolean get() = uiMessageSender?.supportsThreadSend == true

    /**
     * Reads the currently open global Threads view without navigating or changing read state.
     * Returns null when Threads is not currently open or the DOM cannot be identified safely.
     */
    suspend fun inspectGlobalThreadsViewNow(): SlackThreadsViewReadResult {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val result = try {
            threadsViewReader?.inspectThreadsViewNow(traceId)
                ?: SlackThreadsViewReadResult(SlackThreadsViewReadStatus.VIEW_UNAVAILABLE)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnosticRead(
                traceId = traceId,
                operation = "sphinx_threads_view",
                outcome = "FAILED",
                sourceMode = source.sourceMode,
                reasonCode = error::class.simpleName ?: "SOURCE_ERROR",
                durationMillis = elapsedMillis(startedAt),
            )
            throw error
        }
        diagnosticRead(
            traceId = traceId,
            operation = "sphinx_threads_view",
            outcome = if (result.snapshot == null) result.status.name else "SUCCEEDED",
            sourceMode = source.sourceMode,
            reasonCode = result.status.name.takeIf { result.snapshot == null },
            conversationCount = result.snapshot?.entries?.size,
            messageCount = result.snapshot?.entries?.sumOf { if (it.latestReply == null) 1 else 2 },
            durationMillis = elapsedMillis(startedAt),
        )
        return result
    }

    /** Compatibility convenience for callers that need only the captured snapshot. */
    suspend fun readGlobalThreadsViewNow(): SlackThreadsViewSnapshot? =
        inspectGlobalThreadsViewNow().snapshot

    /** True only when this source implements explicit sidebar navigation and post-click verification. */
    val supportsGlobalThreadsNavigation: Boolean get() = threadsNavigationReader != null

    /** Explicit navigation; never invoked implicitly by the passive read tool. */
    suspend fun navigateGlobalThreadsViewNow(): SlackThreadsNavigationResult? {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val result = try {
            threadsNavigationReader?.navigateToThreadsViewNow(traceId)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnosticRead(
                traceId = traceId,
                operation = "sphinx_navigate_threads_view",
                outcome = "FAILED",
                sourceMode = source.sourceMode,
                reasonCode = error::class.simpleName ?: "SOURCE_ERROR",
                durationMillis = elapsedMillis(startedAt),
            )
            throw error
        }
        diagnosticRead(
            traceId = traceId,
            operation = "sphinx_navigate_threads_view",
            outcome = result?.status?.name ?: "UNAVAILABLE",
            sourceMode = source.sourceMode,
            reasonCode = result?.status?.name ?: "NAVIGATION_NOT_SUPPORTED",
            conversationCount = result?.candidateCount,
            durationMillis = elapsedMillis(startedAt),
        )
        return result
    }

    /**
     * Reads read-state labels from the already-visible sidebar only. This never opens
     * an unread channel and never advances the background watcher cursor.
     */
    suspend fun readConversationReadStatesNow(): ConnectorResult<List<SlackConversationReadStateSnapshot>> {
        if (!conversationReadStateSupported) {
            return ConnectorResult.Failure(
                ConnectorError.UnsupportedCapability(ConnectorCapability.READ_UNREAD_STATE),
            )
        }
        val reader = source as? SlackConversationReadStateReader
            ?: return ConnectorResult.Failure(
                ConnectorError.UnsupportedCapability(ConnectorCapability.READ_UNREAD_STATE),
            )
        return try {
            ConnectorResult.Success(reader.readConversationReadStatesNow())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ConnectorResult.Failure(
                ConnectorError.ProviderUnavailable(
                    detail = error::class.simpleName ?: "CONVERSATION_READ_STATE_UNAVAILABLE",
                    retryable = true,
                ),
            )
        }
    }

    val providerReference: ProviderReference get() = provider
    val workspaceReference: WorkspaceReference get() = workspace
    val operatorReference: UserReference get() = operator
    private val intakePolicy = SlackIntakePolicy(
        SlackIntakeSettings(
            currentUserId = currentUserId,
            includeDirectMessages = true,
            includeGroupDirectMessages = true,
            includeHereMentions = true,
        ),
    )
    private val cacheMutex = Mutex()
    private var cachedSnapshots: List<SlackMessageSnapshot>? = null
    private var cachedObservation: SlackSnapshotObservation? = null
    /**
     * Keys whose duplicate provider observations disagree on message identity. Keep one
     * representative snapshot for ordinary history reads, but never trust these keys for an
     * exact permalink lookup.
     */
    private var cachedAmbiguousSnapshotKeys: Set<String> = emptySet()
    private var cachedSourceMode: String = "UNKNOWN"
    private var cachedSourceTraceId: String? = null
    private var cacheRefreshedAt: Instant? = null
    /** Targeted history snapshots are kept separately so recent-message reads stay bounded. */
    private val targetedHistoryCache = linkedMapOf<String, List<SlackMessageSnapshot>>()
    private val targetedHistoryMetadataCache = linkedMapOf<String, Map<String, String>>()

    init {
        require(currentUserId.isNotBlank()) { "currentUserId must be configured" }
        require(maxFreshnessAgeMillis > 0) { "maxFreshnessAgeMillis must be positive" }
    }

    override suspend fun readRecentMessages(query: RecentMessagesQuery): ConnectorResult<MessagePage> {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val operation = "sphinx_recent_messages"
        if (query.unreadOnly && !conversationReadStateSupported) {
            diagnosticRead(traceId, operation, "UNSUPPORTED", reasonCode = "READ_UNREAD_STATE_UNSUPPORTED", durationMillis = elapsedMillis(startedAt))
            return ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.READ_UNREAD_STATE))
        }
        if (query.workspace != workspace) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "WORKSPACE_MISMATCH")
            return invalidQuery("WORKSPACE_MISMATCH")
        }
        val requestedOperator = query.operatorUser
        if (requestedOperator != null &&
            (requestedOperator.workspace != workspace || requestedOperator.id != operator.id)
        ) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "OPERATOR_MISMATCH")
            return invalidQuery("OPERATOR_MISMATCH")
        }
        if (query.providerFilter != null && query.providerFilter != provider.id) {
            diagnosticRead(traceId, operation, "EMPTY", reasonCode = "PROVIDER_FILTER_MISMATCH", durationMillis = elapsedMillis(startedAt))
            return ConnectorResult.Success(MessagePage(messages = emptyList()))
        }

        val loaded = loadSnapshots(query.refresh, traceId)
        if (loaded == null) {
            diagnosticRead(traceId, operation, "FAILED", reasonCode = "SLACK_READ_UNAVAILABLE", durationMillis = elapsedMillis(startedAt))
            return unavailableReadResult()
        }
        val relevant = loaded.snapshots.mapNotNull { snapshot ->
            if (query.unreadOnly && snapshot.conversationReadState != SlackConversationReadState.UNREAD) {
                return@mapNotNull null
            }
            val relevance = intakePolicy.classifyForPersonalRead(snapshot)
            if (!query.unreadOnly && relevance == null) return@mapNotNull null
            if (query.since != null && snapshot.sentAt.isBefore(query.since)) return@mapNotNull null
            val conversationIdFilter = query.conversationIdFilter
            if (conversationIdFilter != null && snapshot.conversationId != conversationIdFilter.value) return@mapNotNull null
            if (query.conversationKindFilter != null && snapshot.conversationKind != query.conversationKindFilter) return@mapNotNull null
            toNormalizedMessage(snapshot, relevance?.name)
        }.distinctBy { it.reference }
        val result = page(
            messages = relevant,
            limit = query.page.limit,
            cursor = query.page.cursor,
            direction = PageDirection.OLDER,
            scope = recentCursorScope(query),
            freshness = loaded.freshness,
        )
        diagnosticRead(
            traceId = traceId,
            operation = operation,
            outcome = "SUCCEEDED",
            sourceMode = loaded.sourceMode,
            sourceTraceId = loaded.sourceTraceId,
            reasonCode = if (query.refresh) "REFRESHED" else "CACHE_HIT",
            conversationCount = relevant.map { it.reference.conversation.id.value }.distinct().size,
            messageCount = relevant.size,
            durationMillis = elapsedMillis(startedAt),
        )
        return result
    }

    override suspend fun readConversationHistory(query: ConversationHistoryQuery): ConnectorResult<MessagePage> {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val operation = "sphinx_conversation_history"
        if (query.conversation.workspace != workspace) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "WORKSPACE_MISMATCH")
            return invalidQuery("WORKSPACE_MISMATCH")
        }
        if (query.conversation.workspace.provider.id != provider.id) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "PROVIDER_MISMATCH")
            return invalidQuery("PROVIDER_MISMATCH")
        }

        val requestedConversationId = query.conversation.id.value
        val targetedHistoryReader = if (query.refresh) {
            (source as? SlackConversationHistoryReader)
                ?.takeIf { it.supportsTargetedConversationHistory }
        } else {
            null
        }
        val cachedTargetedHistory = if (targetedHistoryReader == null && !query.refresh) {
            readCachedTargetedHistory(requestedConversationId)
        } else {
            null
        }
        val cursorScope = query.page.cursor?.let { cursor ->
            runCatching { decodeCursor(cursor).scope }.getOrNull()
        }
        if (cursorScope?.startsWith("targeted-history|") == true &&
            targetedHistoryReader == null && cachedTargetedHistory == null
        ) {
            diagnosticRead(
                traceId = traceId,
                operation = operation,
                outcome = "FAILED",
                reasonCode = "HISTORY_CURSOR_CACHE_EXPIRED",
                durationMillis = elapsedMillis(startedAt),
            )
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "HISTORY_CURSOR_CACHE_EXPIRED",
                    detail = "The in-memory targeted Slack history cache is no longer available. Restart pagination with a fresh history read (omit cursor or set refresh=true).",
                    retryable = true,
                ),
            )
        }
        // A targeted history refresh must not depend on a successful workspace-wide
        // watcher scan. Use any cached snapshots only as metadata enrichment; if no
        // cache exists, the exact-conversation reader can still perform the read.
        val loadedFromWatcher = if (targetedHistoryReader != null) {
            loadSnapshots(refresh = false, traceId = traceId)
        } else {
            loadSnapshots(query.refresh, traceId)
        }
        val loaded = loadedFromWatcher ?: if (targetedHistoryReader != null || cachedTargetedHistory != null) {
            val fallbackSnapshots = cachedTargetedHistory?.first.orEmpty()
            SnapshotRead(
                snapshots = fallbackSnapshots,
                ambiguousSnapshotKeys = emptySet(),
                observation = cachedTargetedHistory?.let { cached ->
                    SlackSnapshotObservation(
                        snapshots = cached.first,
                        discoveredConversationIds = setOf(requestedConversationId),
                        observedConversationIds = setOf(requestedConversationId),
                    )
                },
                sourceMode = fallbackSnapshots.firstOrNull()?.sourceMode ?: source.sourceMode,
                sourceTraceId = fallbackSnapshots.firstOrNull()?.traceId ?: traceId,
                freshness = MessageReadFreshness(
                    sourceState = healthTracker?.snapshot()?.state?.name ?: "CONNECTED",
                    lastSuccessfulScanAt = healthTracker?.snapshot()?.lastSuccessfulScanAt,
                    refreshedAt = clock.instant(),
                    stale = false,
                ),
            )
        } else {
            null
        }
        if (loaded == null) {
            diagnosticRead(traceId, operation, "FAILED", reasonCode = "SLACK_READ_UNAVAILABLE", durationMillis = elapsedMillis(startedAt))
            return unavailableReadResult()
        }
        val observation = loaded.observation
        if (observation != null && requestedConversationId !in observation.observedConversationIds &&
            targetedHistoryReader == null && cachedTargetedHistory == null
        ) {
            val blockedReason = observation.blockedConversationReasons[requestedConversationId]
            val failureCode = when {
                blockedReason != null -> "CONVERSATION_NAVIGATION_BLOCKED"
                observation.globalBlockReason != null -> "SLACK_OBSERVATION_BLOCKED"
                requestedConversationId in observation.discoveredConversationIds -> "CONVERSATION_NOT_OBSERVED"
                else -> "CONVERSATION_NOT_FOUND"
            }
            val detail = when {
                blockedReason != null ->
                    "Slack did not open the requested conversation because navigation was blocked by $blockedReason."
                observation.globalBlockReason != null ->
                    "Slack observation was blocked before conversations could be inspected: ${observation.globalBlockReason}."
                requestedConversationId in observation.discoveredConversationIds ->
                    "The requested conversation was discovered but was not observed in this bounded scan."
                else ->
                    "The requested conversation was not present in the discovered Slack sidebar candidates."
            }
            diagnosticRead(
                traceId = traceId,
                operation = operation,
                outcome = if (blockedReason != null || observation.globalBlockReason != null) "BLOCKED" else "NOT_OBSERVED",
                sourceMode = loaded.sourceMode,
                sourceTraceId = loaded.sourceTraceId,
                reasonCode = blockedReason ?: observation.globalBlockReason ?: failureCode,
                conversationCount = 0,
                messageCount = 0,
                durationMillis = elapsedMillis(startedAt),
            )
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = failureCode,
                    detail = detail,
                    retryable = failureCode != "CONVERSATION_NOT_FOUND",
                ),
            )
        }
        val historyObservation = if (targetedHistoryReader != null) {
            try {
                targetedHistoryReader.readConversationHistoryNow(requestedConversationId, traceId)
                    ?: throw IllegalStateException("TARGETED_HISTORY_READ_UNAVAILABLE")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnosticRead(
                    traceId = traceId,
                    operation = operation,
                    outcome = "FAILED",
                    sourceMode = loaded.sourceMode,
                    sourceTraceId = loaded.sourceTraceId,
                    reasonCode = error.message?.takeIf(String::isNotBlank) ?: "HISTORY_BACKFILL_FAILED",
                    durationMillis = elapsedMillis(startedAt),
                )
                return ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "SLACK_HISTORY_BACKFILL_FAILED",
                        detail = "Slack could not traverse the requested conversation history safely: ${error.message ?: "unknown provider error"}.",
                        retryable = true,
                    ),
                )
            }
        } else null
        val historySnapshots: List<SlackMessageSnapshot>
        val historyMetadata: Map<String, String>
        if (historyObservation != null) {
            // The targeted virtualized-history pass is authoritative for message
            // coverage, while the watcher cache may carry richer thread and attachment
            // metadata for messages it already observed. Preserve those fields.
            val cachedConversationMessages = loaded.snapshots
                .asSequence()
                .filter { it.conversationId == requestedConversationId }
                .associateBy { it.messageTs }
            val enriched = historyObservation.snapshots.map { refreshed ->
                val cached = cachedConversationMessages[refreshed.messageTs]
                    ?: return@map refreshed
                refreshed.copy(
                    permalink = refreshed.permalink ?: cached.permalink,
                    threadRootTs = refreshed.threadRootTs ?: cached.threadRootTs,
                    threadContextText = refreshed.threadContextText ?: cached.threadContextText,
                    threadMessages = refreshed.threadMessages.ifEmpty { cached.threadMessages },
                    mentionedUserIds = refreshed.mentionedUserIds.ifEmpty { cached.mentionedUserIds },
                    attachments = refreshed.attachments.ifEmpty { cached.attachments },
                )
            }
            historyMetadata = mapOf(
                "historyTraversal" to if (historyObservation.reachedConversationStart) {
                    "REACHED_CONVERSATION_START"
                } else {
                    "PARTIAL"
                },
                "historyScrollIterations" to historyObservation.scrollIterations.toString(),
                "olderSlackHistoryLoaded" to
                    (historyObservation.snapshots.size > historyObservation.initialVisibleMessageCount).toString(),
                "reachedConversationStart" to historyObservation.reachedConversationStart.toString(),
            )
            val snapshotsToCache = if (historyObservation.reachedConversationStart) {
                enriched
            } else {
                loaded.snapshots.filter { it.conversationId == requestedConversationId } + enriched
            }
            historySnapshots = cacheTargetedHistory(
                conversationId = requestedConversationId,
                snapshots = snapshotsToCache,
                reachedConversationStart = historyObservation.reachedConversationStart,
                metadata = historyMetadata,
            )
        } else if (cachedTargetedHistory != null) {
            historySnapshots = cachedTargetedHistory.first
            historyMetadata = cachedTargetedHistory.second
        } else {
            historySnapshots = loaded.snapshots
            historyMetadata = emptyMap()
        }
        val history = historySnapshots.asSequence()
            .filter { it.conversationId == requestedConversationId }
            .map { toNormalizedMessage(it, intakePolicy.classifyForPersonalRead(it)?.name) }
            .distinctBy { it.reference }
            .toList()
        val result = page(
            messages = history,
            limit = query.page.limit,
            cursor = query.page.cursor,
            direction = query.direction,
            scope = "${if (historyObservation != null || cachedTargetedHistory != null) "targeted-history" else "history"}|${query.conversation.id.value}|threads=true",
            freshness = if (historyObservation != null) {
                loaded.freshness.copy(refreshedAt = clock.instant(), stale = false)
            } else {
                loaded.freshness
            },
        )
        val resultWithHistoryMetadata = if (historyMetadata.isEmpty()) {
            result
        } else {
            when (result) {
                is ConnectorResult.Success -> ConnectorResult.Success(
                    result.value.copy(metadata = result.value.metadata + historyMetadata),
                )
                is ConnectorResult.Failure -> result
            }
        }
        diagnosticRead(
            traceId = traceId,
            operation = operation,
            outcome = "SUCCEEDED",
            sourceMode = loaded.sourceMode,
            sourceTraceId = loaded.sourceTraceId,
            reasonCode = when {
                !query.refresh && cachedTargetedHistory != null -> "CACHE_HIT_TARGETED_HISTORY"
                !query.refresh -> "CACHE_HIT"
                historyObservation == null -> "REFRESHED"
                historyObservation.reachedConversationStart -> "REFRESHED_HISTORY_REACHED_START"
                else -> "REFRESHED_HISTORY_PARTIAL"
            },
            conversationCount = 1,
            messageCount = history.size,
            durationMillis = elapsedMillis(startedAt),
        )
        return resultWithHistoryMetadata
    }

    /**
     * Reads exactly one message identified by a workspace-scoped Slack archive permalink.
     * The URL is validated before any refresh. Shared app.slack.com links are rejected
     * because the archive path contains no workspace ID and cannot prove workspace scope.
     */
    suspend fun readMessageByPermalink(
        permalink: String,
        refresh: Boolean = true,
    ): ConnectorResult<NormalizedMessage> {
        val parsed = SlackPermalinkResolver.parseWorkspaceMessageUrl(
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            rawUrl = permalink,
        ) ?: return invalidQuery("INVALID_OR_UNSUPPORTED_PERMALINK")

        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val loaded = loadSnapshots(refresh, traceId)
            ?: return unavailableReadResult()
        val matches = loaded.snapshots.filter {
            it.conversationId == parsed.conversationId && it.messageTs == parsed.messageTimestamp
        }
        val snapshot = when (matches.size) {
            0 -> return invalidQuery("MESSAGE_NOT_FOUND")
            1 -> matches.single()
            else -> return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
        }.copy(permalink = parsed.canonicalUrl)
        val message = toNormalizedMessage(
            snapshot = snapshot,
            relevance = intakePolicy.classifyForPersonalRead(snapshot)?.name,
        )
        diagnosticRead(
            traceId = traceId,
            operation = "sphinx_message_by_permalink",
            outcome = "SUCCEEDED",
            sourceMode = loaded.sourceMode,
            sourceTraceId = loaded.sourceTraceId,
            conversationCount = 1,
            messageCount = 1,
            durationMillis = elapsedMillis(startedAt),
        )
        return ConnectorResult.Success(message)
    }

    /**
     * Resolves a root or reply permalink to the exact observed thread root using cached
     * snapshots only. This method never refreshes Playwright, navigates Slack or changes
     * read/unread state. If the root or requested reply is not present in the cache, it
     * returns a typed invalid-query result rather than attempting UI navigation.
     */
    suspend fun readThreadByPermalink(
        permalink: String,
    ): ConnectorResult<SlackThreadByPermalinkReadResult> {
        val parsed = SlackPermalinkResolver.parseWorkspaceThreadUrl(
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            rawUrl = permalink,
        ) ?: return invalidQuery("INVALID_OR_UNSUPPORTED_PERMALINK")

        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val loaded = loadSnapshots(refresh = false, traceId = traceId)
            ?: return invalidQuery("THREAD_SNAPSHOT_CACHE_UNAVAILABLE")

        val rootCacheKey = snapshotCacheKey(parsed.conversationId, parsed.threadRootTimestamp)
        if (rootCacheKey in loaded.ambiguousSnapshotKeys) {
            return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
        }
        val requestedCacheKey = snapshotCacheKey(parsed.conversationId, parsed.messageTimestamp)
        if (parsed.isReply && requestedCacheKey in loaded.ambiguousSnapshotKeys) {
            return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
        }

        val rootMatches = loaded.snapshots.filter {
            it.conversationId == parsed.conversationId &&
                it.messageTs == parsed.threadRootTimestamp
        }
        val rootSnapshot = when (rootMatches.size) {
            0 -> return invalidQuery("THREAD_ROOT_NOT_CAPTURED")
            1 -> rootMatches.single()
            else -> return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
        }
        if (rootSnapshot.threadRootTs != null &&
            rootSnapshot.threadRootTs != parsed.threadRootTimestamp
        ) {
            return invalidQuery("THREAD_ROOT_IDENTITY_MISMATCH")
        }

        // Multiple DOM observations can describe the same reply. Collapse exact
        // duplicates, but never choose one of two conflicting payloads for one ID.
        // The root itself is not a reply, even when a summary fallback carries its ID.
        val uniqueThreadReplies = linkedMapOf<String, SlackThreadMessageSnapshot>()
        for (reply in rootSnapshot.threadMessages) {
            val replyId = reply.messageId?.takeIf(String::isNotBlank)
                ?: return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
            if (replyId == parsed.threadRootTimestamp) continue
            val previous = uniqueThreadReplies[replyId]
            if (previous != null && previous != reply) {
                return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
            }
            if (previous == null) uniqueThreadReplies[replyId] = reply
        }

        var resolvedRoot = rootSnapshot.copy(threadMessages = uniqueThreadReplies.values.toList())
        if (parsed.isReply) {
            val embeddedReplies = resolvedRoot.threadMessages.filter {
                it.messageId == parsed.messageTimestamp
            }
            val standaloneReplySnapshots = loaded.snapshots.filter {
                it.conversationId == parsed.conversationId &&
                    it.messageTs == parsed.messageTimestamp &&
                    it.threadRootTs == parsed.threadRootTimestamp
            }
            if (embeddedReplies.size > 1 || standaloneReplySnapshots.size > 1) {
                return invalidQuery("PERMALINK_MATCH_AMBIGUOUS")
            }

            val standaloneReply = standaloneReplySnapshots.singleOrNull()
            val observedReply = when {
                embeddedReplies.size == 1 -> {
                    val embedded = embeddedReplies.single()
                    if (standaloneReply != null &&
                        (standaloneReply.senderId != embedded.senderId ||
                            standaloneReply.text != embedded.text)
                    ) {
                        return invalidQuery("PERMALINK_REPLY_IDENTITY_MISMATCH")
                    }
                    embedded
                }
                standaloneReply != null -> SlackThreadMessageSnapshot(
                    messageId = standaloneReply.messageTs,
                    senderId = standaloneReply.senderId,
                    senderName = standaloneReply.senderDisplayName,
                    sentAt = standaloneReply.sentAt.toString(),
                    text = standaloneReply.text,
                    permalink = standaloneReply.permalink,
                    mentionedUserIds = standaloneReply.mentionedUserIds,
                    hasHereMention = standaloneReply.hasHereMention,
                    attachments = standaloneReply.attachments,
                )
                else -> return invalidQuery("THREAD_REPLY_NOT_CAPTURED")
            }
            resolvedRoot = resolvedRoot.copy(
                threadMessages = (resolvedRoot.threadMessages.filterNot {
                    it.messageId == parsed.messageTimestamp
                } + observedReply),
            )
        }

        val normalizedRoot = toNormalizedMessage(
            snapshot = resolvedRoot.copy(permalink = resolvedRoot.permalink ?: parsed.canonicalUrl.takeIf {
                parsed.isReply.not()
            }),
            relevance = intakePolicy.classifyForPersonalRead(resolvedRoot)?.name,
        )
        // A permalink positively identifies the root, but an empty rendered reply set is not
        // proof that the thread is empty. Preserve an explicit UNKNOWN context in that case.
        val rootMessage = normalizedRoot.copy(
            threadContext = normalizedRoot.threadContext ?: ThreadContext(
                replies = emptyList(),
                completeness = ThreadContextCompleteness.UNKNOWN,
            ),
        )
        val context = requireNotNull(rootMessage.threadContext)

        diagnosticRead(
            traceId = traceId,
            operation = "sphinx_thread_by_permalink",
            outcome = "SUCCEEDED",
            sourceMode = loaded.sourceMode,
            sourceTraceId = loaded.sourceTraceId,
            conversationCount = 1,
            messageCount = context.replies.size + 1,
            durationMillis = elapsedMillis(startedAt),
        )
        return ConnectorResult.Success(
            SlackThreadByPermalinkReadResult(
                rootMessage = rootMessage,
                requestedMessageId = parsed.messageTimestamp,
                requestedMessageIsRoot = !parsed.isReply,
                freshness = loaded.freshness,
            ),
        )
    }

    val supportsLiveUserSearch: Boolean
        get() = (source as? SlackUserDirectorySearchReader)?.supportsUserDirectorySearch == true

    suspend fun searchUserDirectory(query: String, limit: Int = 50): List<SlackUserSearchMatch> {
        require(query.isNotBlank())
        require(limit in 1..100)
        return userDirectoryStore?.search(workspace.id.value, query.trim(), limit).orEmpty()
    }

    override suspend fun resolve(query: DestinationQuery): ConnectorResult<DestinationResolution> {
        val traceId = UUID.randomUUID().toString()
        val startedAt = System.nanoTime()
        val operation = "sphinx_resolve_destination"
        if (query.workspace != workspace) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "WORKSPACE_MISMATCH")
            return invalidQuery("WORKSPACE_MISMATCH")
        }
        val term = query.searchTerm.trim()
        if (term.isEmpty()) {
            diagnosticRead(traceId, operation, "DENIED", reasonCode = "EMPTY_SEARCH_TERM")
            return invalidQuery("EMPTY_SEARCH_TERM")
        }
        // User lookup is backed by the persistent directory and may also use messages
        // captured by a prior targeted-history read in this Sphinx process.
        val loaded = loadSnapshots(query.refresh, traceId)
        val targetedUserSnapshots = if (query.kind == DestinationKind.USER) {
            readAllCachedTargetedHistory()
        } else {
            emptyList()
        }
        if (loaded == null && targetedUserSnapshots.isEmpty() && query.kind != DestinationKind.USER) {
            diagnosticRead(traceId, operation, "FAILED", reasonCode = "SLACK_READ_UNAVAILABLE", durationMillis = elapsedMillis(startedAt))
            return unavailableReadResult()
        }

        val candidates = when (query.kind) {
            DestinationKind.USER -> try {
                resolveUsers(
                    loaded?.snapshots.orEmpty() + targetedUserSnapshots,
                    term,
                    query.refresh,
                    traceId,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val reasonCode = error.message
                    ?.takeIf { it.matches(Regex("^[A-Z0-9_]{1,80}$")) }
                    ?: "LIVE_USER_SEARCH_FAILED"
                diagnosticRead(
                    traceId = traceId,
                    operation = operation,
                    outcome = "FAILED",
                    reasonCode = reasonCode,
                    durationMillis = elapsedMillis(startedAt),
                )
                return ConnectorResult.Failure(
                    ConnectorError.Failed(
                        code = "SLACK_USER_SEARCH_FAILED",
                        detail = "Slack People search failed before recipient identity could be established. See Slack diagnostics for the underlying reason.",
                        retryable = true,
                    ),
                )
            }
            DestinationKind.CHANNEL -> resolveChannels(loaded?.snapshots.orEmpty(), term)
            DestinationKind.GROUP_DIRECT_MESSAGE -> resolveGroupDirectMessages(loaded?.snapshots.orEmpty(), term)
        }
        diagnosticRead(
            traceId = traceId,
            operation = operation,
            outcome = "SUCCEEDED",
            sourceMode = loaded?.sourceMode ?: if (targetedUserSnapshots.isNotEmpty()) "TARGETED_HISTORY" else "USER_DIRECTORY",
            sourceTraceId = loaded?.sourceTraceId ?: targetedUserSnapshots.firstOrNull()?.traceId,
            reasonCode = when {
                loaded == null && targetedUserSnapshots.isNotEmpty() -> "TARGETED_HISTORY_ONLY"
                loaded == null -> "USER_DIRECTORY_ONLY"
                query.refresh -> "REFRESHED"
                else -> "CACHE_HIT"
            },
            conversationCount = candidates.size,
            durationMillis = elapsedMillis(startedAt),
        )
        return ConnectorResult.Success(DestinationResolution(candidates.take(query.limit)))
    }

    /**
     * Sends an opt-in automated message/reply through the already-open Playwright UI.
     * This path is distinct from manual MCP sending: it never uses the desktop Confirm flow,
     * but still enforces the shared allowlist, durable audit, and automation reservation.
     */
    suspend fun sendAutomatedMessage(
        command: SendMessageCommand,
        type: AutomationType,
        trigger: AutomationTriggerContext,
        automationService: AutomationService,
    ): ConnectorResult<SentMessage> {
        if (command.destination.workspace != workspace) {
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "AUTOMATION_WORKSPACE_MISMATCH",
                    detail = "Automated sends are restricted to the connector's configured workspace.",
                    retryable = false,
                ),
            )
        }
        if (command.requestId != trigger.eventId) {
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "AUTOMATION_TRIGGER_MISMATCH",
                    detail = "Automated send request identity must match its trigger event.",
                    retryable = false,
                ),
            )
        }
        if (command.body.isBlank() || command.body.length > MAX_AUTOMATION_BODY_LENGTH) {
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = if (command.body.isBlank()) "AUTOMATION_MESSAGE_EMPTY" else "AUTOMATION_MESSAGE_TOO_LONG",
                    detail = "Automated message body must contain between 1 and $MAX_AUTOMATION_BODY_LENGTH characters.",
                    retryable = false,
                ),
            )
        }
        // Thread replies require their own explicit, default-off adapter capability. Ordinary
        // sends retain the existing composer capability and automation feature gates.
        val uiSender = uiMessageSender?.takeIf { sender ->
            when {
                command.thread != null -> sender.supportsThreadSend
                command.destination is MessagingDestination.GroupDirectMessage -> sender.supportsGroupDirectMessageSend
                else -> sender.supportsManualSend
            }
        } ?: return ConnectorResult.Failure(
            ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES),
        )
        if (outboundAuditRecorder === OutboundAuditRecorder.NoOp ||
            outboundDenialNotifier === OutboundDenialNotifier.NoOp
        ) {
            return ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "OUTBOUND_AUDIT_UNAVAILABLE",
                    detail = "Automated sending requires durable audit and denial notification sinks.",
                    retryable = false,
                ),
            )
        }

        val operationType = when (type) {
            AutomationType.AUTOMATIC_MESSAGE -> OutboundOperationType.AUTOMATIC_MESSAGE
            AutomationType.AUTOMATIC_REPLY -> OutboundOperationType.AUTOMATIC_REPLY
        }
        val automationDecision = automationService.evaluate(type, command.destination, command.body, trigger)
        if (automationDecision is AutomationDecision.Denied) {
            return ConnectorResult.Failure(
                recordAutomationDenial(command, trigger, operationType, automationDecision),
            )
        }
        val allowed = automationDecision as AutomationDecision.Allowed

        val initialPolicyDecision = outboundPolicy.evaluate(command)
        if (initialPolicyDecision is OutboundDecision.Denied) {
            val denial = AutomationDecision.Denied(
                AutomationDenialReason.ALLOWLIST_DENIED,
                initialPolicyDecision.reason.code,
            )
            return ConnectorResult.Failure(
                recordAutomationDenial(command, trigger, operationType, denial),
            )
        }

        val allowedRecord = OutboundAuditRecord.build(
            command = command,
            decision = initialPolicyDecision,
            operationType = operationType,
        ).copy(
            triggerRuleId = trigger.ruleId,
            triggerRuleVersion = trigger.ruleVersion,
        )
        try {
            outboundAuditRecorder.record(allowedRecord)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw OutboundAuditUnavailableException(OutboundOutcome.ALLOWED, error)
        }

        var deniedAtFinalBoundary = false
        val result = uiSender.sendFromActiveConversation(
            command = command,
            authorizeImmediatelyBeforeClick = {
                if (!automationService.isEnabled(type)) {
                    deniedAtFinalBoundary = true
                    recordAutomationDenial(
                        command,
                        trigger,
                        operationType,
                        AutomationDecision.Denied(AutomationDenialReason.AUTOMATION_DISABLED),
                    )
                } else {
                    when (val finalPolicyDecision = outboundPolicy.evaluate(command)) {
                        is OutboundDecision.Allowed -> null
                        is OutboundDecision.Denied -> {
                            deniedAtFinalBoundary = true
                            recordAutomationDenial(
                                command,
                                trigger,
                                operationType,
                                AutomationDecision.Denied(
                                    AutomationDenialReason.ALLOWLIST_DENIED,
                                    finalPolicyDecision.reason.code,
                                ),
                            )
                        }
                    }
                }
            },
            onMessageConfirmed = { sent ->
                try {
                    automationService.recordSend(
                        reservationId = allowed.reservationId,
                        outboundMessageId = sent.message.reference.id.value,
                        outboundAuthorId = sent.message.author.id.value,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // The provider has already sent. Fail the result and never retry; importantly,
                    // this callback runs before the watcher can acquire the browser-profile lock.
                    throw OutboundAuditUnavailableException(OutboundOutcome.SENT, error)
                }
            },
        )

        when (result) {
            is ConnectorResult.Success -> {
                try {
                    outboundAuditRecorder.record(
                        allowedRecord.copy(
                            outcome = OutboundOutcome.SENT,
                            providerMessageId = result.value.message.reference.id.value,
                            providerPermalink = result.value.message.permalink,
                        ),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    throw OutboundAuditUnavailableException(OutboundOutcome.SENT, error)
                }
            }
            is ConnectorResult.Failure -> {
                if (!deniedAtFinalBoundary) {
                    val errorCode = when (val error = result.error) {
                        is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
                        is ConnectorError.ProviderUnavailable -> "PROVIDER_UNAVAILABLE"
                        is ConnectorError.Failed -> error.code.take(128)
                        is ConnectorError.UnsupportedCapability -> "UNSUPPORTED_CAPABILITY"
                        is ConnectorError.OutboundDenied -> "OUTBOUND_DENIED"
                        is ConnectorError.SlackReactionTargetNotConfirmed -> "SLACK_REACTION_TARGET_NOT_CONFIRMED"
                        is ConnectorError.SlackReactionOutcomeUnknown -> "SLACK_REACTION_OUTCOME_UNKNOWN"
                    }
                    try {
                        outboundAuditRecorder.record(
                            allowedRecord.copy(
                                outcome = OutboundOutcome.FAILURE,
                                error = errorCode,
                            ),
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        throw OutboundAuditUnavailableException(OutboundOutcome.FAILURE, error)
                    }
                }
            }
        }
        return result
    }

    private suspend fun recordAutomationDenial(
        command: SendMessageCommand,
        trigger: AutomationTriggerContext,
        operationType: OutboundOperationType,
        denial: AutomationDecision.Denied,
    ): ConnectorError {
        val policyDecision = outboundPolicy.evaluate(command)
        val record = OutboundAuditRecord.build(
            command = command,
            decision = policyDecision,
            operationType = operationType,
        ).copy(
            outcome = OutboundOutcome.DENIED,
            error = "OUTBOUND_DENIED",
            triggerRuleId = trigger.ruleId,
            triggerRuleVersion = trigger.ruleVersion,
            automationDenialReason = denial.reason.code,
        )
        try {
            outboundAuditRecorder.record(record)
        } catch (error: CancellationException) {
            throw error
        } catch (auditError: Exception) {
            // Denial always stands. Still attempt the operator notification, but surface both
            // sink failures rather than reporting a fully handled denial.
            try {
                outboundDenialNotifier.notify(record)
            } catch (notificationError: CancellationException) {
                throw notificationError
            } catch (notificationError: Exception) {
                auditError.addSuppressed(notificationError)
            }
            throw OutboundAuditUnavailableException(OutboundOutcome.DENIED, auditError)
        }
        try {
            outboundDenialNotifier.notify(record)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Keep the send denied and surface the failed operator notification to the caller.
            throw OutboundAuditUnavailableException(OutboundOutcome.DENIED, error)
        }
        return when (policyDecision) {
            is OutboundDecision.Denied -> ConnectorError.OutboundDenied(
                canonicalAddress = policyDecision.canonicalAddress,
                reason = policyDecision.reason.code,
                policyVersion = policyDecision.policyVersion,
            )
            is OutboundDecision.Allowed -> ConnectorError.Failed(
                code = "AUTOMATION_DENIED",
                detail = denial.reason.code,
                retryable = false,
            )
        }
    }

    /** Current shared allowlist decision for one exact resolved destination. */
    fun outboundDecision(command: SendMessageCommand): OutboundDecision = outboundPolicy.evaluate(command)

    /** Offer Desktop approval only for NO_MATCH with a valid, non-empty allowlist. */
    fun canPrepareManualApproval(command: SendMessageCommand): Boolean {
        if (command.destination.workspace != workspace || command.body.isBlank()) return false
        // Preserve the existing top-level proposal behavior even when the live sender is
        // unavailable; approval can still be prepared and will fail closed at confirmation.
        // Thread proposals additionally require the dedicated thread-send capability.
        if (command.thread != null && uiMessageSender?.supportsThreadSend != true) return false
        val decision = outboundPolicy.evaluate(command)
        return decision is OutboundDecision.Denied &&
            decision.reason == DenialReason.NO_MATCH &&
            outboundPolicy.hasValidConfiguredRules()
    }

    /**
     * Called only after Desktop consumes the one-time token bound to this exact destination/body.
     * A valid, non-empty allowlist remains mandatory; only NO_MATCH is overridden for this send.
     */
    suspend fun sendAfterOperatorApproval(command: SendMessageCommand): ConnectorResult<SentMessage> {
        if (!descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES)) {
            return ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))
        }
        if (command.destination.workspace != workspace) {
            return sendFailure("WORKSPACE_MISMATCH", "Operator-approved sends must target the configured Slack workspace.")
        }
        if (command.body.isBlank()) return sendFailure("EMPTY_MESSAGE", "Message body must not be blank.")
        if (command.requestId.isBlank()) return sendFailure("INVALID_REQUEST_ID", "Request ID must not be blank.")
        val sender = uiMessageSender ?: return ConnectorResult.Failure(
            ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES),
        )
        val senderSupportsTarget = when {
            command.thread != null -> sender.supportsThreadSend
            command.destination is MessagingDestination.GroupDirectMessage -> sender.supportsGroupDirectMessageSend
            else -> sender.supportsManualSend
        }
        if (!senderSupportsTarget) {
            return if (command.thread != null) {
                sendFailure("THREAD_SEND_NOT_SUPPORTED", "Verified Slack thread replies are not enabled for this sender.")
            } else {
                ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))
            }
        }
        if (outboundAuditRecorder === OutboundAuditRecorder.NoOp ||
            outboundDenialNotifier === OutboundDenialNotifier.NoOp
        ) {
            return sendFailure("OUTBOUND_AUDIT_UNAVAILABLE", "Operator-approved sending requires durable audit and denial notification sinks.")
        }

        val initialDecision = operatorApprovalDecision(command)
        if (initialDecision is OutboundDecision.Denied) return recordOperatorApprovalDenial(command, initialDecision)
        val initialRecord = OutboundAuditRecord.build(
            command = command,
            decision = initialDecision,
            operationType = OutboundOperationType.MANUAL_OPERATOR_APPROVAL,
        )
        try {
            outboundAuditRecorder.record(initialRecord)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw OutboundAuditUnavailableException(OutboundOutcome.ALLOWED, error)
        }

        // Audit persistence suspends; re-check config before entering the UI send path.
        val currentDecision = operatorApprovalDecision(command)
        if (currentDecision is OutboundDecision.Denied) return recordOperatorApprovalDenial(command, currentDecision)

        val uiCommand = commandForUi(command)
        val result = sender.sendFromActiveConversation(uiCommand) {
            authorizeImmediatelyBeforeClick(uiCommand, operatorApproval = true)
        }
        if (result is ConnectorResult.Failure && result.error is ConnectorError.OutboundDenied) {
            // The final UI-boundary callback already persisted and notified this denial.
            return result
        }

        val outcomeRecord = OutboundAuditRecord.build(
            command = command,
            decision = currentDecision,
            operationType = OutboundOperationType.MANUAL_OPERATOR_APPROVAL,
        )
        val terminalRecord = when (result) {
            is ConnectorResult.Success -> outcomeRecord.copy(
                outcome = OutboundOutcome.SENT,
                providerMessageId = result.value.message.reference.id.value,
                providerPermalink = result.value.message.permalink,
            )
            is ConnectorResult.Failure -> outcomeRecord.copy(
                outcome = OutboundOutcome.FAILURE,
                error = result.error.toSafeSlackAuditCode(),
                errorRetryable = result.error.toSafeSlackAuditRetryable(),
            )
        }
        try {
            outboundAuditRecorder.record(terminalRecord)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw OutboundAuditUnavailableException(
                if (result is ConnectorResult.Success) OutboundOutcome.SENT else OutboundOutcome.FAILURE,
                error,
            )
        }
        return result
    }

    override suspend fun send(command: SendMessageCommand): ConnectorResult<SentMessage> {
        val sender = uiMessageSender
            ?: return ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))
        val capabilityAvailable = when {
            command.thread != null -> sender.supportsThreadSend
            command.destination is MessagingDestination.GroupDirectMessage -> sender.supportsGroupDirectMessageSend
            else -> sender.supportsManualSend
        }
        if (!capabilityAvailable) {
            return if (command.thread != null) {
                sendFailure(
                    "THREAD_SEND_NOT_SUPPORTED",
                    "Verified Slack thread replies are not enabled for this sender.",
                )
            } else {
                ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))
            }
        }

        // CapabilityAwareMessagingConnector owns the shared initial/final authorization and
        // durable ALLOWED/SENT/FAILURE audit lifecycle. This provider boundary only selects the
        // evidence-backed sender path; it must not duplicate those audit records.
        val uiCommand = commandForUi(command)
        return sender.sendFromActiveConversation(uiCommand) {
            authorizeImmediatelyBeforeClick(uiCommand)
        }
    }

    private fun commandForUi(command: SendMessageCommand): SendMessageCommand =
        when (val destination = command.destination) {
            is MessagingDestination.User ->
                if (outboundPolicy.requiresSlackNameRevalidation(destination)) command
                else command.copy(destination = destination.copy(username = null))
            is MessagingDestination.Channel ->
                if (outboundPolicy.requiresSlackNameRevalidation(destination)) command
                else command.copy(destination = destination.copy(channelName = null))
            is MessagingDestination.GroupDirectMessage -> command
        }

    private fun operatorApprovalDecision(command: SendMessageCommand): OutboundDecision =
        when (val decision = outboundPolicy.evaluate(command)) {
            is OutboundDecision.Allowed -> decision
            is OutboundDecision.Denied ->
                if (decision.reason == DenialReason.NO_MATCH && outboundPolicy.hasValidConfiguredRules()) {
                    OutboundDecision.Allowed(decision.canonicalAddress, decision.policyVersion)
                } else decision
        }

    private suspend fun recordOperatorApprovalDenial(
        command: SendMessageCommand,
        decision: OutboundDecision.Denied,
    ): ConnectorResult<SentMessage> {
        val record = OutboundAuditRecord.build(
            command = command,
            decision = decision,
            operationType = OutboundOperationType.MANUAL_OPERATOR_APPROVAL,
        )
        try {
            outboundAuditRecorder.record(record)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            try {
                outboundDenialNotifier.notify(record)
            } catch (notificationError: CancellationException) {
                throw notificationError
            } catch (notificationError: Exception) {
                error.addSuppressed(notificationError)
            }
            throw OutboundAuditUnavailableException(OutboundOutcome.DENIED, error)
        }
        try {
            outboundDenialNotifier.notify(record)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw OutboundAuditUnavailableException(OutboundOutcome.DENIED, error)
        }
        return ConnectorResult.Failure(
            ConnectorError.OutboundDenied(decision.canonicalAddress, decision.reason.code, decision.policyVersion),
        )
    }

    private fun sendFailure(code: String, detail: String): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code = code, detail = detail, retryable = false))

    private fun ConnectorError.toSafeSlackAuditCode(): String = when (this) {
        is ConnectorError.AuthenticationRequired -> "AUTHENTICATION_REQUIRED"
        is ConnectorError.ProviderUnavailable -> "PROVIDER_UNAVAILABLE"
        is ConnectorError.Failed -> code.take(128)
        is ConnectorError.UnsupportedCapability -> "UNSUPPORTED_CAPABILITY"
        is ConnectorError.OutboundDenied -> "OUTBOUND_DENIED"
        is ConnectorError.SlackReactionTargetNotConfirmed -> "SLACK_REACTION_TARGET_NOT_CONFIRMED"
        is ConnectorError.SlackReactionOutcomeUnknown -> "SLACK_REACTION_OUTCOME_UNKNOWN"
    }

    private fun ConnectorError.toSafeSlackAuditRetryable(): Boolean? = when (this) {
        is ConnectorError.ProviderUnavailable -> retryable
        is ConnectorError.Failed -> retryable
        else -> null
    }

    /**
     * Re-check immediately before the send click so a policy reload during UI preparation
     * cannot authorize a stale send. The one-time Desktop approval only overrides NO_MATCH.
     */
    private suspend fun authorizeImmediatelyBeforeClick(
        command: SendMessageCommand,
        operatorApproval: Boolean = false,
    ): ConnectorError? {
        val decision = if (operatorApproval) operatorApprovalDecision(command) else outboundPolicy.evaluate(command)
        return when (decision) {
            is OutboundDecision.Allowed -> null
            is OutboundDecision.Denied -> {
                val operationType = if (operatorApproval) OutboundOperationType.MANUAL_OPERATOR_APPROVAL else OutboundOperationType.MANUAL
                val record = OutboundAuditRecord.build(command, decision, operationType = operationType)
                try {
                    outboundAuditRecorder.record(record)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    return ConnectorError.Failed(
                        code = "OUTBOUND_AUDIT_UNAVAILABLE",
                        detail = "The final outbound authorization could not be durably audited.",
                        retryable = false,
                    )
                }
                try {
                    outboundDenialNotifier.notify(record)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // A failed denial notification never changes the deny decision.
                }
                ConnectorError.OutboundDenied(
                    canonicalAddress = decision.canonicalAddress,
                    reason = decision.reason.code,
                    policyVersion = decision.policyVersion,
                )
            }
        }
    }

    protected override suspend fun resolveProviderReactionAuthorizationDestination(
        command: EmojiReactionCommand,
    ): MessagingDestination? {
        val source = uiEmojiReactionSource
        if (source?.supportsEmojiReactions != true) return null
        return source.resolveReactionAuthorizationDestination(command)
    }

    override suspend fun providerModifyReaction(command: EmojiReactionCommand): ConnectorResult<EmojiReactionResult> =
        providerModifyReaction(command, authorizationDestination = null)

    override suspend fun providerModifyReaction(
        command: EmojiReactionCommand,
        authorizationDestination: MessagingDestination?,
    ): ConnectorResult<EmojiReactionResult> {
        val source = uiEmojiReactionSource
        // The descriptor captures the initial capability; re-check the adapter before every invocation.
        if (source?.supportsEmojiReactions != true) {
            return ConnectorResult.Failure(
                ConnectorError.UnsupportedCapability(ConnectorCapability.MODIFY_EMOJI_REACTIONS),
            )
        }
        return source.modifyReactionFromActiveConversation(
            command = command,
            expectedAuthorizationDestination = authorizationDestination,
        ) { liveAuthorizationDestination ->
            authorizeReactionImmediatelyBeforeClick(
                command = command,
                expectedAuthorizationDestination = authorizationDestination,
                liveAuthorizationDestination = liveAuthorizationDestination,
            )
        }
    }

    /**
     * Re-evaluates the exact conversation authorization at the final provider boundary.
     * Name metadata is accepted only when the source re-resolves the same typed destination
     * after the audit suspension. A rename/peer change cannot inherit the prior approval.
     */
    private suspend fun authorizeReactionImmediatelyBeforeClick(
        command: EmojiReactionCommand,
        expectedAuthorizationDestination: MessagingDestination?,
        liveAuthorizationDestination: MessagingDestination?,
    ): ConnectorError? {
        // Channel canonical IDs are the same C… destination used by message sends.
        // Slack 1:1 DMs intentionally remain denied without the verified peer identity:
        // their send-policy canonical address is U…, not the D… conversation ID. The
        // live destination must therefore be re-evaluated against the same peer ID and,
        // when applicable, the same provider-resolved username.
        val canonicalDecision = outboundPolicy.evaluate(command)
        val liveDecision = if (canonicalDecision is OutboundDecision.Allowed) {
            canonicalDecision
        } else {
            outboundPolicy.evaluate(command, liveAuthorizationDestination)
        }
        val decision = if (
            canonicalDecision !is OutboundDecision.Allowed &&
            liveDecision is OutboundDecision.Allowed &&
            expectedAuthorizationDestination != liveAuthorizationDestination
        ) {
            OutboundDecision.Denied(
                canonicalAddress = liveDecision.canonicalAddress,
                policyVersion = liveDecision.policyVersion,
                reason = DenialReason.TARGET_IDENTITY_CHANGED,
            )
        } else {
            liveDecision
        }
        return when (decision) {
            is OutboundDecision.Allowed -> null
            is OutboundDecision.Denied -> {
                val record = OutboundAuditRecord.build(
                    command = command,
                    decision = decision,
                    operationType = when (command.action) {
                        EmojiReactionAction.ADD -> OutboundOperationType.EMOJI_REACTION_ADD
                        EmojiReactionAction.REMOVE -> OutboundOperationType.EMOJI_REACTION_REMOVE
                    },
                )
                try {
                    outboundAuditRecorder.record(record)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    return ConnectorError.Failed(
                        code = "OUTBOUND_AUDIT_UNAVAILABLE",
                        detail = "The final outbound reaction authorization could not be durably audited.",
                        retryable = false,
                    )
                }
                try {
                    outboundDenialNotifier.notify(record)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // A failed denial notification never changes the deny decision.
                }
                ConnectorError.OutboundDenied(
                    canonicalAddress = decision.canonicalAddress,
                    reason = decision.reason.code,
                    policyVersion = decision.policyVersion,
                )
            }
        }
    }

    private fun unavailableReadResult(): ConnectorResult.Failure {
        val health = healthTracker?.snapshot()
        return if (health?.state?.name == "DEGRADED") {
            ConnectorResult.Failure(
                ConnectorError.Failed(
                    code = "SLACK_READ_DEGRADED",
                    detail = "The latest Slack watcher scan failed. A degraded scan does not establish that the browser session is disconnected.",
                    retryable = true,
                ),
            )
        } else {
            ConnectorResult.Failure(ConnectorError.ProviderUnavailable("SLACK_READ_UNAVAILABLE"))
        }
    }


    private fun diagnosticRead(
        traceId: String,
        operation: String,
        outcome: String,
        sourceMode: String? = null,
        sourceTraceId: String? = null,
        reasonCode: String? = null,
        conversationCount: Int? = null,
        messageCount: Int? = null,
        durationMillis: Long? = null,
    ) {
        runCatching {
            diagnostics.record(
                SlackDiagnosticEvent(
                    occurredAt = clock.instant(),
                    traceId = traceId,
                    component = "SLACK_CONNECTOR",
                    operationName = operation,
                    sourceTraceId = sourceTraceId,
                    stage = "MCP_OPERATION",
                    outcome = outcome,
                    sourceMode = sourceMode,
                    workspaceId = workspace.id.value,
                    reasonCode = reasonCode,
                    durationMillis = durationMillis,
                    conversationCount = conversationCount,
                    messageCount = messageCount,
                ),
            )
        }
    }

    private fun elapsedMillis(startedAtNanos: Long): Long =
        ((System.nanoTime() - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L

    private suspend fun loadSnapshots(refresh: Boolean, traceId: String): SnapshotRead? {
        return try {
            cacheMutex.withLock {
                if (refresh) {
                    val observation = source.readSnapshotObservationNow(traceId)
                    val scanned = observation?.snapshots ?: source.readSnapshotsNow(traceId)
                    cachedObservation = observation
                    val grouped = scanned.groupBy { snapshotCacheKey(it.conversationId, it.messageTs) }
                    cachedAmbiguousSnapshotKeys = grouped.mapNotNull { (key, observations) ->
                        val identities = observations.map {
                            SnapshotIdentity(
                                threadRootTs = it.threadRootTs,
                                senderId = it.senderId,
                                sentAt = it.sentAt,
                                text = it.text,
                            )
                        }.distinct()
                        key.takeIf { identities.size > 1 }
                    }.toSet()
                    cachedSnapshots = grouped.values.map { observations -> observations.first() }
                    cachedSourceMode = scanned.firstOrNull()?.sourceMode ?: source.sourceMode
                    cachedSourceTraceId = scanned.firstOrNull()?.traceId ?: traceId
                    cacheRefreshedAt = clock.instant()
                }
                val snapshots = cachedSnapshots ?: return@withLock null
                val health = healthTracker?.snapshot()
                val lastSuccess = health?.lastSuccessfulScanAt ?: cacheRefreshedAt
                val refreshedAt = cacheRefreshedAt
                val age = refreshedAt?.let { Duration.between(it, clock.instant()).toMillis() }
                val stale = age == null || age > maxFreshnessAgeMillis ||
                    health?.state?.name in setOf("DEGRADED", "STOPPED", "NOT_CONFIGURED")
                SnapshotRead(
                    snapshots = snapshots,
                    ambiguousSnapshotKeys = cachedAmbiguousSnapshotKeys,
                    observation = cachedObservation,
                    sourceMode = cachedSourceMode,
                    sourceTraceId = cachedSourceTraceId,
                    freshness = MessageReadFreshness(
                        sourceState = health?.state?.name ?: "CONNECTED",
                        lastSuccessfulScanAt = lastSuccess,
                        refreshedAt = refreshedAt,
                        stale = stale,
                    ),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun cacheTargetedHistory(
        conversationId: String,
        snapshots: List<SlackMessageSnapshot>,
        reachedConversationStart: Boolean,
        metadata: Map<String, String>,
    ): List<SlackMessageSnapshot> = cacheMutex.withLock {
        val merged = linkedMapOf<String, SlackMessageSnapshot>()
        if (!reachedConversationStart) {
            targetedHistoryCache[conversationId].orEmpty().forEach { snapshot ->
                merged[snapshot.messageTs] = snapshot
            }
        }
        snapshots.forEach { snapshot -> merged[snapshot.messageTs] = snapshot }
        val ordered = merged.values.sortedBy { it.sentAt }
        targetedHistoryCache.remove(conversationId)
        targetedHistoryCache[conversationId] = ordered
        targetedHistoryMetadataCache.remove(conversationId)
        targetedHistoryMetadataCache[conversationId] = metadata
        // Bound memory independently of the watcher's own snapshot cache.
        while (targetedHistoryCache.size > 16) {
            val evictedConversationId = targetedHistoryCache.keys.first()
            targetedHistoryCache.remove(evictedConversationId)
            targetedHistoryMetadataCache.remove(evictedConversationId)
        }
        ordered
    }

    private suspend fun readCachedTargetedHistory(
        conversationId: String,
    ): Pair<List<SlackMessageSnapshot>, Map<String, String>>? = cacheMutex.withLock {
        val snapshots = targetedHistoryCache[conversationId] ?: return@withLock null
        val metadata = targetedHistoryMetadataCache[conversationId].orEmpty()
        snapshots to metadata
    }

    private suspend fun readAllCachedTargetedHistory(): List<SlackMessageSnapshot> =
        cacheMutex.withLock {
            targetedHistoryCache.values.flatMap { snapshots -> snapshots.takeLast(2_000) }
        }

    private suspend fun resolveUsers(
        snapshots: List<SlackMessageSnapshot>,
        term: String,
        refresh: Boolean,
        traceId: String,
    ): List<MessagingDestination> {
        val store = userDirectoryStore
        if (store == null) {
            val now = clock.instant()
            val liveEntries = if (refresh) {
                val liveSearch = source as? SlackUserDirectorySearchReader
                if (liveSearch?.supportsUserDirectorySearch == true) {
                    try {
                        liveSearch.searchUsersNow(term, traceId)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        val reasonCode = error.message?.takeIf { it.matches(Regex("^[A-Z0-9_]{1,80}$")) }
                            ?: "LIVE_USER_SEARCH_FAILED"
                        diagnosticRead(
                            traceId = traceId,
                            operation = "sphinx_search_users",
                            outcome = "FAILED",
                            reasonCode = reasonCode,
                        )
                        throw IllegalStateException(reasonCode, error)
                    }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }
            val users = buildList {
                add(operator)
                snapshots.forEach { snapshot ->
                    add(UserReference(workspace, UserId(snapshot.senderId), snapshot.senderDisplayName, snapshot.senderUsername))
                    snapshot.mentionedUserIds.forEach { id -> add(UserReference(workspace, UserId(id))) }
                }
                liveEntries.forEach { entry ->
                    add(UserReference(
                        workspace,
                        UserId(entry.userId),
                        entry.displayName ?: entry.realName,
                        entry.username,
                    ))
                }
            }.groupBy { it.id }.values.map { references ->
                references.firstOrNull { !it.username.isNullOrBlank() }
                    ?: references.firstOrNull { !it.displayName.isNullOrBlank() }
                    ?: references.first()
            }
            val exactId = users.filter { it.id.value == term }
            val exactName = users.filter {
                it.displayName?.equals(term, ignoreCase = true) == true ||
                    it.username?.equals(term, ignoreCase = true) == true
            }
            val matched = when {
                exactId.isNotEmpty() -> exactId
                exactName.isNotEmpty() -> exactName
                else -> users.filter {
                    it.displayName?.contains(term, ignoreCase = true) == true ||
                        it.username?.contains(term, ignoreCase = true) == true
                }
            }
            if (liveEntries.isNotEmpty()) {
                // A filtered People page may match the username while rendering a
                // different display name; trust the captured People rows for this refresh.
                return toUserDestinations(liveEntries.map { entry ->
                    UserReference(
                        workspace = workspace,
                        id = UserId(entry.userId),
                        displayName = entry.displayName ?: entry.realName,
                        username = entry.username,
                    )
                })
            }
            return toUserDestinations(matched)
        }

        val now = clock.instant()
        val observed = buildList {
            add(SlackUserDirectoryEntry(
                workspaceId = workspace.id.value,
                userId = operator.id.value,
                firstSeenAt = now,
                lastSeenAt = now,
                updatedAt = now,
            ))
            snapshots.forEach { snapshot ->
                add(SlackUserDirectoryEntry(
                    workspaceId = workspace.id.value,
                    userId = snapshot.senderId,
                    displayName = snapshot.senderDisplayName.takeIf(String::isNotBlank),
                    username = snapshot.senderUsername?.takeIf(String::isNotBlank),
                    firstSeenAt = snapshot.collectedAt,
                    lastSeenAt = snapshot.collectedAt,
                    updatedAt = now,
                ))
                snapshot.mentionedUserIds.forEach { id ->
                    add(SlackUserDirectoryEntry(
                        workspaceId = workspace.id.value,
                        userId = id,
                        firstSeenAt = snapshot.collectedAt,
                        lastSeenAt = snapshot.collectedAt,
                        updatedAt = now,
                    ))
                }
            }
        }
        store.upsert(observed)
        val liveSearch = source as? SlackUserDirectorySearchReader
        val liveEntries = if (refresh && liveSearch?.supportsUserDirectorySearch == true) {
            try {
                liveSearch.searchUsersNow(term, traceId).also { entries -> store.upsert(entries) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val reasonCode = error.message?.takeIf { it.matches(Regex("^[A-Z0-9_]{1,80}$")) }
                    ?: "LIVE_USER_SEARCH_FAILED"
                diagnosticRead(
                    traceId = traceId,
                    operation = "sphinx_search_users",
                    outcome = "FAILED",
                    reasonCode = reasonCode,
                )
                throw IllegalStateException(reasonCode, error)
            }
        } else {
            emptyList()
        }
        // The freshly filtered People result set is authoritative for this refresh.
        // Do not re-filter it by a potentially different display name in the local index:
        // Slack may match the username while rendering a different display name.
        if (liveEntries.isNotEmpty()) {
            return toUserDestinations(liveEntries.map { entry ->
                UserReference(
                    workspace = workspace,
                    id = UserId(entry.userId),
                    displayName = entry.displayName ?: entry.realName,
                    username = entry.username,
                )
            })
        }
        val matches = store.search(workspace.id.value, term, 100)
        return toUserDestinations(matches.map { match ->
            UserReference(
                workspace = workspace,
                id = UserId(match.user.userId),
                displayName = match.user.displayName ?: match.user.realName,
                username = match.user.username,
            )
        })
    }

    private fun toUserDestinations(users: List<UserReference>): List<MessagingDestination> =
        users.distinctBy { it.id }.sortedWith(
            compareBy<UserReference> { it.displayName.orEmpty().lowercase() }.thenBy { it.id.value },
        ).map { reference ->
            val candidate = MessagingDestination.User(workspace, reference.id, reference.displayName, reference.username)
            if (outboundPolicy.requiresSlackNameRevalidation(candidate)) candidate
            else candidate.copy(username = null)
        }

    private fun resolveChannels(snapshots: List<SlackMessageSnapshot>, term: String): List<MessagingDestination> {
        val channels = snapshots.asSequence()
            .filter {
                it.conversationKind == ConversationKind.PUBLIC_CHANNEL ||
                    it.conversationKind == ConversationKind.PRIVATE_CHANNEL
            }
            .distinctBy { it.conversationId }
            .toList()
        val exactId = channels.filter { it.conversationId == term }
        val matched = if (exactId.isNotEmpty()) exactId else {
            val exactName = channels.filter { it.conversationName.equals(term, ignoreCase = true) }
            if (exactName.isNotEmpty()) exactName else channels.filter {
                it.conversationName.contains(term, ignoreCase = true)
            }
        }
        return matched.sortedWith(compareBy<SlackMessageSnapshot> { it.conversationName.lowercase() }.thenBy { it.conversationId })
            .map {
                val candidate = MessagingDestination.Channel(
                    workspace = workspace,
                    conversationId = ConversationId(it.conversationId),
                    displayName = it.conversationName,
                    channelName = it.conversationName.trim().removePrefix("#").trim(),
                )
                if (outboundPolicy.requiresSlackNameRevalidation(candidate)) candidate
                else candidate.copy(channelName = null)
            }
    }

    private fun resolveGroupDirectMessages(
        snapshots: List<SlackMessageSnapshot>,
        term: String,
    ): List<MessagingDestination> {
        val groups = snapshots.asSequence()
            .filter { it.conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE }
            .distinctBy { it.conversationId }
            .toList()
        val exactId = groups.filter { it.conversationId == term }
        val matched = if (exactId.isNotEmpty()) exactId else {
            val exactName = groups.filter { it.conversationName.equals(term, ignoreCase = true) }
            if (exactName.isNotEmpty()) exactName else groups.filter {
                it.conversationName.contains(term, ignoreCase = true)
            }
        }
        return matched
            .sortedWith(compareBy<SlackMessageSnapshot> { it.conversationName.lowercase() }.thenBy { it.conversationId })
            .map { snapshot ->
                MessagingDestination.GroupDirectMessage(
                    workspace = workspace,
                    conversationId = ConversationId(snapshot.conversationId),
                    displayName = snapshot.conversationName,
                    // Message history is not proof of the complete group membership.
                    // Keep the participant set unknown until the live group header is captured.
                    participants = null,
                )
            }
    }

    private fun toNormalizedMessage(
        snapshot: SlackMessageSnapshot,
        relevance: String?,
    ): NormalizedMessage {
        val conversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId(snapshot.conversationId),
            kind = snapshot.conversationKind,
            displayName = snapshot.conversationName,
            permalink = safeHttpsUrl(snapshot.permalink),
            isStarred = snapshot.conversationIsStarred,
            sectionId = snapshot.conversationSectionId,
        )
        val author = UserReference(
            workspace = workspace,
            id = UserId(snapshot.senderId),
            displayName = snapshot.senderDisplayName,
            username = snapshot.senderUsername,
        )
        val mentions = buildList {
            snapshot.mentionedUserIds.sorted().forEach { id ->
                add(MentionTarget(MentionKind.USER, user = UserReference(workspace, UserId(id))))
            }
            if (snapshot.hasHereMention) add(MentionTarget(MentionKind.HERE, rawToken = "@here"))
        }
        val attachments = snapshot.attachments.map { attachment ->
            AttachmentMetadata(
                id = attachment.id?.let(::AttachmentId),
                fileName = attachment.name,
                permalink = safeHttpsUrl(attachment.url),
            )
        }
        val rootId = snapshot.threadRootTs
            ?: snapshot.messageTs.takeIf { snapshot.threadMessages.isNotEmpty() || snapshot.threadContextText != null }
        val threadInspectionUnavailable = snapshot.threadRootTs != null &&
            snapshot.threadMessages.isEmpty() && snapshot.threadContextText.isNullOrBlank()
        val threadContext = if (rootId != null && !threadInspectionUnavailable) {
            ThreadContext(
                // Current DOM scans expose rendered replies but provide no positive terminal
                // evidence for virtualized or paginated thread content.
                completeness = ThreadContextCompleteness.UNKNOWN,
                replies = snapshot.threadMessages
                    .filterNot { it.messageId == snapshot.messageTs && it.senderId != null }
                    .sortedBy { parseSlackInstant(it.sentAt) ?: Instant.MIN }
                    .map { reply ->
                        ThreadMessageContext(
                            messageId = reply.messageId?.let(::MessageId),
                            author = reply.senderId?.let { id ->
                                UserReference(
                                    workspace = workspace,
                                    id = UserId(id),
                                    displayName = reply.senderName,
                                )
                            },
                            sentAt = parseSlackInstant(reply.sentAt),
                            body = reply.text,
                            permalink = safeHttpsUrl(reply.permalink),
                            mentions = buildList {
                                reply.mentionedUserIds.sorted().forEach { id ->
                                    add(MentionTarget(MentionKind.USER, user = UserReference(workspace, UserId(id))))
                                }
                                if (reply.hasHereMention) add(MentionTarget(MentionKind.HERE, rawToken = "@here"))
                            },
                        )
                    },
            )
        } else {
            null
        }
        return NormalizedMessage(
            reference = MessageReference(
                conversation = conversation,
                id = MessageId(snapshot.messageTs),
                threadRootMessageId = snapshot.threadRootTs?.let(::MessageId),
            ),
            author = author,
            sentAt = snapshot.sentAt,
            body = snapshot.text,
            thread = rootId?.let {
                ThreadReference(MessageReference(conversation, MessageId(it)))
            },
            permalink = safeHttpsUrl(snapshot.permalink),
            mentions = mentions,
            attachments = attachments,
            readState = MessageReadState.UNKNOWN,
            collectedAt = snapshot.collectedAt,
            operatorRelevance = relevance,
            threadContext = threadContext,
            mutationStateAvailable = null,
            conversationReadState = when (snapshot.conversationReadState) {
                SlackConversationReadState.READ -> MessageReadState.READ
                SlackConversationReadState.UNREAD -> MessageReadState.UNREAD
                SlackConversationReadState.UNKNOWN -> MessageReadState.UNKNOWN
            },
        )
    }

    private fun page(
        messages: List<NormalizedMessage>,
        limit: Int,
        cursor: String?,
        direction: PageDirection,
        scope: String,
        freshness: MessageReadFreshness,
    ): ConnectorResult<MessagePage> {
        val anchor = cursor?.let {
            runCatching { decodeCursor(it) }.getOrNull()
                ?: return invalidQuery("INVALID_CURSOR")
        }
        if (anchor != null && (anchor.scope != scope || anchor.direction != direction.name)) {
            return invalidQuery("CURSOR_SCOPE_MISMATCH")
        }
        val ordering = if (direction == PageDirection.OLDER) newestFirst else oldestFirst
        val sorted = messages.sortedWith(ordering)
        val afterCursor = if (anchor == null) sorted else {
            sorted.filter { ordering.compare(it, anchor.toMessage()) > 0 }
        }
        val page = afterCursor.take(limit)
        val next = if (afterCursor.size > limit && page.isNotEmpty()) {
            encodeCursor(page.last(), direction, scope)
        } else {
            null
        }
        return ConnectorResult.Success(
            MessagePage(
                messages = page,
                nextCursor = next,
                freshness = freshness,
            ),
        )
    }

    private fun encodeCursor(message: NormalizedMessage, direction: PageDirection, scope: String): String {
        val payload = buildJsonObject {
            put("version", 1)
            put("sentAt", message.sentAt.toString())
            put("messageId", message.reference.id.value)
            put("conversationId", message.reference.conversation.id.value)
            put("direction", direction.name)
            put("scope", scope)
        }.toString()
        return "v1." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    private fun decodeCursor(value: String): Cursor {
        require(value.startsWith("v1.")) { "Unsupported cursor version" }
        val decoded = Base64.getUrlDecoder().decode(value.removePrefix("v1."))
            .toString(StandardCharsets.UTF_8)
        val json = Json.parseToJsonElement(decoded).jsonObject
        require(json["version"]?.jsonPrimitive?.content == "1") { "Unsupported cursor version" }
        return Cursor(
            sentAt = Instant.parse(json.getValue("sentAt").jsonPrimitive.content),
            messageId = json.getValue("messageId").jsonPrimitive.content,
            conversationId = json.getValue("conversationId").jsonPrimitive.content,
            direction = json.getValue("direction").jsonPrimitive.content,
            scope = json.getValue("scope").jsonPrimitive.content,
        )
    }

    private fun recentCursorScope(query: RecentMessagesQuery): String = listOf(
        "recent",
        query.workspace.id.value,
        query.providerFilter?.value.orEmpty(),
        query.since?.toString().orEmpty(),
        query.conversationIdFilter?.value.orEmpty(),
        query.conversationKindFilter?.name.orEmpty(),
        operator.id.value,
    ).joinToString("|")

    private fun parseSlackInstant(value: String?): Instant? {
        if (value.isNullOrBlank()) return null
        return runCatching { Instant.parse(value) }.getOrNull()
            ?: runCatching {
                val seconds = value.toBigDecimal()
                val wholeSeconds = seconds.toLong()
                val nanos = seconds.subtract(wholeSeconds.toBigDecimal())
                    .movePointRight(9)
                    .toLong()
                Instant.ofEpochSecond(wholeSeconds, nanos)
            }.getOrNull()
    }

    private fun invalidQuery(code: String): ConnectorResult.Failure =
        ConnectorResult.Failure(ConnectorError.Failed(code, code, retryable = false))

    private fun snapshotCacheKey(conversationId: String, messageTs: String): String =
        "$conversationId\u0000$messageTs"

    private data class SnapshotIdentity(
        val threadRootTs: String?,
        val senderId: String,
        val sentAt: Instant,
        val text: String,
    )

    private data class SnapshotRead(
        val snapshots: List<SlackMessageSnapshot>,
        val ambiguousSnapshotKeys: Set<String>,
        val observation: SlackSnapshotObservation?,
        val sourceMode: String,
        val sourceTraceId: String?,
        val freshness: MessageReadFreshness,
    )

    private data class Cursor(
        val sentAt: Instant,
        val messageId: String,
        val conversationId: String,
        val direction: String,
        val scope: String,
    ) {
        fun toMessage(): NormalizedMessage {
            val cursorWorkspace = WorkspaceReference(
                ProviderReference(ProviderId("slack"), "Slack"),
                WorkspaceId("cursor"),
            )
            val conversation = ScopedConversationReference(
                workspace = cursorWorkspace,
                id = ConversationId(conversationId),
                kind = ConversationKind.PUBLIC_CHANNEL,
            )
            return NormalizedMessage(
                reference = MessageReference(conversation, MessageId(messageId)),
                author = UserReference(cursorWorkspace, UserId("cursor")),
                sentAt = sentAt,
                body = "",
            )
        }
    }

    private companion object {
        const val MAX_AUTOMATION_BODY_LENGTH = 4_000

        val newestFirst = compareByDescending<NormalizedMessage> { it.sentAt }
            .thenByDescending { it.reference.id.value }
            .thenByDescending { it.reference.conversation.id.value }
        val oldestFirst = compareBy<NormalizedMessage> { it.sentAt }
            .thenBy { it.reference.id.value }
            .thenBy { it.reference.conversation.id.value }

        fun createDescriptor(): ConnectorDescriptor {
            val provider = ProviderReference(ProviderId("slack"), "Slack")
            // Deliberately advertise the entire domain capability catalogue. Some providers or
            // workspaces may not implement every operation yet; those operations must fail
            // explicitly at invocation time instead of being omitted from tools/list.
            val capabilities = ConnectorCapability.entries.toSet()
            return ConnectorDescriptor(provider, ConnectorCapabilities(capabilities))
        }

        fun providerWorkspace(
            descriptor: ConnectorDescriptor,
            workspaceName: String,
            workspaceUrl: String,
        ): WorkspaceReference {
            val uri = URI(workspaceUrl)
            require(uri.scheme.equals("https", ignoreCase = true)) { "Slack workspace URL must use HTTPS" }
            val segments = uri.path.split('/').filter(String::isNotBlank)
            val clientIndex = segments.indexOf("client")
            val workspaceId = if (clientIndex >= 0) {
                segments.getOrNull(clientIndex + 1)
            } else {
                segments.firstOrNull()
            }?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("Slack workspace URL must contain a workspace ID")
            return WorkspaceReference(
                provider = descriptor.provider,
                id = WorkspaceId(workspaceId),
                displayName = workspaceName,
            )
        }

        fun safeHttpsUrl(value: String?): String? {
            if (value.isNullOrBlank()) return null
            return runCatching {
                val uri = URI(value)
                if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null) {
                    null
                } else {
                    URI("https", null, uri.host, uri.port, uri.path, null, null).toASCIIString()
                }
            }.getOrNull()
        }
    }
}
