package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.automation.AutomationDecision
import dev.mariusz.sphinx.automation.AutomationService
import dev.mariusz.sphinx.automation.AutomationTriggerContext
import dev.mariusz.sphinx.automation.AutomationType
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.REDACTED_BODY_DIGEST
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackMessagingConnectorSendTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T-TEST"),
        displayName = "Sphinx Test",
    )

    @Test
    fun `send capability defaults on when source implements the UI sender but empty allowlist still denies`() = runBlocking {
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val connector = connector(
            source,
            audit = OutboundAuditRecorder { },
            notifier = OutboundDenialNotifier { },
        )

        assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
        val result = connector.sendMessage(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)
        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(0, source.sendCalls, "Capability availability must not bypass the empty default-deny allowlist")
    }

    @Test
    fun `send capability stays advertised but missing audit sinks block the provider call`() = runBlocking {
        val source = FakeSendSource { cmd ->
            ConnectorResult.Success(sentMessage(cmd.body))
        }
        val connector = connector(
            source = source,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("""^slack://T-TEST/user/U-TESTER$""")),
            ),
            audit = OutboundAuditRecorder.NoOp,
            notifier = OutboundDenialNotifier.NoOp,
        )

        assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
        val failure = assertIs<ConnectorResult.Failure>(connector.sendMessage(command()))
        val error = assertIs<ConnectorError.Failed>(failure.error)

        assertEquals("OUTBOUND_AUDIT_UNAVAILABLE", error.code)
        assertEquals(0, source.sendCalls, "Missing audit infrastructure must block before the provider call")
    }

    @Test
    fun `send capability stays advertised while an unsupported UI source rejects invocation`() = runBlocking {
        val source = FakeSendSource(supportsManualSend = false) { cmd ->
            ConnectorResult.Success(sentMessage(cmd.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("""^slack://T-TEST/user/U-TESTER$""")),
            ),
            audit = OutboundAuditRecorder { },
            notifier = OutboundDenialNotifier { },
        )

        assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
        val result = connector.sendMessage(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.UnsupportedCapability>(failure.error)
        assertEquals(0, source.sendCalls)
    }

    @Test
    fun `manual sender capability is rechecked before invoking the UI source`() = runBlocking {
        val source = FakeSendSource { cmd ->
            ConnectorResult.Success(sentMessage(cmd.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("""^slack://T-TEST/user/U-TESTER$""")),
            ),
            audit = OutboundAuditRecorder { },
            notifier = OutboundDenialNotifier { },
        )

        assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
        source.supportsManualSend = false

        val result = connector.sendMessage(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.UnsupportedCapability>(failure.error)
        assertEquals(0, source.uiSendCalls, "UI sender must not be invoked after manual-send support is withdrawn")
        assertEquals(0, source.sendCalls, "Provider send must not be invoked")
    }

    @Test
    fun `automatic thread send without verified thread capability returns typed unsupported before UI`() = runBlocking {
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentChannelMessage(command.body))
        }
        val connector = connector(
            source,
            sendMessagesEnabled = true,
            audit = OutboundAuditRecorder { },
            notifier = OutboundDenialNotifier { },
        )
        val rootMessageId = "1795560000.123456"
        val command = SendMessageCommand(
            destination = MessagingDestination.Channel(
                workspace = workspace,
                conversationId = ConversationId("C-TEST"),
                displayName = "#general",
            ),
            body = "Automatic thread reply",
            thread = ThreadReference(
                rootMessage = MessageReference(
                    ScopedConversationReference(
                        workspace = workspace,
                        id = ConversationId("C-TEST"),
                        kind = ConversationKind.PUBLIC_CHANNEL,
                    ),
                    MessageId(rootMessageId),
                ),
            ),
            requestId = "automatic-thread-unsupported-test",
        )
        val trigger = AutomationTriggerContext(
            eventId = command.requestId,
            messageId = "1795560001.123456",
            authorId = "U-OTHER",
            operatorUserId = "U-OPERATOR",
            conversationId = "C-TEST",
            ruleId = "test",
            ruleVersion = "1",
            threadRootMessageId = rootMessageId,
        )
        val automation = object : AutomationService {
            override suspend fun evaluate(
                type: AutomationType,
                destination: MessagingDestination,
                messageBody: String,
                trigger: AutomationTriggerContext,
            ): AutomationDecision = error("Unsupported capability must be checked before reservations")

            override suspend fun recordSend(
                reservationId: String,
                outboundMessageId: String,
                outboundAuthorId: String,
            ) = error("No send should be recorded")

            override fun isEnabled(type: AutomationType): Boolean = true
        }

        val result = connector.sendAutomatedMessage(
            command = command,
            type = AutomationType.AUTOMATIC_REPLY,
            trigger = trigger,
            automationService = automation,
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.UnsupportedCapability>(failure.error)
        assertEquals(ConnectorCapability.SEND_MESSAGES, (failure.error as ConnectorError.UnsupportedCapability).capability)
        assertEquals(0, source.uiSendCalls)
        assertEquals(0, source.sendCalls)
    }

    @Test
    fun `empty outbound allowlist denies before the UI sender and records a durable denial`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        assertTrue(connector.descriptor.capabilities.supports(ConnectorCapability.SEND_MESSAGES))
        val result = connector.sendMessage(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)
        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(0, source.sendCalls)
        assertEquals(listOf(OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals(1, notifications.size)
        assertEquals("NO_RULES_CONFIGURED", notifications.single().reason?.code)
    }

    @Test
    fun `reloaded deny policy is checked again immediately before the UI click`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("^slack://T-TEST/user/U-TESTER\$")),
        )
        val source = FakeSendSource(
            beforeAuthorization = {
                policy.reload(OutboundAllowlistConfig.missing())
            },
        ) { cmd ->
            ConnectorResult.Success(sentMessage(cmd.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val result = connector.sendMessage(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)
        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(0, source.sendCalls, "Provider send must not happen after the final policy re-check denies")
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED),
            records.map { it.outcome },
        )
        assertEquals(1, notifications.size)
    }

    @Test
    fun `allowlisted UI send is audited before and after the single provider result`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeSendSource { cmd ->
            ConnectorResult.Success(sentMessage(cmd.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("^slack://T-TEST/user/U-TESTER\$")),
            ),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val result = connector.sendMessage(command())

        val sent = assertIs<ConnectorResult.Success<SentMessage>>(result)
        assertEquals("Exact approved payload", sent.value.message.body)
        assertEquals(1, source.sendCalls)
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.SENT),
            records.map { it.outcome },
        )
        assertTrue(records.all { it.bodyDigest == REDACTED_BODY_DIGEST && it.bodyLength == 0 })
    }

    @Test
    fun `nonmatching destination can send once after operator approval with a valid allowlist`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("^slack://T-TEST/user/U-OTHER$")),
            ),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        assertTrue(connector.canPrepareManualApproval(command()))
        val result = connector.sendAfterOperatorApproval(command())

        val sent = assertIs<ConnectorResult.Success<SentMessage>>(result)
        assertEquals("Exact approved payload", sent.value.message.body)
        assertEquals(1, source.sendCalls)
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.SENT),
            records.map { it.outcome },
        )
        assertTrue(records.all { it.operationType == OutboundOperationType.MANUAL_OPERATOR_APPROVAL })
    }

    @Test
    fun `group direct message send stays unsupported when the sender does not advertise group support`() = runBlocking {
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val destination = MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId("C0D14PH3BG8"),
            displayName = "Sphinx Lab test group",
        )
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(
                    listOf("^slack://T-TEST/group/C0D14PH3BG8$"),
                ),
            ),
            audit = OutboundAuditRecorder { },
            notifier = OutboundDenialNotifier { },
        )

        val result = connector.sendMessage(
            SendMessageCommand(
                destination = destination,
                body = "Must stay unsent without a verified group composer",
                requestId = "group-dm-evidence-gate",
            ),
        )

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertIs<ConnectorError.UnsupportedCapability>(failure.error)
        assertEquals(0, source.uiSendCalls)
        assertEquals(0, source.sendCalls)
    }

    @Test
    fun `operator approval cannot bypass an empty allowlist`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        assertFalse(connector.canPrepareManualApproval(command()))
        val result = connector.sendAfterOperatorApproval(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("NO_RULES_CONFIGURED", assertIs<ConnectorError.OutboundDenied>(failure.error).reason)
        assertEquals(0, source.sendCalls)
        assertEquals(listOf(OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals(1, notifications.size)
        assertEquals(OutboundOperationType.MANUAL_OPERATOR_APPROVAL, records.single().operationType)
    }

    @Test
    fun `operator approval is rechecked at the final UI boundary after policy invalidation`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("^slack://T-TEST/user/U-OTHER$")),
        )
        val source = FakeSendSource(
            beforeAuthorization = {
                policy.reload(OutboundAllowlistConfig.missing())
            },
        ) { command ->
            ConnectorResult.Success(sentMessage(command.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val result = connector.sendAfterOperatorApproval(command())

        val failure = assertIs<ConnectorResult.Failure>(result)
        assertEquals("NO_RULES_CONFIGURED", assertIs<ConnectorError.OutboundDenied>(failure.error).reason)
        assertEquals(0, source.sendCalls)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals(1, notifications.size)
    }

    @Test
    fun `allowlisted channel send uses the exact workspace scoped channel address`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeSendSource { command ->
            ConnectorResult.Success(sentChannelMessage(command.body))
        }
        val connector = connector(
            source = source,
            sendMessagesEnabled = true,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(listOf("^slack://T-TEST/channel/C-TEST\$")),
            ),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )
        val command = SendMessageCommand(
            destination = MessagingDestination.Channel(
                workspace = workspace,
                conversationId = ConversationId("C-TEST"),
                displayName = "#general",
            ),
            body = "Exact approved channel payload",
            requestId = "manual-channel-allowlist-test",
        )

        val result = connector.sendMessage(command)

        val sent = assertIs<ConnectorResult.Success<SentMessage>>(result)
        assertEquals("Exact approved channel payload", sent.value.message.body)
        assertEquals("C-TEST", sent.value.message.reference.conversation.id.value)
        assertEquals(1, source.sendCalls)
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.SENT),
            records.map { it.outcome },
        )
        assertTrue(records.all { it.bodyDigest == REDACTED_BODY_DIGEST && it.bodyLength == 0 })
    }

    private fun connector(
        source: SlackSnapshotReader,
        sendMessagesEnabled: Boolean = true,
        policy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(),
        audit: OutboundAuditRecorder = OutboundAuditRecorder { },
        notifier: OutboundDenialNotifier = OutboundDenialNotifier { },
    ) = SlackMessagingConnector(
        source = source,
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        currentUserId = "U-OPERATOR",
        sendMessagesEnabled = sendMessagesEnabled,
        outboundPolicy = policy,
        outboundAuditRecorder = audit,
        outboundDenialNotifier = notifier,
    )

    private fun command() = SendMessageCommand(
        destination = MessagingDestination.User(workspace, UserId("U-TESTER"), "Tester"),
        body = "Exact approved payload",
        requestId = "manual-send-connector-test",
    )

    private fun sentChannelMessage(body: String) = SentMessage(
        NormalizedMessage(
            reference = MessageReference(
                ScopedConversationReference(
                    workspace = workspace,
                    id = ConversationId("C-TEST"),
                    kind = ConversationKind.PUBLIC_CHANNEL,
                ),
                MessageId("1795560000.123456"),
            ),
            author = UserReference(workspace, UserId("U-OPERATOR"), "Operator"),
            sentAt = Instant.parse("2026-11-24T12:00:00Z"),
            body = body,
        ),
    )

    private fun sentMessage(body: String) = SentMessage(
        NormalizedMessage(
            reference = MessageReference(
                ScopedConversationReference(
                    workspace = workspace,
                    id = ConversationId("D-TEST"),
                    kind = ConversationKind.DIRECT_MESSAGE,
                ),
                MessageId("1795560000.123456"),
            ),
            author = UserReference(workspace, UserId("U-OPERATOR"), "Operator"),
            sentAt = Instant.parse("2026-11-24T12:00:00Z"),
            body = body,
        ),
    )

    private class FakeSendSource(
        override var supportsManualSend: Boolean = true,
        private val beforeAuthorization: suspend () -> Unit = {},
        private val send: suspend (SendMessageCommand) -> ConnectorResult<SentMessage>,
    ) : SlackSnapshotReader, SlackUiMessageSender {
        var sendCalls: Int = 0
            private set
        var uiSendCalls: Int = 0
            private set

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()

        override suspend fun sendFromActiveConversation(
            command: SendMessageCommand,
            authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        ): ConnectorResult<SentMessage> {
            uiSendCalls++
            beforeAuthorization()
            authorizeImmediatelyBeforeClick()?.let { return ConnectorResult.Failure(it) }
            sendCalls++
            return send(command)
        }
    }
}
