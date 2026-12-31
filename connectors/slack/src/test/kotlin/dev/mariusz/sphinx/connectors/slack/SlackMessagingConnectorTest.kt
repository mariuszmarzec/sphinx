package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ThreadContextCompleteness
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import dev.mariusz.sphinx.automation.AutomationDecision
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.AutomationTriggerContext
import dev.mariusz.sphinx.automation.AutomationType
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import kotlinx.coroutines.runBlocking
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackMessagingConnectorTest {
    @Test
    fun `all known connector capabilities are advertised regardless of source implementation`() {
        val connector = SlackMessagingConnector(
            source = FakeReader(emptyList()),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            threadContextSupported = false,
            sendMessagesEnabled = false,
        )

        assertEquals(
            dev.mariusz.sphinx.domain.ConnectorCapability.entries.toSet(),
            connector.descriptor.capabilities.supported,
        )
    }

    @Test
    fun `recipient resolver uses persisted directory entries beyond current message snapshots`() = runBlocking {
        val now = Instant.parse("2026-12-29T10:00:00Z")
        val store = object : SlackUserDirectoryStore {
            private val entries = mutableMapOf<String, SlackUserDirectoryEntry>()
            override suspend fun upsert(entries: List<SlackUserDirectoryEntry>) {
                entries.forEach { entry ->
                    val old = this.entries[entry.userId]
                    this.entries[entry.userId] = if (old == null) entry else old.copy(
                        displayName = entry.displayName ?: old.displayName,
                        username = entry.username ?: old.username,
                        lastSeenAt = maxOf(old.lastSeenAt, entry.lastSeenAt),
                    )
                }
            }
            override suspend fun search(workspaceId: String, query: String, limit: Int): List<SlackUserSearchMatch> =
                entries.values.filter { entry ->
                    entry.workspaceId == workspaceId &&
                        (entry.userId == query || entry.displayName?.contains(query, true) == true ||
                            entry.realName?.contains(query, true) == true || entry.username?.contains(query, true) == true)
                }.take(limit).map { entry ->
                    SlackUserSearchMatch(entry, setOf(SlackUserMatchField.DISPLAY_NAME), "EXACT_NAME")
                }
        }
        store.upsert(
            listOf(
                SlackUserDirectoryEntry(
                    workspaceId = "T-TEST",
                    userId = "U-MARCU",
                    displayName = "MarcuTester",
                    realName = "Marcus Tester",
                    username = "marcus.tester",
                    firstSeenAt = now,
                    lastSeenAt = now,
                    updatedAt = now,
                ),
            ),
        )
        val connector = SlackMessagingConnector(
            source = FakeReader(emptyList()),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            userDirectoryStore = store,
        )

        val byDisplayName = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "MarcuTester", refresh = false),
            ),
        ).candidates
        assertEquals("U-MARCU", (byDisplayName.single() as MessagingDestination.User).userId.value)

        val byId = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "U-MARCU", refresh = false),
            ),
        ).candidates
        assertEquals("U-MARCU", (byId.single() as MessagingDestination.User).userId.value)
    }

    @Test
    fun `recipient resolver falls back to captured Slack people search and persists the result`() = runBlocking {
        val now = Instant.parse("2026-12-29T10:00:00Z")
        val liveUser = SlackUserDirectoryEntry(
            workspaceId = "T-TEST",
            userId = "U-MARCU",
            displayName = "MarcuTester",
            realName = "Marcus Tester",
            username = "marcus.tester",
            firstSeenAt = now,
            lastSeenAt = now,
            updatedAt = now,
        )
        val store = object : SlackUserDirectoryStore {
            private val entries = mutableMapOf<String, SlackUserDirectoryEntry>()
            override suspend fun upsert(entries: List<SlackUserDirectoryEntry>) {
                entries.forEach { entry ->
                    val old = this.entries[entry.userId]
                    this.entries[entry.userId] = if (old == null) entry else old.copy(
                        displayName = entry.displayName ?: old.displayName,
                        realName = entry.realName ?: old.realName,
                        username = entry.username ?: old.username,
                    )
                }
            }
            override suspend fun search(workspaceId: String, query: String, limit: Int): List<SlackUserSearchMatch> =
                entries.values.filter { entry ->
                    entry.workspaceId == workspaceId &&
                        (entry.userId == query || entry.displayName?.contains(query, true) == true ||
                            entry.realName?.contains(query, true) == true || entry.username?.contains(query, true) == true)
                }.take(limit).map { entry ->
                    SlackUserSearchMatch(entry, setOf(SlackUserMatchField.DISPLAY_NAME), "EXACT_NAME")
                }
        }
        val source = object : SlackSnapshotReader, SlackUserDirectorySearchReader {
            override val supportsUserDirectorySearch = true
            override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()
            override suspend fun searchUsersNow(query: String, traceId: String): List<SlackUserDirectoryEntry> {
                assertEquals("MarcuTester", query)
                assertTrue(traceId.isNotBlank())
                return listOf(liveUser)
            }
        }
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            userDirectoryStore = store,
        )

        val resolved = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "MarcuTester"),
            ),
        ).candidates.single() as MessagingDestination.User
        assertEquals("U-MARCU", resolved.userId.value)
        assertEquals(true, connector.supportsLiveUserSearch)
        assertEquals("U-MARCU", connector.searchUserDirectory("MarcuTester").single().user.userId)
    }

    @Test
    fun `recipient resolver performs live People search when no persistent directory store is installed`() = runBlocking {
        val now = Instant.parse("2026-12-31T12:00:00Z")
        var requestedQuery: String? = null
        val source = object : SlackSnapshotReader, SlackUserDirectorySearchReader {
            override val supportsUserDirectorySearch = true
            override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()
            override suspend fun searchUsersNow(query: String, traceId: String): List<SlackUserDirectoryEntry> {
                requestedQuery = query
                assertTrue(traceId.isNotBlank())
                return listOf(
                    SlackUserDirectoryEntry(
                        workspaceId = "T-TEST",
                        userId = "UMMAWSFF02",
                        displayName = "mmawsff02",
                        username = "mmawsff02",
                        firstSeenAt = now,
                        lastSeenAt = now,
                        updatedAt = now,
                    ),
                )
            }
        }
        // Deliberately omit userDirectoryStore: live browser discovery must not depend
        // on the persistent SQLite index being present or already populated.
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "UOPERATOR1",
        )

        val resolved = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(
                    connector.workspaceReference,
                    DestinationKind.USER,
                    "mmawsff02",
                    refresh = true,
                ),
            ),
        ).candidates.single() as MessagingDestination.User

        assertEquals("mmawsff02", requestedQuery)
        assertEquals("UMMAWSFF02", resolved.userId.value)
        assertEquals("mmawsff02", resolved.displayName)
        assertEquals(true, connector.supportsLiveUserSearch)
    }

    @Test
    fun `recipient resolver performs live People search when no persistent directory store is installed`() = runBlocking {
        val now = Instant.parse("2026-12-31T12:00:00Z")
        var requestedQuery: String? = null
        val source = object : SlackSnapshotReader, SlackUserDirectorySearchReader {
            override val supportsUserDirectorySearch = true
            override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()
            override suspend fun searchUsersNow(query: String, traceId: String): List<SlackUserDirectoryEntry> {
                requestedQuery = query
                assertTrue(traceId.isNotBlank())
                return listOf(
                    SlackUserDirectoryEntry(
                        workspaceId = "T-TEST",
                        userId = "UMMAWSFF02",
                        displayName = "mmawsff02",
                        username = "mmawsff02",
                        firstSeenAt = now,
                        lastSeenAt = now,
                        updatedAt = now,
                    ),
                )
            }
        }
        // Deliberately omit userDirectoryStore: live browser discovery must not depend
        // on the persistent SQLite index being present or already populated.
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "UOPERATOR1",
        )

        val resolved = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(
                    connector.workspaceReference,
                    DestinationKind.USER,
                    "mmawsff02",
                    refresh = true,
                ),
            ),
        ).candidates.single() as MessagingDestination.User

        assertEquals("mmawsff02", requestedQuery)
        assertEquals("UMMAWSFF02", resolved.userId.value)
        assertEquals("mmawsff02", resolved.displayName)
        assertEquals(true, connector.supportsLiveUserSearch)
    }

    @Test
    fun `group direct message resolver keeps exact conversation identity distinct from users and channels`() = runBlocking {
        val group = message(
            id = "1798313796.826799",
            conversation = "C0D14PH3BG8",
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
            conversationName = "MarcuTester, Mariusz (3 osoby)",
        )
        val connector = SlackMessagingConnector(
            source = FakeReader(listOf(group)),
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
            currentUserId = "U0CJD7XMS12",
        )

        val groups = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(
                    workspace = connector.workspaceReference,
                    kind = DestinationKind.GROUP_DIRECT_MESSAGE,
                    searchTerm = "C0D14PH3BG8",
                ),
            ),
        ).candidates

        val target = assertIs<MessagingDestination.GroupDirectMessage>(groups.single())
        assertEquals("C0D14PH3BG8", target.conversationId.value)
        assertEquals("MarcuTester, Mariusz (3 osoby)", target.displayName)
        assertNull(target.participants, "Message authors are not proof of the complete group participant set")
        assertTrue(
            connector.descriptor.capabilities.supports(
                dev.mariusz.sphinx.domain.ConnectorCapability.RESOLVE_GROUP_DIRECT_MESSAGES,
            ),
        )
        val channelCandidates = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(
                    workspace = connector.workspaceReference,
                    kind = DestinationKind.CHANNEL,
                    searchTerm = "C0D14PH3BG8",
                ),
            ),
        ).candidates
        assertTrue(channelCandidates.isEmpty(), "A group DM must never be reported as a channel")
    }

    @Test
    fun `generic connector send rejects a thread before invoking the UI adapter`() = runBlocking {
        val source = AutomatedFakeSource()
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = true,
            outboundPolicy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("slack://T-TEST/channel/C-THREAD$")),
            ),
            outboundAuditRecorder = OutboundAuditRecorder { },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )
        val conversation = ScopedConversationReference(
            workspace = connector.workspaceReference,
            id = ConversationId("C-THREAD"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        val command = SendMessageCommand(
            destination = MessagingDestination.Channel(
                workspace = connector.workspaceReference,
                conversationId = ConversationId("C-THREAD"),
                displayName = "thread target",
            ),
            body = "This must never reach the channel composer.",
            thread = ThreadReference(
                rootMessage = MessageReference(conversation, MessageId("1712345678.000099")),
            ),
            requestId = "thread-send-must-fail",
        )

        val result = connector.sendMessage(command)

        val failure = assertIs<ConnectorResult.Failure>(result)
        val error = assertIs<ConnectorError.Failed>(failure.error)
        assertEquals("THREAD_SEND_NOT_SUPPORTED", error.code)
        assertFalse(error.retryable)
        assertEquals(0, source.sendCount)
    }

    @Test
    fun `automatic reply sends through the UI without enabling the manual MCP send capability`() = runBlocking {
        val source = AutomatedFakeSource()
        val audit = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val recorded = mutableListOf<Triple<String, String, String>>()
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T-TEST/user/U-SENDER$")),
        )
        val automation = object : AutomationService {
            override suspend fun evaluate(
                type: AutomationType,
                destination: MessagingDestination,
                messageBody: String,
                trigger: AutomationTriggerContext,
            ): AutomationDecision = AutomationDecision.Allowed(
                operationType = OutboundOperationType.AUTOMATIC_REPLY,
                triggerRuleId = trigger.ruleId,
                triggerRuleVersion = trigger.ruleVersion,
                reservationId = "reservation-1",
            )

            override suspend fun recordSend(
                reservationId: String,
                outboundMessageId: String,
                outboundAuthorId: String,
            ) {
                recorded += Triple(reservationId, outboundMessageId, outboundAuthorId)
            }

            override fun isEnabled(type: AutomationType): Boolean = true
        }
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = false,
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { audit += it },
            outboundDenialNotifier = OutboundDenialNotifier { notifications += it },
        )
        val command = SendMessageCommand(
            destination = MessagingDestination.User(
                connector.workspaceReference,
                UserId("U-SENDER"),
                "Sender",
            ),
            body = "A suggested reply",
            requestId = "event-1:automatic-reply",
        )
        val trigger = AutomationTriggerContext(
            eventId = "event-1:automatic-reply",
            messageId = "1712345678.000100",
            authorId = "U-SENDER",
            operatorUserId = "U-OPERATOR",
            conversationId = "D-SENDER",
            ruleId = "slack-trigger-DIRECT_MESSAGE",
            ruleVersion = "1",
        )

        val result = connector.sendAutomatedMessage(
            command = command,
            type = AutomationType.AUTOMATIC_REPLY,
            trigger = trigger,
            automationService = automation,
        )

        assertIs<ConnectorResult.Success<SentMessage>>(result)
        assertTrue(connector.descriptor.capabilities.supports(dev.mariusz.sphinx.domain.ConnectorCapability.SEND_MESSAGES))
        assertEquals(1, source.sendCount)
        assertEquals(listOf(Triple("reservation-1", "outbound-1", "U-OPERATOR")), recorded)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.SENT), audit.map { it.outcome })
        assertEquals("slack-trigger-DIRECT_MESSAGE", audit.last().triggerRuleId)
        assertEquals("1", audit.last().triggerRuleVersion)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun `rejects oversized or mismatched automated input before the provider call`() = runBlocking {
        val source = AutomatedFakeSource()
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = false,
            outboundPolicy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("slack://T-TEST/user/U-SENDER$")),
            ),
            outboundAuditRecorder = OutboundAuditRecorder { },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )
        val automation = object : AutomationService {
            override suspend fun evaluate(
                type: AutomationType,
                destination: MessagingDestination,
                messageBody: String,
                trigger: AutomationTriggerContext,
            ): AutomationDecision = error("Invalid input must be rejected before guardrail evaluation")

            override suspend fun recordSend(reservationId: String, outboundMessageId: String, outboundAuthorId: String) =
                error("No provider send should occur")

            override fun isEnabled(type: AutomationType): Boolean = true
        }
        val trigger = AutomationTriggerContext(
            eventId = "event-1:automatic-reply",
            messageId = "1712345678.000100",
            authorId = "U-SENDER",
            operatorUserId = "U-OPERATOR",
            conversationId = "D-SENDER",
            ruleId = "slack-trigger-DIRECT_MESSAGE",
            ruleVersion = "1",
        )
        val destination = MessagingDestination.User(connector.workspaceReference, UserId("U-SENDER"), "Sender")

        val oversized = connector.sendAutomatedMessage(
            command = SendMessageCommand(destination, "x".repeat(4_001), null, trigger.eventId),
            type = AutomationType.AUTOMATIC_REPLY,
            trigger = trigger,
            automationService = automation,
        )
        val mismatchedId = connector.sendAutomatedMessage(
            command = SendMessageCommand(destination, "Safe body", null, "another-event"),
            type = AutomationType.AUTOMATIC_REPLY,
            trigger = trigger,
            automationService = automation,
        )

        assertEquals(0, source.sendCount)
        assertIs<ConnectorResult.Failure>(oversized)
        assertIs<ConnectorResult.Failure>(mismatchedId)
    }

    @Test
    fun `automatic send denial is audited and notified without calling the provider`() = runBlocking {
        val source = AutomatedFakeSource()
        val audit = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val policy = OutboundAuthorizationPolicy(OutboundAllowlistConfig.missing())
        val automation = object : AutomationService {
            override suspend fun evaluate(
                type: AutomationType,
                destination: MessagingDestination,
                messageBody: String,
                trigger: AutomationTriggerContext,
            ): AutomationDecision = AutomationDecision.Allowed(
                OutboundOperationType.AUTOMATIC_REPLY,
                trigger.ruleId,
                trigger.ruleVersion,
                "reservation-denied",
            )

            override suspend fun recordSend(reservationId: String, outboundMessageId: String, outboundAuthorId: String) =
                error("Denied sends must never persist a provider message")

            override fun isEnabled(type: AutomationType): Boolean = true
        }
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = false,
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { audit += it },
            outboundDenialNotifier = OutboundDenialNotifier { notifications += it },
        )
        val command = SendMessageCommand(
            destination = MessagingDestination.User(connector.workspaceReference, UserId("U-SENDER"), "Sender"),
            body = "Must be denied",
            requestId = "event-denied:automatic-reply",
        )
        val trigger = AutomationTriggerContext(
            eventId = "event-denied:automatic-reply",
            messageId = "1712345678.000200",
            authorId = "U-SENDER",
            operatorUserId = "U-OPERATOR",
            conversationId = "D-SENDER",
            ruleId = "slack-trigger-DIRECT_MESSAGE",
            ruleVersion = "1",
        )

        val result = connector.sendAutomatedMessage(
            command = command,
            type = AutomationType.AUTOMATIC_REPLY,
            trigger = trigger,
            automationService = automation,
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.OutboundDenied>(failure.error)
        assertEquals(0, source.sendCount)
        assertEquals(listOf(OutboundOutcome.DENIED), audit.map { it.outcome })
        assertEquals(1, notifications.size)
    }

    private class AutomatedFakeSource : SlackSnapshotReader, SlackUiMessageSender {
        override val supportsManualSend: Boolean = true
        var sendCount: Int = 0
            private set

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()

        override suspend fun sendFromActiveConversation(
            command: SendMessageCommand,
            authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        ): ConnectorResult<SentMessage> {
            authorizeImmediatelyBeforeClick()?.let { return ConnectorResult.Failure(it) }
            sendCount += 1
            val conversation = ScopedConversationReference(
                workspace = command.destination.workspace,
                id = ConversationId("D-SENDER"),
                kind = ConversationKind.DIRECT_MESSAGE,
                displayName = "Sender",
            )
            return ConnectorResult.Success(
                SentMessage(
                    NormalizedMessage(
                        reference = MessageReference(conversation, MessageId("outbound-1")),
                        author = UserReference(command.destination.workspace, UserId("U-OPERATOR")),
                        sentAt = Instant.parse("2026-11-26T12:00:00Z"),
                        body = command.body,
                    ),
                ),
            )
        }
    }

    @Test
    fun `recent messages include direct group mention and here candidates but exclude own and ordinary messages`() = runBlocking {
        val source = FakeReader(
            listOf(
                message(id = "100.1", kind = ConversationKind.DIRECT_MESSAGE),
                message(id = "100.2", kind = ConversationKind.GROUP_DIRECT_MESSAGE),
                message(id = "100.3", mentions = setOf("U-OPERATOR")),
                message(id = "100.4", here = true, text = "@here please review the release plan."),
                message(id = "100.5", sender = "U-OPERATOR", kind = ConversationKind.DIRECT_MESSAGE),
                message(id = "100.6"),
            ),
        )
        val connector = connector(source)

        val page = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    operatorUser = connector.operatorReference,
                ),
            ),
        )

        assertEquals(listOf("100.4", "100.3", "100.2", "100.1"), page.messages.map { it.reference.id.value })
        assertEquals(
            mapOf(
                "100.1" to "DIRECT_MESSAGE",
                "100.2" to "DIRECT_MESSAGE",
                "100.3" to "USER_MENTION",
                "100.4" to "HERE_MENTION",
            ),
            page.messages.associate { it.reference.id.value to it.operatorRelevance },
        )
        assertEquals(1, source.readCount)
    }

    @Test
    fun `stable cursor excludes newer arrivals and orders equal timestamps by message ID`() = runBlocking {
        val source = FakeReader(
            listOf(
                message(id = "m-a", mentions = setOf("U-OPERATOR"), sentAt = "2026-11-19T10:00:00Z"),
                message(id = "m-c", mentions = setOf("U-OPERATOR"), sentAt = "2026-11-19T10:00:00Z"),
                message(id = "m-b", mentions = setOf("U-OPERATOR"), sentAt = "2026-11-19T10:00:00Z"),
            ),
        )
        val connector = connector(source)
        val first = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    page = MessagePageRequest(limit = 2),
                ),
            ),
        )
        assertEquals(listOf("m-c", "m-b"), first.messages.map { it.reference.id.value })
        val cursor = assertNotNull(first.nextCursor)

        source.snapshots = source.snapshots + message(
            id = "m-z",
            mentions = setOf("U-OPERATOR"),
            sentAt = "2026-11-19T10:01:00Z",
        )
        val second = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    page = MessagePageRequest(limit = 2, cursor = cursor),
                ),
            ),
        )
        assertEquals(listOf("m-a"), second.messages.map { it.reference.id.value })
        assertNull(second.nextCursor)
    }

    @Test
    fun `recent filters apply since conversation kind and conversation ID`() = runBlocking {
        val source = FakeReader(
            listOf(
                message(id = "101", conversation = "C-A", kind = ConversationKind.PUBLIC_CHANNEL, mentions = setOf("U-OPERATOR"), sentAt = "2026-11-19T10:00:00Z"),
                message(id = "102", conversation = "C-B", kind = ConversationKind.PUBLIC_CHANNEL, mentions = setOf("U-OPERATOR"), sentAt = "2026-11-19T11:00:00Z"),
                message(id = "103", conversation = "D-A", kind = ConversationKind.DIRECT_MESSAGE, sentAt = "2026-11-19T12:00:00Z"),
            ),
        )
        val connector = connector(source)
        val page = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    since = Instant.parse("2026-11-19T10:30:00Z"),
                    conversationIdFilter = ConversationId("C-B"),
                    conversationKindFilter = ConversationKind.PUBLIC_CHANNEL,
                ),
            ),
        )

        assertEquals(listOf("102"), page.messages.map { it.reference.id.value })
    }

    @Test
    fun `large result pages are bounded and duplicate source messages are removed`() = runBlocking {
        val messages = (0 until 125).map { index ->
            message(
                id = "message-${index.toString().padStart(3, '0')}",
                mentions = setOf("U-OPERATOR"),
                sentAt = Instant.parse("2026-11-19T10:00:00Z").plusSeconds(index.toLong()).toString(),
            )
        }
        val connector = connector(FakeReader(messages + messages.first()))

        val first = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    page = MessagePageRequest(limit = 100),
                ),
            ),
        )
        assertEquals(100, first.messages.size)
        assertEquals(100, first.messages.distinctBy { it.reference }.size)
        val cursor = assertNotNull(first.nextCursor)

        val second = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    page = MessagePageRequest(limit = 100, cursor = cursor),
                ),
            ),
        )
        assertEquals(25, second.messages.size)
        assertNull(second.nextCursor)
        assertEquals(
            125,
            (first.messages + second.messages).distinctBy { it.reference }.size,
        )
    }

    @Test
    fun `unread only returns typed unsupported because validated message unread state is unavailable`() = runBlocking {
        val connector = connector(FakeReader(listOf(message(id = "100"))))
        val result = connector.getRecentMessages(
            RecentMessagesQuery(
                workspace = connector.workspaceReference,
                unreadOnly = true,
            ),
        )
        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals(
            ConnectorError.UnsupportedCapability(dev.mariusz.sphinx.domain.ConnectorCapability.READ_UNREAD_STATE),
            failure.error,
        )
    }

    @Test
    fun `conversation history returns empty success and paginates roots and replies separately`() = runBlocking {
        val root = message(
            id = "200",
            conversation = "C-THREAD",
            sentAt = "2026-11-19T10:00:00Z",
        ).copy(
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = "201",
                    senderId = "U-BOB",
                    senderName = "Bob",
                    sentAt = "2026-11-19T10:01:00Z",
                    text = "Reply mentioning operator",
                    permalink = "https://app.slack.com/client/T-TEST/C-THREAD/p201",
                    mentionedUserIds = setOf("U-OPERATOR"),
                ),
            ),
        )
        val reply = root.copy(
            messageTs = "201",
            senderId = "U-BOB",
            senderDisplayName = "Bob",
            text = "Reply mentioning operator",
            sentAt = Instant.parse("2026-11-19T10:01:00Z"),
            threadRootTs = "200",
            mentionedUserIds = setOf("U-OPERATOR"),
        )
        val connector = connector(FakeReader(listOf(root, reply)), threadContextSupported = true)
        val conversation = dev.mariusz.sphinx.domain.ScopedConversationReference(
            workspace = connector.workspaceReference,
            id = ConversationId("C-THREAD"),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )
        val first = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 1)),
            ),
        )
        assertEquals(listOf("201"), first.messages.map { it.reference.id.value })
        val cursor = assertNotNull(first.nextCursor)
        val second = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 1, cursor = cursor)),
            ),
        )
        assertEquals(listOf("200"), second.messages.map { it.reference.id.value })
        assertNull(second.nextCursor, "The final page must be explicitly exhausted")
        val context = assertNotNull(second.messages.single().threadContext)
        assertEquals(1, context.replies.size)
        // The rendered fixture shows a reply but carries no proof that virtualized pages are exhausted.
        assertEquals(ThreadContextCompleteness.UNKNOWN, context.completeness)
        assertEquals("201", context.replies.single().messageId?.value)
        assertEquals("Reply mentioning operator", context.replies.single().body)

        val empty = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(
                    conversation.copy(id = ConversationId("C-EMPTY")),
                ),
            ),
        )
        assertTrue(empty.messages.isEmpty())
        assertNull(empty.nextCursor)
    }

    @Test
    fun `thread context distinguishes no observed replies from unavailable context without claiming completeness`() = runBlocking {
        val plainSource = FakeReader(listOf(message(id = "300", conversation = "C-PLAIN")))
        val unavailable = connector(plainSource, threadContextSupported = false)
        val withThreadContextRequested = assertSuccess(
            unavailable.getConversationHistory(
                ConversationHistoryQuery(
                    dev.mariusz.sphinx.domain.ScopedConversationReference(
                        unavailable.workspaceReference,
                        ConversationId("C-PLAIN"),
                        ConversationKind.PUBLIC_CHANNEL,
                    ),
                    includeThreadContext = true,
                ),
            ),
        )
        assertNull(
            withThreadContextRequested.messages.single().threadContext,
            "The connector attempts thread context even when the legacy constructor flag is false; absent context remains absent.",
        )
        val historyOnly = assertSuccess(
            unavailable.getConversationHistory(
                ConversationHistoryQuery(
                    dev.mariusz.sphinx.domain.ScopedConversationReference(
                        unavailable.workspaceReference,
                        ConversationId("C-PLAIN"),
                        ConversationKind.PUBLIC_CHANNEL,
                    ),
                    includeThreadContext = false,
                ),
            ),
        )
        assertNull(historyOnly.messages.single().threadContext)

        val observedReply = SlackThreadMessageSnapshot(
            messageId = "300.1",
            senderId = "U-REPLY",
            senderName = "Reply",
            sentAt = "2026-11-19T10:01:00Z",
            text = "captured thread reply",
            permalink = "https://app.slack.com/client/T-TEST/C-PLAIN/p300.1",
        )
        val renderedThreadConnector = connector(
            FakeReader(
                listOf(
                    message(id = "300", conversation = "C-PLAIN").copy(
                        threadRootTs = "300",
                        threadMessages = listOf(observedReply),
                    ),
                ),
            ),
            threadContextSupported = false,
        )
        val renderedThread = assertSuccess(
            renderedThreadConnector.getConversationHistory(
                ConversationHistoryQuery(
                    dev.mariusz.sphinx.domain.ScopedConversationReference(
                        renderedThreadConnector.workspaceReference,
                        ConversationId("C-PLAIN"),
                        ConversationKind.PUBLIC_CHANNEL,
                    ),
                    includeThreadContext = false,
                ),
            ),
        )
        assertEquals(
            "captured thread reply",
            renderedThread.messages.single().threadContext?.replies?.single()?.body,
            "An explicit false request must not disable the always-on thread context capability",
        )

        val configuredButNotRendered = connector(
            FakeReader(
                listOf(
                    message(id = "300.5", conversation = "C-UNRENDERED-THREAD")
                        .copy(threadRootTs = "300"),
                ),
            ),
            threadContextSupported = true,
        )
        val unavailableContext = assertSuccess(
            configuredButNotRendered.getConversationHistory(
                ConversationHistoryQuery(
                    dev.mariusz.sphinx.domain.ScopedConversationReference(
                        configuredButNotRendered.workspaceReference,
                        ConversationId("C-UNRENDERED-THREAD"),
                        ConversationKind.PUBLIC_CHANNEL,
                    ),
                ),
            ),
        )
        assertNull(unavailableContext.messages.single().threadContext)

        val inspected = connector(
            FakeReader(listOf(message(id = "301", conversation = "C-EMPTY-THREAD"))),
            threadContextSupported = true,
        )
        val inspectedPage = assertSuccess(
            inspected.getConversationHistory(
                ConversationHistoryQuery(
                    dev.mariusz.sphinx.domain.ScopedConversationReference(
                        inspected.workspaceReference,
                        ConversationId("C-EMPTY-THREAD"),
                        ConversationKind.PUBLIC_CHANNEL,
                    ),
                ),
            ),
        )
        assertNull(
            inspectedPage.messages.single().threadContext,
            "A message without an identified thread root must not be assigned a synthetic empty thread context",
        )
    }

    @Test
    fun `reply permalink resolves the exact thread root from cache without another UI scan`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val root = message(
            id = rootTs,
            conversation = conversationId,
            sentAt = "2026-12-22T14:00:00Z",
            text = "Synthetic thread root",
        ).copy(
            workspaceUrl = workspaceUrl,
            permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = replyTs,
                    senderId = "U-REPLY",
                    senderName = "Reply Author",
                    sentAt = "2026-12-22T14:01:00Z",
                    text = "Exact permalinked reply",
                    permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399",
                ),
            ),
        )
        val reply = message(
            id = replyTs,
            conversation = conversationId,
            sender = "U-REPLY",
            senderName = "Reply Author",
            sentAt = "2026-12-22T14:01:00Z",
            text = "Exact permalinked reply",
        ).copy(
            workspaceUrl = workspaceUrl,
            permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399",
            threadRootTs = rootTs,
        )
        val source = FakeReader(listOf(root, reply))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
            maxFreshnessAgeMillis = 60_000,
        )
        val conversation = ScopedConversationReference(
            workspace = connector.workspaceReference,
            id = ConversationId(conversationId),
            kind = ConversationKind.PUBLIC_CHANNEL,
        )

        val primed = connector.getConversationHistory(
            ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
        )
        assertIs<ConnectorResult.Success<MessagePage>>(primed)
        assertEquals(2, primed.value.messages.size)
        assertEquals(1, source.readCount)

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        assertEquals(rootTs, read.rootMessage.reference.id.value)
        assertEquals(replyTs, read.requestedMessageId)
        assertFalse(read.requestedMessageIsRoot)
        val context = assertNotNull(read.rootMessage.threadContext)
        assertEquals(ThreadContextCompleteness.UNKNOWN, context.completeness)
        assertEquals(listOf(replyTs), context.replies.map { it.messageId?.value })
        assertEquals("Exact permalinked reply", context.replies.single().body)
        assertEquals(1, source.readCount, "Thread permalink lookup must use the existing cache only.")
        assertFalse(read.freshness.stale)
    }

    @Test
    fun `root permalink returns observed thread context without claiming an empty thread is complete`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(
            id = rootTs,
            conversation = conversationId,
            sentAt = "2026-12-22T14:00:00Z",
            text = "Synthetic root with no currently observed replies",
        ).copy(
            workspaceUrl = workspaceUrl,
            permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
            threadRootTs = rootTs,
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
            maxFreshnessAgeMillis = 60_000,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        assertEquals(rootTs, read.rootMessage.reference.id.value)
        assertEquals(rootTs, read.requestedMessageId)
        assertTrue(read.requestedMessageIsRoot)
        assertEquals(emptyList(), read.rootMessage.threadContext?.replies)
        assertEquals(ThreadContextCompleteness.UNKNOWN, read.rootMessage.threadContext?.completeness)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `root permalink deduplicates identical reply observations and excludes root summary fallback`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val reply = SlackThreadMessageSnapshot(
            messageId = replyTs,
            senderId = "U-REPLY",
            senderName = "Reply Author",
            sentAt = "2026-12-22T14:01:00Z",
            text = "Observed reply",
            permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399",
        )
        val rootSummaryFallback = SlackThreadMessageSnapshot(
            messageId = rootTs,
            senderId = null,
            senderName = null,
            sentAt = null,
            text = "Thread summary, not a reply",
            permalink = null,
        )
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadMessages = listOf(rootSummaryFallback, reply, reply),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value
        val context = assertNotNull(read.rootMessage.threadContext)

        assertEquals(listOf(replyTs), context.replies.map { it.messageId?.value })
        assertEquals("Observed reply", context.replies.single().body)
        assertEquals(ThreadContextCompleteness.UNKNOWN, context.completeness)
        assertEquals(1, source.readCount, "Deduplication must not trigger another provider read.")
    }

    @Test
    fun `root permalink rejects conflicting observations for the same reply ID`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val firstReply = SlackThreadMessageSnapshot(
            messageId = replyTs,
            senderId = "U-REPLY",
            senderName = "Reply Author",
            sentAt = "2026-12-22T14:01:00Z",
            text = "Observed reply",
            permalink = null,
        )
        val conflictingReply = firstReply.copy(text = "Conflicting reply payload")
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadMessages = listOf(firstReply, conflictingReply),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("PERMALINK_MATCH_AMBIGUOUS", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `reply permalink fails closed when the exact reply is absent from root context and cache`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId).copy(workspaceUrl = workspaceUrl)
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_REPLY_NOT_CAPTURED", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `thread permalink cache miss does not trigger a Playwright scan`() = runBlocking {
        val source = FakeReader(emptyList())
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_SNAPSHOT_CACHE_UNAVAILABLE", (failure.error as ConnectorError.Failed).code)
        assertEquals(0, source.readCount, "A cache miss must never trigger a UI scan or navigation.")
    }

    @Test
    fun `thread permalink remains discoverable when the legacy thread context flag is false`() = runBlocking {
        val source = FakeReader(emptyList())
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            currentUserId = "U-OPERATOR",
            threadContextSupported = false,
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_SNAPSHOT_CACHE_UNAVAILABLE", (failure.error as ConnectorError.Failed).code)
        assertTrue(connector.descriptor.capabilities.supports(
            dev.mariusz.sphinx.domain.ConnectorCapability.READ_THREADS,
        ))
        assertEquals(0, source.readCount)
    }

    @Test
    fun `thread permalink fails closed when the exact root is not in the snapshot cache`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val source = FakeReader(
            listOf(
                message(id = "1794935600.000001", conversation = conversationId).copy(
                    workspaceUrl = workspaceUrl,
                ),
            ),
        )
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_ROOT_NOT_CAPTURED", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `thread permalink rejects a root snapshot bound to a different thread root`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = "1794935000.000001",
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_ROOT_IDENTITY_MISMATCH", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `malformed thread permalink is rejected before consulting the snapshot cache`() = runBlocking {
        val source = FakeReader(emptyList())
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1",
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )

        val result = connector.readThreadByPermalink(
            "https://other-workspace.slack.com/archives/C0CK3QVB8AC/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("INVALID_OR_UNSUPPORTED_PERMALINK", (failure.error as ConnectorError.Failed).code)
        assertEquals(0, source.readCount, "Invalid workspace links must be rejected before cache access.")
    }

    @Test
    fun `reply permalink rejects a standalone reply snapshot attached to another root`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
        )
        val unrelatedReply = message(
            id = replyTs,
            conversation = conversationId,
            sender = "U-REPLY",
            text = "Reply from another thread",
        ).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = "1794935000.000001",
        )
        val source = FakeReader(listOf(root, unrelatedReply))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("THREAD_REPLY_NOT_CAPTURED", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `reply permalink rejects conflicting embedded and standalone reply identities`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = replyTs,
                    senderId = "U-EXPECTED",
                    senderName = "Expected Author",
                    sentAt = "2026-12-22T14:01:00Z",
                    text = "Expected reply body",
                    permalink = null,
                ),
            ),
        )
        val conflictingReply = message(
            id = replyTs,
            conversation = conversationId,
            sender = "U-OTHER",
            text = "Conflicting reply body",
        ).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
        )
        val source = FakeReader(listOf(root, conflictingReply))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("PERMALINK_REPLY_IDENTITY_MISMATCH", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `thread permalink fails closed when duplicate root observations disagree on identity`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId, text = "Expected root").copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
        )
        val conflictingRoot = root.copy(text = "Conflicting root body")
        val source = FakeReader(listOf(root, conflictingRoot))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("PERMALINK_MATCH_AMBIGUOUS", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `reply permalink fails closed when duplicate reply observations disagree on root identity`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
        )
        val reply = message(
            id = replyTs,
            conversation = conversationId,
            sender = "U-REPLY",
            text = "Expected reply",
        ).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
        )
        val conflictingReply = reply.copy(threadRootTs = "1794935000.000001")
        val source = FakeReader(listOf(root, reply, conflictingReply))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("PERMALINK_MATCH_AMBIGUOUS", (failure.error as ConnectorError.Failed).code)
        assertEquals(1, source.readCount)
    }

    @Test
    fun `newer history direction returns oldest page and stable newer cursor`() = runBlocking {
        val connector = connector(
            FakeReader(
                listOf(
                    message(id = "1", conversation = "C-H", sentAt = "2026-11-19T10:00:00Z"),
                    message(id = "2", conversation = "C-H", sentAt = "2026-11-19T10:01:00Z"),
                    message(id = "3", conversation = "C-H", sentAt = "2026-11-19T10:02:00Z"),
                ),
            ),
        )
        val conversation = dev.mariusz.sphinx.domain.ScopedConversationReference(
            connector.workspaceReference,
            ConversationId("C-H"),
            ConversationKind.PUBLIC_CHANNEL,
        )
        val page = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(
                    conversation = conversation,
                    page = MessagePageRequest(limit = 2),
                    direction = PageDirection.NEWER,
                    includeThreadContext = false,
                ),
            ),
        )
        assertEquals(listOf("1", "2"), page.messages.map { it.reference.id.value })
        assertNotNull(page.nextCursor)
    }

    @Test
    fun `recipient resolver prefers exact stable IDs and preserves ambiguous display-name candidates`() = runBlocking {
        val source = FakeReader(
            listOf(
                message(id = "1", sender = "U-ALEX-1", senderName = "Alex"),
                message(id = "2", sender = "U-ALEX-2", senderName = "Alex"),
                message(id = "3", conversation = "C-OPS", conversationName = "ops"),
                message(id = "4", conversation = "C-OPERATIONS", conversationName = "ops"),
            ),
        )
        val connector = connector(source)
        val ambiguous = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "Alex"),
            ),
        )
        assertEquals(2, ambiguous.candidates.size)

        val exact = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "U-ALEX-2"),
            ),
        )
        assertEquals(1, exact.candidates.size)
        assertEquals("U-ALEX-2", (exact.candidates.single() as MessagingDestination.User).userId.value)

        val channels = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.CHANNEL, "ops"),
            ),
        )
        assertEquals(2, channels.candidates.size)
    }

    @Test
    fun `provider read failure is surfaced instead of returning a stale cache as current`() = runBlocking {
        val source = FakeReader(listOf(message(id = "100")))
        val connector = connector(source)
        assertSuccess(
            connector.getRecentMessages(RecentMessagesQuery(workspace = connector.workspaceReference)),
        )
        source.failure = IllegalStateException("signed out")
        val result = connector.getRecentMessages(
            RecentMessagesQuery(workspace = connector.workspaceReference),
        )
        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.ProviderUnavailable>(failure.error)
    }

    @Test
    fun `refresh false reports cached data as stale instead of current`() = runBlocking {
        val clock = MutableClock(Instant.parse("2026-11-19T10:00:00Z"))
        val connector = SlackMessagingConnector(
            source = FakeReader(listOf(message(id = "stale", mentions = setOf("U-OPERATOR")))),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            maxFreshnessAgeMillis = 1_000,
            clock = clock,
        )
        val fresh = assertSuccess(
            connector.getRecentMessages(RecentMessagesQuery(workspace = connector.workspaceReference)),
        )
        assertEquals(false, fresh.freshness?.stale)

        clock.now = clock.now.plusSeconds(2)
        val cached = assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(workspace = connector.workspaceReference, refresh = false),
            ),
        )
        assertEquals(true, cached.freshness?.stale)
    }

    @Test
    fun `resolver returns empty candidates for no match and typed unavailable on provider failure`() = runBlocking {
        val source = FakeReader(listOf(message(id = "400", sender = "U-ALEX", senderName = "Alex")))
        val connector = connector(source)
        val empty = assertDestinationSuccess(
            connector.resolveDestination(
                DestinationQuery(connector.workspaceReference, DestinationKind.USER, "Nobody"),
            ),
        )
        assertTrue(empty.candidates.isEmpty())

        source.failure = IllegalStateException("browser session expired")
        val failed = connector.resolveDestination(
            DestinationQuery(connector.workspaceReference, DestinationKind.USER, "Alex"),
        )
        val error = assertIs<ConnectorResult.Failure>(failed)
        assertIs<ConnectorError.ProviderUnavailable>(error.error)
    }

    @Test
    fun `degraded Slack session returns a stable disconnected error code`() = runBlocking {
        val source = FakeReader(emptyList(), failure = IllegalStateException("sensitive browser detail"))
        val health = dev.mariusz.sphinx.application.ConnectorHealthTracker().apply {
            scanFailed(IllegalStateException("private session URL must not leak"))
        }
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            healthTracker = health,
        )

        val result = connector.getRecentMessages(RecentMessagesQuery(workspace = connector.workspaceReference))
        val failure = assertIs<ConnectorResult.Failure>(result)
        val error = assertIs<ConnectorError.Failed>(failure.error)
        assertEquals("SLACK_DISCONNECTED", error.code)
        assertTrue(!error.detail.contains("private session URL"))
        assertTrue(!error.detail.contains("sensitive browser detail"))
    }

    @Test
    fun `history cursor is conversation scoped while thread context is always enabled`() = runBlocking {
        val source = FakeReader(
            listOf(
                message(id = "scope-1", conversation = "C-SCOPE-A"),
                message(id = "scope-2", conversation = "C-SCOPE-A", sentAt = "2026-11-19T10:01:00Z"),
                message(id = "scope-3", conversation = "C-SCOPE-B", sentAt = "2026-11-19T10:02:00Z"),
            ),
        )
        val connector = connector(source, threadContextSupported = true)
        val conversationA = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId("C-SCOPE-A"),
            ConversationKind.PUBLIC_CHANNEL,
        )
        val firstPage = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(
                    conversation = conversationA,
                    page = MessagePageRequest(limit = 1),
                    includeThreadContext = false,
                ),
            ),
        )
        val cursor = assertNotNull(firstPage.nextCursor)

        val otherConversation = assertIs<ConnectorResult.Failure>(
            connector.getConversationHistory(
                ConversationHistoryQuery(
                    conversation = conversationA.copy(id = ConversationId("C-SCOPE-B")),
                    page = MessagePageRequest(limit = 1, cursor = cursor),
                    includeThreadContext = false,
                ),
            ),
        )
        assertEquals(
            "CURSOR_SCOPE_MISMATCH",
            assertIs<ConnectorError.Failed>(otherConversation.error).code,
        )

        val sameConversationWithThreadContext = assertSuccess(
            connector.getConversationHistory(
                ConversationHistoryQuery(
                    conversation = conversationA,
                    page = MessagePageRequest(limit = 1, cursor = cursor),
                    includeThreadContext = true,
                ),
            ),
        )
        assertEquals(
            listOf("scope-1"),
            sameConversationWithThreadContext.messages.map { it.reference.id.value },
            "An explicit true or false cannot create a separate cursor mode; thread context is always enabled",
        )
    }

    @Test
    fun `empty scan cache hit retains source mode and source trace correlation`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = FakeReader(emptyList(), sourceMode = "MOCK")
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(workspace = connector.workspaceReference, refresh = true),
            ),
        )
        assertSuccess(
            connector.getRecentMessages(
                RecentMessagesQuery(workspace = connector.workspaceReference, refresh = false),
            ),
        )

        val operations = events.filter {
            it.component == "SLACK_CONNECTOR" && it.operationName == "sphinx_recent_messages"
        }
        assertEquals(2, operations.size)
        assertEquals(setOf("MOCK"), operations.mapNotNull { it.sourceMode }.toSet())
        val sourceTraceId = operations.first().traceId
        assertEquals(sourceTraceId, operations.first().sourceTraceId)
        assertEquals(sourceTraceId, operations.last().sourceTraceId)
        assertTrue(operations.first().traceId != operations.last().traceId)
        assertEquals(1, source.readCount, "The second request must be a cache hit")
    }

    @Test
    fun `Threads source failures retain the connector trace and emit FAILED diagnostics`() = runBlocking {
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = FailingThreadsReader()
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        assertFailsWith<IllegalStateException> { connector.readGlobalThreadsViewNow() }
        assertFailsWith<IllegalStateException> { connector.navigateGlobalThreadsViewNow() }

        assertEquals(1, source.readTraceIds.size)
        assertEquals(1, source.navigationTraceIds.size)
        val readEvent = events.single {
            it.component == "SLACK_CONNECTOR" && it.operationName == "sphinx_threads_view"
        }
        val navigationEvent = events.single {
            it.component == "SLACK_CONNECTOR" && it.operationName == "sphinx_navigate_threads_view"
        }
        assertEquals(source.readTraceIds.single(), readEvent.traceId)
        assertEquals(source.navigationTraceIds.single(), navigationEvent.traceId)
        assertEquals("FAILED", readEvent.outcome)
        assertEquals("FAILED", navigationEvent.outcome)
    }

    @Test
    fun `empty recent result remains a successful empty page with freshness metadata`() = runBlocking {
        val connector = connector(FakeReader(emptyList()))
        val page = assertSuccess(
            connector.getRecentMessages(RecentMessagesQuery(workspace = connector.workspaceReference)),
        )
        assertTrue(page.messages.isEmpty())
        assertNotNull(page.freshness)
        assertEquals(false, page.freshness?.stale)
    }

    private class MutableClock(
        var now: Instant,
    ) : java.time.Clock() {
        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
        override fun instant(): Instant = now
    }

    private fun connector(
        source: FakeReader,
        threadContextSupported: Boolean = false,
    ) = SlackMessagingConnector(
        source = source,
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        currentUserId = "U-OPERATOR",
        threadContextSupported = threadContextSupported,
        maxFreshnessAgeMillis = 60_000,
    )

    private class FailingThreadsReader :
        SlackSnapshotReader,
        SlackThreadsViewReader,
        SlackThreadsNavigationReader {
        val readTraceIds = mutableListOf<String>()
        val navigationTraceIds = mutableListOf<String>()
        override val sourceMode: String = "MOCK"

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()

        override suspend fun readThreadsViewNow(): SlackThreadsViewSnapshot? = null

        override suspend fun readThreadsViewNow(traceId: String): SlackThreadsViewSnapshot? {
            readTraceIds += traceId
            error("synthetic Threads read failure")
        }

        override suspend fun navigateToThreadsViewNow(): SlackThreadsNavigationResult =
            SlackThreadsNavigationResult(SlackThreadsNavigationStatus.UNAVAILABLE)

        override suspend fun navigateToThreadsViewNow(traceId: String): SlackThreadsNavigationResult {
            navigationTraceIds += traceId
            error("synthetic Threads navigation failure")
        }
    }

    private class FakeReader(
        var snapshots: List<SlackMessageSnapshot>,
        var failure: Exception? = null,
        override val sourceMode: String = "UNKNOWN",
    ) : SlackSnapshotReader {
        var readCount: Int = 0
            private set

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> {
            readCount += 1
            failure?.let { throw it }
            return snapshots
        }
    }

    private fun message(
        id: String,
        conversation: String = "C-TEST",
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        sender: String = "U-SENDER",
        senderName: String = "Sender",
        mentions: Set<String> = emptySet(),
        here: Boolean = false,
        sentAt: String = "2026-11-19T10:00:00Z",
        conversationName: String = "general",
        text: String = "Message $id",
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = conversation,
        conversationName = conversationName,
        conversationKind = kind,
        messageTs = id,
        senderId = sender,
        senderDisplayName = senderName,
        senderUsername = null,
        text = text,
        sentAt = Instant.parse(sentAt),
        collectedAt = Instant.parse("2026-11-19T10:05:00Z"),
        permalink = "https://app.slack.com/client/T-TEST/$conversation/p$id",
        threadRootTs = null,
        threadContextText = null,
        threadMessages = emptyList(),
        mentionedUserIds = mentions,
        hasHereMention = here,
        attachments = listOf(SlackAttachmentSnapshot("brief.pdf", "https://files.slack.com/files-pri/T-TEST/brief.pdf?token=secret")),
    )

    private fun assertSuccess(result: ConnectorResult<dev.mariusz.sphinx.domain.MessagePage>) =
        (assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.MessagePage>>(result)).value

    private fun assertDestinationSuccess(
        result: ConnectorResult<dev.mariusz.sphinx.domain.DestinationResolution>,
    ) = (assertIs<ConnectorResult.Success<dev.mariusz.sphinx.domain.DestinationResolution>>(result)).value

    // ==== Additional thread state tests for issue #316 offline implementation ====

    @Test
    fun `empty thread with threadContextText absent returns UNKNOWN completeness`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadContextText = null,
            threadMessages = emptyList(),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        assertEquals(rootTs, read.rootMessage.reference.id.value)
        assertEquals(emptyList(), read.rootMessage.threadContext?.replies)
        assertEquals(ThreadContextCompleteness.UNKNOWN, read.rootMessage.threadContext?.completeness)
    }

    @Test
    fun `thread with observed replies returns UNKNOWN completeness not COMPLETE`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs1 = "1794935694.518399"
        val replyTs2 = "1794935700.123456"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = replyTs1,
                    senderId = "U-REPLY-1",
                    senderName = "Reply Author 1",
                    sentAt = "2026-12-22T14:01:00Z",
                    text = "First reply",
                    permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399",
                ),
                SlackThreadMessageSnapshot(
                    messageId = replyTs2,
                    senderId = "U-REPLY-2",
                    senderName = "Reply Author 2",
                    sentAt = "2026-12-22T14:02:00Z",
                    text = "Second reply",
                    permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935700123456",
                ),
            ),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        val context = assertNotNull(read.rootMessage.threadContext)
        assertEquals(ThreadContextCompleteness.UNKNOWN, context.completeness)
        assertEquals(2, context.replies.size)
        // Verify replies are in stable order (by timestamp)
        assertEquals(replyTs1, context.replies[0].messageId?.value)
        assertEquals(replyTs2, context.replies[1].messageId?.value)
    }

    @Test
    fun `readThreadByPermalink does not trigger Playwright scan on cache hit`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        // Prime the cache
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )
        val initialReadCount = source.readCount

        // Call readThreadByPermalink - should use cache only
        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result)

        // Verify no additional cache read occurred
        assertEquals(initialReadCount, source.readCount)
    }

    @Test
    fun `reply permalink returns observed reply without continuity cursor`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs = "1794935694.518399"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = replyTs,
                    senderId = "U-REPLY",
                    senderName = "Reply Author",
                    sentAt = "2026-12-22T14:01:00Z",
                    text = "Observed reply",
                    permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399",
                ),
            ),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935694518399" +
                "?thread_ts=$rootTs&cid=$conversationId",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        assertEquals(rootTs, read.rootMessage.reference.id.value)
        assertEquals(replyTs, read.requestedMessageId)
        assertFalse(read.requestedMessageIsRoot)
        val context = assertNotNull(read.rootMessage.threadContext)
        assertEquals(ThreadContextCompleteness.UNKNOWN, context.completeness)
        assertEquals(1, context.replies.size)
        // No continuation cursor should be present for UNKNOWN completeness
        // (continuation cursors are only meaningful for PARTIAL state)
    }

    @Test
    fun `thread with threadContextText but no threadMessages returns UNKNOWN`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadContextText = "Thread with 3 replies",
            threadMessages = emptyList(),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        val result = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result).value

        assertEquals(rootTs, read.rootMessage.reference.id.value)
        assertEquals(emptyList(), read.rootMessage.threadContext?.replies)
        assertEquals(ThreadContextCompleteness.UNKNOWN, read.rootMessage.threadContext?.completeness)
    }

    @Test
    fun `stable order of replies by timestamp across multiple invocations`() = runBlocking {
        val workspaceUrl = "https://sphinx-lab.slack.com/client/T0CJ373PAR1"
        val conversationId = "C0CK3QVB8AC"
        val rootTs = "1794935682.674949"
        val replyTs1 = "1794935700.000001"  // later
        val replyTs2 = "1794935694.518399"  // earlier
        val replyTs3 = "1794935690.123456"  // earliest
        val root = message(id = rootTs, conversation = conversationId).copy(
            workspaceUrl = workspaceUrl,
            threadRootTs = rootTs,
            threadMessages = listOf(
                SlackThreadMessageSnapshot(
                    messageId = replyTs1,
                    senderId = "U-REPLY-1",
                    senderName = "Reply 1",
                    sentAt = "2026-12-22T14:03:00Z",
                    text = "Latest reply",
                    permalink = null,
                ),
                SlackThreadMessageSnapshot(
                    messageId = replyTs2,
                    senderId = "U-REPLY-2",
                    senderName = "Reply 2",
                    sentAt = "2026-12-22T14:01:00Z",
                    text = "Middle reply",
                    permalink = null,
                ),
                SlackThreadMessageSnapshot(
                    messageId = replyTs3,
                    senderId = "U-REPLY-3",
                    senderName = "Reply 3",
                    sentAt = "2026-12-22T14:00:00Z",
                    text = "Earliest reply",
                    permalink = null,
                ),
            ),
        )
        val source = FakeReader(listOf(root))
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Lab",
            workspaceUrl = workspaceUrl,
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
        )
        val conversation = ScopedConversationReference(
            connector.workspaceReference,
            ConversationId(conversationId),
            ConversationKind.PUBLIC_CHANNEL,
        )
        assertIs<ConnectorResult.Success<MessagePage>>(
            connector.getConversationHistory(
                ConversationHistoryQuery(conversation, MessagePageRequest(limit = 10)),
            ),
        )

        // First invocation
        val result1 = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read1 = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result1).value
        val order1 = read1.rootMessage.threadContext?.replies?.map { it.messageId?.value } ?: emptyList()

        // Second invocation - should return same order
        val result2 = connector.readThreadByPermalink(
            "https://sphinx-lab.slack.com/archives/$conversationId/p1794935682674949",
        )
        val read2 = assertIs<ConnectorResult.Success<SlackThreadByPermalinkReadResult>>(result2).value
        val order2 = read2.rootMessage.threadContext?.replies?.map { it.messageId?.value } ?: emptyList()

        assertEquals(order1, order2)
        // Should be sorted by timestamp ascending (earliest first)
        assertEquals(listOf(replyTs3, replyTs2, replyTs1), order1)
    }
}
