package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.IntakeEventLogger
import dev.mariusz.sphinx.application.IntakeLogRecord
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackEventTaskProcessor
import dev.mariusz.sphinx.application.SlackIntakeOutcome
import dev.mariusz.sphinx.application.SlackIntakeResult
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackConfig
import dev.mariusz.sphinx.connectors.slack.PlaywrightSlackMessageSource
import dev.mariusz.sphinx.connectors.slack.SlackDomSelectors
import dev.mariusz.sphinx.connectors.slack.SlackIntakeService
import dev.mariusz.sphinx.connectors.slack.SlackIntakeSettings
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteInboxRepository
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SlackObservationIntakeIsolationTest {
    @Test
    fun `refreshed and cached connector reads do not dispatch intake or advance the watcher cursor`() = kotlinx.coroutines.runBlocking {
        val temporaryDirectory = Files.createTempDirectory("sphinx-refreshed-observation-no-intake")
        val fixtureMarkup = requireNotNull(
            javaClass.getResourceAsStream("/slack/observation-workspace.html"),
        ).bufferedReader().use { it.readText() }
        val unreadRowAttributes = fixtureMarkup
            .substringAfter("""data-channel-id="D-MOCK-DM"""")
            .substringBefore(">")
        check(unreadRowAttributes.contains("""data-unread="true"""")) {
            "The fixture must mark the DM as unread"
        }
        check(!unreadRowAttributes.contains("href=")) {
            "The unread DM must take the guarded click path in the mock source"
        }
        val readGroupRowAttributes = fixtureMarkup
            .substringAfter("""data-channel-id="G-MOCK-GROUP"""")
            .substringBefore(">")
        check(readGroupRowAttributes.contains("""data-unread="false"""")) {
            "The group conversation must be independently known READ"
        }
        check(!readGroupRowAttributes.contains("href=")) {
            "The known-read group must exercise the same guarded mock navigation path"
        }
        val unknownRowAttributes = fixtureMarkup
            .substringAfter("""data-channel-id="D-MOCK-UNKNOWN"""")
            .substringBefore(">")
        check(!unknownRowAttributes.contains("href=")) {
            "The UNKNOWN conversation must exercise the guarded no-href path"
        }
        check(!unknownRowAttributes.contains("data-unread=")) {
            "The UNKNOWN conversation must not carry a fabricated read-state value"
        }
        check(fixtureMarkup.contains("""link.dataset.opened = "true"""")) {
            "The fixture must make accidental navigation observable"
        }
        check(fixtureMarkup.contains("""window.location.hash = "/client/TMOCK123456/" + link.dataset.channelId""")) {
            "The fixture must expose a mark-read-on-open side effect if the unread row is clicked"
        }
        val fixture = temporaryDirectory.resolve("observation-workspace.html")
        Files.writeString(fixture, fixtureMarkup)

        val cursorFile = temporaryDirectory.resolve("watcher-cursor.json")
        val cursorBaseline = """{"C-MOCK-CHANNEL":["seeded-known-message"]}"""
        Files.writeString(cursorFile, cursorBaseline)

        var scanStarts = 0
        val cursorPersistedResults = mutableListOf<Boolean>()
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        val diagnosticLogger = SlackDiagnosticLogger { diagnosticEvents += it }
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://mock.invalid/client/TMOCK123456",
                currentUserId = "U-MARIUSZ",
                profileDirectory = temporaryDirectory.resolve("browser-profile"),
                cursorFile = cursorFile,
                selectors = fixtureSelectors(),
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                pollIntervalMillis = 60_000,
                headless = true,
            ),
            onScanStarted = { scanStarts++ },
            onScanSucceeded = { cursorPersistedResults += it },
            diagnostics = diagnosticLogger,
        )
        val connectorClock = MutableClock(Instant.parse("2026-11-26T07:00:00Z"))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://mock.invalid/client/TMOCK123456",
            currentUserId = "U-MARIUSZ",
            // This test covers read/intake isolation only; keep outbound sending explicitly off
            // so the connector does not require the separate outbound audit sinks.
            sendMessagesEnabled = false,
            threadContextSupported = false,
            maxFreshnessAgeMillis = 1_000,
            clock = connectorClock,
            diagnostics = diagnosticLogger,
            outboundAuditRecorder = OutboundAuditRecorder { },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )

        val inbox = SqliteInboxRepository(temporaryDirectory.resolve("inbox.db"))
        val processorCalls = AtomicInteger()
        val intakeLog = mutableListOf<IntakeLogRecord>()
        val intakeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val intakeService = SlackIntakeService(
            settings = SlackIntakeSettings(currentUserId = "U-MARIUSZ"),
            inboxRepository = inbox,
            taskProcessor = SlackEventTaskProcessor {
                processorCalls.incrementAndGet()
                SlackIntakeResult(SlackIntakeOutcome.TASK_CREATED)
            },
            eventLogger = IntakeEventLogger { intakeLog += it },
            workspaceReference = connector.workspaceReference,
            scope = intakeScope,
            diagnostics = diagnosticLogger,
        )

        try {
            assertTrue(inbox.getInboxItems().isEmpty(), "The durable Inbox starts empty")

            val recentPage = assertIs<ConnectorResult.Success<MessagePage>>(
                connector.getRecentMessages(
                    RecentMessagesQuery(
                        workspace = connector.workspaceReference,
                        refresh = true,
                        page = MessagePageRequest(limit = 100),
                    ),
                ),
            ).value
            assertTrue(recentPage.messages.isNotEmpty(), "The refreshed read returns the expected addressed messages")
            assertFalse(recentPage.freshness?.stale ?: true)
            assertFalse(
                recentPage.messages.any { it.reference.conversation.id.value == "D-MOCK-DM" },
                "The known-unread DM must not be opened or included in the observation",
            )
            assertTrue(
                recentPage.messages.any { it.reference.conversation.id.value == "C-MOCK-CHANNEL" },
                "A known-read conversation remains observable",
            )
            assertTrue(
                recentPage.messages.any { it.reference.conversation.id.value == "G-MOCK-GROUP" },
                "The known-read group DM proves the guarded mock navigation path is reachable",
            )
            assertFalse(
                recentPage.messages.any { it.reference.conversation.id.value == "D-MOCK-UNKNOWN" },
                "A conversation with no independent read-state evidence must remain unopened",
            )

            val channel = ScopedConversationReference(
                workspace = connector.workspaceReference,
                id = ConversationId("C-MOCK-CHANNEL"),
                kind = ConversationKind.PUBLIC_CHANNEL,
            )
            val historyPage = assertIs<ConnectorResult.Success<MessagePage>>(
                connector.getConversationHistory(
                    ConversationHistoryQuery(
                        conversation = channel,
                        page = MessagePageRequest(limit = 100),
                        refresh = false,
                        includeThreadContext = false,
                    ),
                ),
            ).value
            assertTrue(historyPage.messages.isNotEmpty(), "Cached conversation history returns fixture messages")
            val firstRefreshTimestamp = requireNotNull(historyPage.freshness?.refreshedAt)

            // The recent-message refresh uses Playwright once; conversation history reads
            // the populated watcher snapshot because the mock profile has no targeted-history
            // scroll selectors. Both paths remain on the observation-only side of intake.
            assertEquals(1, scanStarts)
            assertEquals(listOf(false), cursorPersistedResults)
            assertEquals(cursorBaseline, Files.readString(cursorFile), "Observation must not read-modify-write the watcher cursor")
            assertTrue(inbox.getInboxItems().isEmpty(), "Observation must not persist Inbox rows")
            assertEquals(0, processorCalls.get(), "Observation must not dispatch Manul/Todo work")
            assertTrue(intakeLog.isEmpty(), "Observation must not append intake events")
            assertTrue(diagnosticEvents.isNotEmpty(), "Observation emits source diagnostics")
            assertFalse(
                diagnosticEvents.any { it.component == "SLACK_INTAKE" },
                "Connector observation must not emit intake or task-processor events",
            )
            assertTrue(
                diagnosticEvents.any {
                    it.component == "SLACK_CONNECTOR" &&
                        it.operationName == "sphinx_recent_messages" &&
                        it.outcome == "SUCCEEDED"
                },
            )
            assertTrue(
                diagnosticEvents.any {
                    it.component == "SLACK_CONNECTOR" &&
                        it.operationName == "sphinx_conversation_history" &&
                        it.outcome == "SUCCEEDED"
                },
            )
            val observationTraceIds = diagnosticEvents
                .filter { it.component == "SLACK_PLAYWRIGHT" && it.stage == "OBSERVATION_SCAN_STARTED" }
                .map { it.traceId }
                .toSet()
            val connectorRefreshTraceIds = diagnosticEvents
                .filter {
                    it.component == "SLACK_CONNECTOR" &&
                        it.outcome == "SUCCEEDED" &&
                        it.reasonCode == "REFRESHED"
                }
                .map { it.traceId }
                .toSet()
            assertEquals(1, observationTraceIds.size)
            assertEquals(observationTraceIds, connectorRefreshTraceIds)
            assertEquals(
                setOf("REFRESHED", "CACHE_HIT"),
                diagnosticEvents.filter { it.component == "SLACK_CONNECTOR" }.mapNotNull { it.reasonCode }.toSet(),
            )
            assertTrue(
                diagnosticEvents.any {
                    it.component == "SLACK_PLAYWRIGHT" &&
                        it.stage == "CONVERSATION_NAVIGATION" &&
                        it.reasonCode == "READ_STATE_UNREAD_OR_BADGE"
                },
                "The unread row must have an explicit diagnostic skip reason",
            )
            assertTrue(
                diagnosticEvents.any {
                    it.component == "SLACK_PLAYWRIGHT" &&
                        it.stage == "CONVERSATION_NAVIGATION" &&
                        it.conversationId == "D-MOCK-UNKNOWN" &&
                        it.reasonCode == "READ_STATE_UNKNOWN"
                },
                "The UNKNOWN row must have a distinct diagnostic skip reason",
            )
            assertFalse(
                diagnosticEvents.toString().contains("Please review the release note"),
                "Diagnostic events must not contain Slack message text",
            )

            // Cached reads must not rescan the browser; freshness must age from the
            // original observation rather than being refreshed by refresh=false.
            connectorClock.current = connectorClock.current.plusSeconds(2)
            val cachedRecent = assertIs<ConnectorResult.Success<MessagePage>>(
                connector.getRecentMessages(
                    RecentMessagesQuery(
                        workspace = connector.workspaceReference,
                        refresh = false,
                        page = MessagePageRequest(limit = 100),
                    ),
                ),
            ).value
            val cachedHistory = assertIs<ConnectorResult.Success<MessagePage>>(
                connector.getConversationHistory(
                    ConversationHistoryQuery(
                    conversation = channel,
                    refresh = false,
                    includeThreadContext = false,
                ),
                ),
            ).value
            assertTrue(cachedRecent.freshness?.stale == true)
            assertTrue(cachedHistory.freshness?.stale == true)
            assertEquals(firstRefreshTimestamp, cachedRecent.freshness?.refreshedAt)
            assertEquals(firstRefreshTimestamp, cachedHistory.freshness?.refreshedAt)
            assertEquals(1, scanStarts, "refresh=false must not invoke Playwright again")
            assertEquals(listOf(false), cursorPersistedResults)
            assertEquals(cursorBaseline, Files.readString(cursorFile))
            val cachedOperationTraceIds = diagnosticEvents
                .filter { it.component == "SLACK_CONNECTOR" && it.outcome == "SUCCEEDED" }
                .map { it.traceId }
                .toSet() - observationTraceIds
            assertEquals(3, cachedOperationTraceIds.size, "Cached reads receive their own operation trace without rescanning")
            assertTrue(
                diagnosticEvents.filter { it.component == "SLACK_CONNECTOR" && it.traceId in cachedOperationTraceIds }
                    .all { it.reasonCode == "CACHE_HIT" },
            )
            assertTrue(
                diagnosticEvents.filter { it.component == "SLACK_CONNECTOR" && it.traceId in cachedOperationTraceIds }
                    .all { !it.sourceTraceId.isNullOrBlank() },
                "A cache-hit trace must point to the source scan that populated the cache",
            )
            assertTrue(
                diagnosticEvents.none { it.component == "SLACK_PLAYWRIGHT" && it.traceId in cachedOperationTraceIds },
                "Cached MCP reads must not create a Playwright scan trace",
            )
            assertTrue(inbox.getInboxItems().isEmpty())
            assertEquals(0, processorCalls.get())
            assertTrue(intakeLog.isEmpty())

            // Positive control: only the explicit watcher path enters SlackIntakeService.
            // It advances the cursor, stores eligible fixture messages, and invokes the
            // Manul/Todo task processor. The unread DM remains excluded by the same gate.
            intakeService.refreshNow(source)
            assertTrue(processorCalls.get() > 0, "The explicit intake path reaches the task processor")
            val persistedInboxItems = inbox.getInboxItems()
            assertTrue(persistedInboxItems.isNotEmpty(), "The explicit intake path persists eligible messages")
            assertFalse(
                persistedInboxItems.any { it.message.conversation.id.value == "D-MOCK-DM" },
                "The unread DM must remain unopened even on the watcher path",
            )
            assertTrue(intakeLog.isNotEmpty(), "Only the explicit intake path writes intake events")
            assertTrue(cursorPersistedResults.last(), "Only the explicit intake path persists the watcher cursor")
            assertTrue(Files.readString(cursorFile) != cursorBaseline)
            val watcherTraceIds = diagnosticEvents
                .filter { it.component == "SLACK_PLAYWRIGHT" && it.stage == "WATCHER_SCAN_STARTED" }
                .map { it.traceId }
                .toSet()
            val intakeTraceIds = diagnosticEvents
                .filter { it.component == "SLACK_INTAKE" }
                .map { it.traceId }
                .toSet()
            assertTrue(watcherTraceIds.isNotEmpty(), "The explicit watcher emits a trace")
            assertTrue(intakeTraceIds.isNotEmpty(), "Explicit intake emits diagnostic events")
            assertTrue(
                intakeTraceIds.all { it in watcherTraceIds },
                "Every intake event must correlate with the watcher scan that delivered it",
            )
            assertTrue(diagnosticEvents.any { it.stage == "TASK_PROCESSOR" && it.outcome == "TASK_CREATED" })
            assertTrue(diagnosticEvents.any { it.stage == "INTAKE_COMPLETED" && it.outcome == "TASK_CREATED" })
            assertFalse(
                diagnosticEvents.toString().contains("Please review the release note"),
                "Correlated diagnostics must not leak message content",
            )
        } finally {
            source.close()
            intakeScope.cancel()
            inbox.close()
        }
    }

    private class MutableClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = current
    }

    private fun fixtureSelectors() = SlackDomSelectors(
        conversationItems = "[data-sphinx='conversation']",
        conversationIdAttribute = "data-channel-id",
        conversationKindAttribute = "data-channel-kind",
        conversationTitle = "[data-sphinx='conversation-title']",
        messageContainers = "[data-sphinx='message']",
        messageIdAttribute = "data-message-id",
        messageConversationIdAttribute = "data-conversation-id",
        messageText = "[data-sphinx='message-text']",
        senderName = "[data-sphinx='sender-name']",
        senderIdSelector = "[data-sphinx='sender']",
        senderIdAttribute = "data-user-id",
        timestampSelector = "[data-sphinx='timestamp']",
        timestampAttribute = "datetime",
        permalinkSelector = "[data-sphinx='permalink']",
        threadRootAttribute = "data-thread-root",
        threadContextSelector = "[data-sphinx='thread-context']",
        threadMessageContainers = "[data-sphinx='thread-message']",
        threadMessageIdAttribute = "data-thread-message-id",
        threadMessageSenderIdSelector = "[data-sphinx='thread-sender']",
        threadMessageSenderIdAttribute = "data-user-id",
        threadMessageSenderNameSelector = "[data-sphinx='thread-sender-name']",
        threadMessageTimestampSelector = "[data-sphinx='thread-timestamp']",
        threadMessageTimestampAttribute = "datetime",
        threadMessageTextSelector = "[data-sphinx='thread-text']",
        threadMessagePermalinkSelector = "[data-sphinx='thread-permalink']",
        mentionTargetSelector = "[data-sphinx='mention']",
        mentionTargetAttribute = "data-user-id",
        attachmentSelector = "[data-sphinx='attachment']",
        attachmentNameSelector = "[data-sphinx='attachment-name']",
        attachmentIdAttribute = "data-file-id",
        conversationReadStateAttribute = "data-unread",
        conversationReadValue = "false",
        conversationUnreadValue = "true",
    )
}
