package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.security.SlackNameAllowlistRule
import dev.mariusz.sphinx.security.SlackNameDestinationKind
import dev.mariusz.sphinx.security.REDACTED_BODY_DIGEST
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SlackMessagingConnectorReactionTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(ProviderId("slack"), "Slack"),
        id = WorkspaceId("T123456"),
        displayName = "Sphinx Test",
    )

    @Test
    fun `reaction capability stays unavailable when the UI source does not support reactions`() = runBlocking {
        val source = FakeReactionSource(supportsEmojiReactions = false)
        val connector = connector(source)

        assertFalse(connector.descriptor.capabilities.supports(ConnectorCapability.MODIFY_EMOJI_REACTIONS))
        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(command()))
        assertIs<ConnectorError.UnsupportedCapability>(failure.error)
        assertEquals(0, source.uiCalls)
        assertEquals(0, source.providerCalls)
    }

    @Test
    fun `empty outbound allowlist denies before entering the reaction UI source and records notification`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val source = FakeReactionSource()
        val connector = connector(
            source = source,
            policy = OutboundAuthorizationPolicy(),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(command()))
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)

        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(0, source.identityResolutionCalls, "A deny-all policy must not resolve provider metadata or touch the Slack UI")
        assertEquals(0, source.uiCalls, "A deny-all policy must stop before touching the Slack UI")
        assertEquals(0, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals(OutboundOperationType.EMOJI_REACTION_ADD, records.single().operationType)
        assertEquals("1794935736.924989", records.single().providerMessageId)
        assertEquals(1, notifications.size)
        assertEquals("1794935736.924989", notifications.single().providerMessageId)
    }

    @Test
    fun `group DM reaction is authorized by exact group conversation not a member user`() = runBlocking {
        val groupConversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C0D14PH3BG8"),
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
        )
        val target = EmojiReactionCommand(
            message = MessageReference(groupConversation, MessageId("1798313796.826799")),
            emoji = "smile",
            action = EmojiReactionAction.ADD,
            requestId = "group-dm-reaction-canonical-test",
        )
        val groupDestination = MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId("C0D14PH3BG8"),
        )
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeReactionSource(
            authorizationDestination = groupDestination,
            liveAuthorizationDestination = groupDestination,
        )
        val connector = connector(
            source = source,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(
                    listOf("^slack://T123456/group/C0D14PH3BG8$"),
                ),
            ),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
            connector.modifyReaction(target),
        )

        assertEquals(target.message, success.value.message)
        assertTrue(success.value.changed)
        assertEquals(1, source.uiCalls)
        assertEquals(1, source.providerCalls)
        assertTrue(records.all { it.destinationId == "C0D14PH3BG8" })
        assertTrue(records.all { it.providerMessageId == "1798313796.826799" })
        assertTrue(records.all { it.operationType == OutboundOperationType.EMOJI_REACTION_ADD })
    }

    @Test
    fun `group DM display-name rule authorizes exact group and preserves thread root in audit`() = runBlocking {
        val groupConversation = ScopedConversationReference(
            workspace = workspace,
            id = ConversationId("C0D14PH3BG8"),
            kind = ConversationKind.GROUP_DIRECT_MESSAGE,
        )
        val target = EmojiReactionCommand(
            message = MessageReference(groupConversation, MessageId("1798313796.826799")),
            emoji = "smile",
            action = EmojiReactionAction.ADD,
            requestId = "group-dm-display-name-reaction-test",
            threadRootMessageId = "1798313790.123456",
        )
        val groupDestination = MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId("C0D14PH3BG8"),
            displayName = "MarcuTester, Mariusz",
        )
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeReactionSource(
            authorizationDestination = groupDestination,
            liveAuthorizationDestination = groupDestination,
        )
        val connector = connector(
            source = source,
            policy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(
                    slackNameRules = listOf(
                        SlackNameAllowlistRule(
                            "T123456",
                            SlackNameDestinationKind.GROUP_DIRECT_MESSAGE,
                            "(?i)^marcutester, mariusz$",
                        ),
                    ),
                ),
            ),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(connector.modifyReaction(target))

        assertEquals(target.message, success.value.message)
        assertEquals(1, source.providerCalls)
        assertTrue(records.all { it.destinationKind == "group" })
        assertTrue(records.all { it.destinationId == "C0D14PH3BG8" })
        assertTrue(records.all { it.threadRootMessageId == "1798313790.123456" })
        assertTrue(records.all { it.providerMessageId == "1798313796.826799" })
    }

    @Test
    fun `allowlisted reaction preserves the exact target in pre and post provider audit records`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val source = FakeReactionSource()
        val connector = connector(
            source = source,
            policy = allowChannelPolicy(),
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )
        val target = command().copy(threadRootMessageId = "1795560000.654321")

        val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(
            connector.modifyReaction(target),
        )

        assertEquals(target.message, success.value.message)
        assertEquals("thumbsup", success.value.emoji)
        assertEquals(EmojiReactionAction.ADD, success.value.action)
        assertTrue(success.value.changed)
        assertEquals("added", success.value.postActionState)
        assertEquals(1, source.uiCalls)
        assertEquals(1, source.providerCalls)
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.ALLOWED),
            records.map { it.outcome },
        )
        assertTrue(records.all { it.operationType == OutboundOperationType.EMOJI_REACTION_ADD })
        assertTrue(
            records.all { it.providerMessageId == target.message.id.value },
            "Both the authorization and final result audit rows must retain the exact target message ID",
        )
        assertTrue(records.all { it.threadRootMessageId == target.threadRootMessageId })
        assertTrue(records.all { it.bodyDigest == REDACTED_BODY_DIGEST && it.bodyLength == 0 })
    }

    @Test
    fun `slack channel name allowlist authorizes reaction while audit remains bound to conversation id`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val destination = MessagingDestination.Channel(
            workspace = workspace,
            conversationId = ConversationId("C123456"),
            channelName = "ventures-engineer-android",
        )
        val source = FakeReactionSource(authorizationDestination = destination)
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
                ),
            ),
        )
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(connector.modifyReaction(command()))

        assertTrue(success.value.changed)
        assertEquals(1, source.identityResolutionCalls, "Name rules require one provider identity resolution")
        assertEquals(1, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.ALLOWED), records.map { it.outcome })
        assertTrue(records.all { it.destinationId == "C123456" })
        assertTrue(records.all { it.providerMessageId == "1794935736.924989" })
    }

    @Test
    fun `reaction is denied when the live channel identity changes during authorization audit`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val originalDestination = MessagingDestination.Channel(
            workspace = workspace,
            conversationId = ConversationId("C123456"),
            channelName = "ventures-engineer-android",
        )
        val renamedDestination = originalDestination.copy(channelName = "ventures-engineer-ios")
        val source = FakeReactionSource(
            authorizationDestination = originalDestination,
            liveAuthorizationDestination = renamedDestination,
        )
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                slackNameRules = listOf(
                    SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
                ),
            ),
        )
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(command()))
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)

        assertEquals("TARGET_IDENTITY_CHANGED", denied.reason)
        assertEquals(0, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals("TARGET_IDENTITY_CHANGED", records.last().reason?.code)
        assertEquals(1, notifications.size)
    }

    @Test
    fun `policy reloaded during the suspending audit denies name authorized reaction before UI preparation`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val policy = allowNameChannelPolicy()
        val destination = MessagingDestination.Channel(workspace, ConversationId("C123456"), channelName = "ventures-engineer-android")
        val source = FakeReactionSource(authorizationDestination = destination)
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { record ->
                records += record
                if (record.outcome == OutboundOutcome.ALLOWED) policy.reload(OutboundAllowlistConfig.missing())
            },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(command()))
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)

        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(0, source.uiCalls, "The shared gate must re-evaluate the exact resolved name after the audit suspension")
        assertEquals(0, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals(1, notifications.size)
    }

    @Test
    fun `policy reloaded to deny during UI preparation blocks the final reaction click`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val notifications = mutableListOf<OutboundAuditRecord>()
        val policy = allowNameChannelPolicy()
        val destination = MessagingDestination.Channel(
            workspace = workspace,
            conversationId = ConversationId("C123456"),
            channelName = "ventures-engineer-android",
        )
        val source = FakeReactionSource(
            beforeAuthorization = {
                policy.reload(OutboundAllowlistConfig.missing())
            },
            authorizationDestination = destination,
        )
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { notifications += it },
        )

        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(command()))
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)

        assertEquals("NO_RULES_CONFIGURED", denied.reason)
        assertEquals(1, source.uiCalls, "The active UI adapter may prepare the exact target before the final policy check")
        assertEquals(0, source.providerCalls, "The final policy check must run immediately before the single provider-side click")
        assertEquals(
            listOf(OutboundOutcome.ALLOWED, OutboundOutcome.DENIED),
            records.map { it.outcome },
        )
        assertTrue(records.all { it.operationType == OutboundOperationType.EMOJI_REACTION_ADD })
        assertEquals("1794935736.924989", records.last().providerMessageId)
        assertEquals(1, notifications.size)
        assertEquals("NO_RULES_CONFIGURED", notifications.single().reason?.code)
    }

    @Test
    fun `one to one DM reaction uses the same canonical peer policy as a message send`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val peer = MessagingDestination.User(
            workspace = workspace,
            userId = dev.mariusz.sphinx.domain.UserId("U123456"),
        )
        val source = FakeReactionSource(authorizationDestination = peer)
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/user/U123456$"),
            ),
        )
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val target = directMessageCommand()
        val success = assertIs<ConnectorResult.Success<EmojiReactionResult>>(connector.modifyReaction(target))

        assertEquals(target.message, success.value.message)
        assertEquals(1, source.identityResolutionCalls, "A configured DM policy requires resolving the exact peer")
        assertEquals(1, source.uiCalls)
        assertEquals(1, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.ALLOWED, OutboundOutcome.ALLOWED), records.map { it.outcome })
        assertTrue(
            records.all { it.destinationId == "D123456" },
            "Audit must continue to identify the exact DM conversation rather than replacing it with the peer ID",
        )
        assertTrue(records.all { it.providerMessageId == target.message.id.value })
    }

    @Test
    fun `DM reaction cannot be authorized by a conversation ID rule instead of the peer user ID`() = runBlocking {
        val records = mutableListOf<OutboundAuditRecord>()
        val peer = MessagingDestination.User(
            workspace = workspace,
            userId = dev.mariusz.sphinx.domain.UserId("U123456"),
            username = "buildbot-release",
        )
        val source = FakeReactionSource(authorizationDestination = peer)
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(
                rules = listOf("^slack://T123456/user/D123456$"),
            ),
        )
        val connector = connector(
            source = source,
            policy = policy,
            audit = OutboundAuditRecorder { records += it },
            notifier = OutboundDenialNotifier { },
        )

        val failure = assertIs<ConnectorResult.Failure>(connector.modifyReaction(directMessageCommand()))
        val denied = assertIs<ConnectorError.OutboundDenied>(failure.error)

        assertEquals("NO_MATCH", denied.reason)
        assertEquals(1, source.identityResolutionCalls)
        assertEquals(0, source.uiCalls, "Denied peer identity must stop before reaction UI preparation")
        assertEquals(0, source.providerCalls)
        assertEquals(listOf(OutboundOutcome.DENIED), records.map { it.outcome })
        assertEquals("D123456", records.single().destinationId, "Denial audit retains the conversation identity")
    }

    private fun connector(
        source: SlackSnapshotReader,
        policy: OutboundAuthorizationPolicy = OutboundAuthorizationPolicy(),
        audit: OutboundAuditRecorder = OutboundAuditRecorder.NoOp,
        notifier: OutboundDenialNotifier = OutboundDenialNotifier.NoOp,
    ) = SlackMessagingConnector(
        source = source,
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://app.slack.com/client/T123456",
        currentUserId = "U-OPERATOR",
        outboundPolicy = policy,
        outboundAuditRecorder = audit,
        outboundDenialNotifier = notifier,
    )

    private fun allowNameChannelPolicy() = OutboundAuthorizationPolicy(
        OutboundAllowlistConfig(
            slackNameRules = listOf(
                SlackNameAllowlistRule("T123456", SlackNameDestinationKind.CHANNEL, "^ventures-engineer-.*$"),
            ),
        ),
    )

    private fun allowChannelPolicy() = OutboundAuthorizationPolicy(
        OutboundAllowlistConfig(listOf("^slack://T123456/channel/C123456\$")),
    )

    private fun command(
        action: EmojiReactionAction = EmojiReactionAction.ADD,
    ) = EmojiReactionCommand(
        message = MessageReference(
            conversation = ScopedConversationReference(
                workspace = workspace,
                id = ConversationId("C123456"),
                kind = ConversationKind.PUBLIC_CHANNEL,
            ),
            id = MessageId("1794935736.924989"),
        ),
        emoji = "thumbsup",
        action = action,
        requestId = "reaction-connector-test",
    )

    private fun directMessageCommand() = EmojiReactionCommand(
        message = MessageReference(
            conversation = ScopedConversationReference(
                workspace = workspace,
                id = ConversationId("D123456"),
                kind = ConversationKind.DIRECT_MESSAGE,
            ),
            id = MessageId("1794935736.924989"),
        ),
        emoji = "thumbsup",
        action = EmojiReactionAction.ADD,
        requestId = "reaction-dm-policy-test",
    )

    private class FakeReactionSource(
        override val supportsEmojiReactions: Boolean = true,
        private val beforeAuthorization: suspend () -> Unit = {},
        private val authorizationDestination: MessagingDestination? = null,
        private val liveAuthorizationDestination: MessagingDestination? = authorizationDestination,
    ) : SlackSnapshotReader, SlackUiEmojiReactionSource {
        var uiCalls: Int = 0
            private set
        var providerCalls: Int = 0
            private set
        var identityResolutionCalls: Int = 0
            private set

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> = emptyList()

        override suspend fun resolveReactionAuthorizationDestination(
            command: EmojiReactionCommand,
        ): MessagingDestination? {
            identityResolutionCalls++
            return authorizationDestination
        }

        override suspend fun modifyReactionFromActiveConversation(
            command: EmojiReactionCommand,
            authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        ): ConnectorResult<EmojiReactionResult> =
            performReaction(command, authorizeImmediatelyBeforeClick)

        override suspend fun modifyReactionFromActiveConversation(
            command: EmojiReactionCommand,
            expectedAuthorizationDestination: MessagingDestination?,
            authorizeImmediatelyBeforeClick: suspend (MessagingDestination?) -> ConnectorError?,
        ): ConnectorResult<EmojiReactionResult> =
            performReaction(command) {
                authorizeImmediatelyBeforeClick(liveAuthorizationDestination)
            }

        private suspend fun performReaction(
            command: EmojiReactionCommand,
            authorize: suspend () -> ConnectorError?,
        ): ConnectorResult<EmojiReactionResult> {
            uiCalls++
            beforeAuthorization()
            authorize()?.let { return ConnectorResult.Failure(it) }
            providerCalls++
            return ConnectorResult.Success(
                EmojiReactionResult(
                    message = command.message,
                    emoji = command.emoji,
                    action = command.action,
                    changed = true,
                    postActionState = if (command.action == EmojiReactionAction.ADD) "added" else "removed",
                ),
            )
        }
    }
}