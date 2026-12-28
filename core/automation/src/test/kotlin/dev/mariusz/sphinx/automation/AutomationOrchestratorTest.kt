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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
        return AutomationOrchestrator(policy, config, guardrailStore, CoroutineScope(Dispatchers.Default))
    }

    private fun trigger(
        eventId: String = "event-1",
        messageId: String = "1712345678.000100",
        authorId: String? = "U-SENDER",
        operatorUserId: String? = "U-CURRENT",
        threadRootMessageId: String? = null,
    ) = AutomationTriggerContext(
        eventId = eventId,
        messageId = messageId,
        authorId = authorId,
        operatorUserId = operatorUserId,
        conversationId = "C-TEST",
        ruleId = "test-trigger",
        ruleVersion = "1",
        threadRootMessageId = threadRootMessageId,
    )

    private fun destination(userId: String = "U-SENDER") =
        MessagingDestination.User(workspace, UserId(userId), "Sender")

    private fun groupDestination(conversationId: String) =
        MessagingDestination.GroupDirectMessage(
            workspace = workspace,
            conversationId = ConversationId(conversationId),
            displayName = "Group $conversationId",
        )

    @Test
    fun `missing and disabled switches deny automated operations`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(automaticReplies = AutomationConfig.FeatureToggle.DISABLED),
            allowlist = listOf("slack://T-TEST/user/U-SENDER$")
        )
        val decision = orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "hello", trigger())
        assertTrue(decision is AutomationDecision.Denied)
        assertEquals(DenialReason.AUTOMATION_DISABLED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `emergency disable overrides enabled feature switch`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(
                automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
                emergencyDisable = true,
            ),
            allowlist = listOf("slack://T-TEST/user/U-SENDER$")
        )
        val decision = orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "hello", trigger())
        assertEquals(DenialReason.EMERGENCY_DISABLED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `allowlist is mandatory for automatic sends`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(automaticReplies = AutomationConfig.FeatureToggle.ENABLED),
        )
        val decision = orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "hello", trigger())
        assertEquals(DenialReason.ALLOWLIST_DENIED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `operator-authored trigger is denied as a loop`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(automaticReplies = AutomationConfig.FeatureToggle.ENABLED),
            allowlist = listOf("slack://T-TEST/user/U-SENDER$")
        )
        val decision = orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY,
            destination(),
            "hello",
            trigger(authorId = "U-CURRENT"),
        )
        assertEquals(DenialReason.LOOP_DETECTED, (decision as AutomationDecision.Denied).reason)
    }

    @Test
    fun `rate limit and idempotency are reserved in one store operation`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(
                automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
                rateLimitPerDestination = AutomationConfig.RateLimitConfig(2, 60_000),
            ),
            allowlist = listOf("slack://T-TEST/user/U-SENDER$")
        )
        assertTrue(orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "first", trigger()).isAllowed())
        assertEquals(
            DenialReason.IDEMPOTENCY_VIOLATION,
            (orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "first", trigger()) as AutomationDecision.Denied).reason,
        )
        assertTrue(orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY, destination(), "second", trigger(eventId="event-2", messageId="1712345678.000200")
        ).isAllowed())
        assertEquals(
            DenialReason.RATE_LIMIT_EXCEEDED,
            (orchestrator.evaluate(
                AutomationType.AUTOMATIC_REPLY, destination(), "third", trigger(eventId="event-3", messageId="1712345678.000300")
            ) as AutomationDecision.Denied).reason,
        )
    }

    @Test
    fun `recorded outbound message is correlated and later echo is denied`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(automaticReplies = AutomationConfig.FeatureToggle.ENABLED),
            allowlist = listOf("slack://T-TEST/user/U-SENDER$")
        )
        val allowed = orchestrator.evaluate(AutomationType.AUTOMATIC_REPLY, destination(), "reply", trigger()) as AutomationDecision.Allowed
        orchestrator.recordSend(allowed.reservationId, "outbound-1", "U-CURRENT")
        val echo = orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY, destination(), "different body",
            trigger(eventId="event-echo", messageId="reply-2", authorId="U-CURRENT", threadRootMessageId="outbound-1"),
        )
        assertEquals(DenialReason.LOOP_DETECTED, (echo as AutomationDecision.Denied).reason)
    }

    @Test
    fun `group direct messages have independent canonical automation rate limit keys`() = runBlocking {
        val orchestrator = createOrchestrator(
            config = AutomationConfig(
                automaticReplies = AutomationConfig.FeatureToggle.ENABLED,
                rateLimitPerDestination = AutomationConfig.RateLimitConfig(1, 60_000),
                rateLimitPerConversation = AutomationConfig.RateLimitConfig(5, 60_000),
            ),
            allowlist = listOf("^slack://T-TEST/group/C-GROUP-[AB]$"),
        )

        val firstGroup = orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY,
            groupDestination("C-GROUP-A"),
            "first",
            trigger(eventId = "group-a-1", messageId = "1712345678.000401"),
        )
        assertTrue(firstGroup.isAllowed())

        val repeatedGroup = orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY,
            groupDestination("C-GROUP-A"),
            "second",
            trigger(eventId = "group-a-2", messageId = "1712345678.000402"),
        )
        assertEquals(
            DenialReason.RATE_LIMIT_EXCEEDED,
            (repeatedGroup as AutomationDecision.Denied).reason,
        )

        val differentGroup = orchestrator.evaluate(
            AutomationType.AUTOMATIC_REPLY,
            groupDestination("C-GROUP-B"),
            "independent",
            trigger(eventId = "group-b-1", messageId = "1712345678.000403"),
        )
        assertTrue(differentGroup.isAllowed())
    }

    private fun AutomationDecision.isAllowed() = this is AutomationDecision.Allowed
}
