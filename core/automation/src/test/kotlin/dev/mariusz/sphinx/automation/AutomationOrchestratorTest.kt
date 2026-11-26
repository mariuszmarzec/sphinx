package dev.mariusz.sphinx.automation

import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutomationOrchestratorTest {
    private val workspace = WorkspaceReference(
        provider = ProviderReference(id = ProviderId("slack")),
        id = WorkspaceId("T-TEST"),
    )

    private fun createOrchestrator(
        config: AutomationConfig = AutomationConfig(),
        allowlist: List<String> = emptyList(),
        clock: Clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
    ): AutomationOrchestrator {
        val allowlistConfig = if (allowlist.isEmpty()) {
            OutboundAllowlistConfig.missing()
        } else {
            OutboundAllowlistConfig(allowlist)
        }
        val policy = OutboundAuthorizationPolicy(allowlistConfig).also {
            it.reload(allowlistConfig)
        }
        val guardrailStore = FakeGuardrailStore(config)
        return AutomationOrchestrator(policy, config, guardrailStore, clock, CoroutineScope(Dispatchers.Default))
    }

    @Test
    fun `disabled automation denies all requests`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.DISABLED,
        )
        val orchestrator = createOrchestrator(config = config)

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        val decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.AUTOMATION_DISABLED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `enabled automation bypasses feature toggle check`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$"),
        )

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        val decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        assertTrue(decision is AutomationDecision.Allowed)
    }

    @Test
    fun `emergency disable overrides all other settings`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
            emergencyDisable = true,
        )
        val orchestrator = createOrchestrator(config = config)

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        val decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.EMERGENCY_DISABLED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `allowlist denial returns correct denial reason`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
        )
        val orchestrator = createOrchestrator(config = config)

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-UNKNOWN"),
            displayName = "Unknown",
        )

        val decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.ALLOWLIST_DENIED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `rate limit exceeded returns rate limit denial`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
            rateLimitPerDestination = AutomationConfig.RateLimitConfig(2, 60_000),
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$"),
        )

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        // First request should succeed
        var decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message 1",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)

        // Record the send
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message 1",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Second request should succeed
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message 2",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)

        // Record the send
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message 2",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Third request should be rate limited
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message 3",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.RATE_LIMIT_EXCEEDED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `idempotency prevents duplicate sends within window`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
            idempotencyWindowMillis = 300_000, // 5 minutes
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$"),
        )

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        // First request should succeed
        var decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)

        // Record the send (this is done after successful send)
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Same message should be rejected due to idempotency
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.IDEMPOTENCY_VIOLATION, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `different messages bypass idempotency check`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$"),
        )

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        // First message
        var decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "First message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "First message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Different message should be allowed
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Second message",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)
    }

    @Test
    fun `isEnabled returns correct status for each automation type`() {
        val config = AutomationConfig(
            automaticMessages = AutomationConfig.FeatureToggle.ENABLED,
            automaticReplies = AutomationConfig.FeatureToggle.DISABLED,
        )
        val orchestrator = createOrchestrator(config = config)

        assertTrue(orchestrator.isEnabled(AutomationType.AUTOMATIC_MESSAGE))
        assertFalse(orchestrator.isEnabled(AutomationType.AUTOMATIC_REPLY))
    }

    @Test
    fun `isEnabled returns false when emergency disable is active`() {
        val config = AutomationConfig(
            automaticMessages = AutomationConfig.FeatureToggle.ENABLED,
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
            emergencyDisable = true,
        )
        val orchestrator = createOrchestrator(config = config)

        assertFalse(orchestrator.isEnabled(AutomationType.AUTOMATIC_MESSAGE))
        assertFalse(orchestrator.isEnabled(AutomationType.AUTOMATIC_REPLY))
    }

    @Test
    fun `allowed decision includes trigger and version info`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$"),
        )

        val destination = MessagingDestination.User(
            workspace = workspace,
            userId = UserId("U-SENDER"),
            displayName = "Sender",
        )

        val decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = destination,
            conversationId = "C-TEST",
            messageBody = "Test message",
            triggerRuleId = "slack-trigger-reaction_added",
            triggerRuleVersion = "2",
        )

        assertTrue(decision is AutomationDecision.Allowed)
        val allowed = decision as AutomationDecision.Allowed
        assertEquals("slack-trigger-reaction_added", allowed.triggerRuleId)
        assertEquals("2", allowed.triggerRuleVersion)
    }

    @Test
    fun `conversation rate limit enforces total messages per conversation`() = runBlocking {
        val config = AutomationConfig(
            automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
            rateLimitPerConversation = AutomationConfig.RateLimitConfig(2, 60_000),
        )
        val orchestrator = createOrchestrator(
            config = config,
            allowlist = listOf("slack://T-TEST/user/U-SENDER$", "slack://T-TEST/channel/C-TEST$", "slack://T-TEST/user/U-OTHER$"),
        )

        // Message to user - allowed
        var decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = MessagingDestination.User(workspace, UserId("U-SENDER"), "Sender"),
            conversationId = "C-TEST",
            messageBody = "Msg 1",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = MessagingDestination.User(workspace, UserId("U-SENDER"), "Sender"),
            conversationId = "C-TEST",
            messageBody = "Msg 1",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Message to channel in same conversation - allowed (count: 2)
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = MessagingDestination.Channel(workspace, ConversationId("C-TEST"), "Channel"),
            conversationId = "C-TEST",
            messageBody = "Msg 2",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Allowed)
        orchestrator.recordSend(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = MessagingDestination.Channel(workspace, ConversationId("C-TEST"), "Channel"),
            conversationId = "C-TEST",
            messageBody = "Msg 2",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )

        // Third message in same conversation should be rate limited
        decision = orchestrator.evaluate(
            type = AutomationType.AUTOMATIC_REPLY,
            destination = MessagingDestination.User(workspace, UserId("U-OTHER"), "Other"),
            conversationId = "C-TEST",
            messageBody = "Msg 3",
            triggerRuleId = "test-trigger",
            triggerRuleVersion = "1",
        )
        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.RATE_LIMIT_EXCEEDED, (decision as AutomationDecision.Denied).reason)
    }
}