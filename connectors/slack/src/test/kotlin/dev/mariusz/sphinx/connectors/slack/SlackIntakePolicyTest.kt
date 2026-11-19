package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConversationKind
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SlackIntakePolicyTest {
    private val settings = SlackIntakeSettings(currentUserId = "U-CURRENT")
    private val policy = SlackIntakePolicy(settings)

    @Test
    fun `incoming direct messages are candidates`() {
        assertEquals(SlackTriggerType.DIRECT_MESSAGE, policy.classify(message(kind = ConversationKind.DIRECT_MESSAGE)))
    }

    @Test
    fun `incoming group direct messages are candidates`() {
        assertEquals(SlackTriggerType.DIRECT_MESSAGE, policy.classify(message(kind = ConversationKind.GROUP_DIRECT_MESSAGE)))
    }

    @Test
    fun `channel message mentioning configured user is candidate`() {
        assertEquals(
            SlackTriggerType.USER_MENTION,
            policy.classify(message(mentionedUserIds = setOf("U-CURRENT"))),
        )
    }

    @Test
    fun `here mention remains a candidate for downstream Manul decision`() {
        assertEquals(
            SlackTriggerType.HERE_MENTION,
            policy.classify(message(hasHereMention = true)),
        )
    }

    @Test
    fun `actionable here mention is included in personal reads`() {
        assertEquals(
            SlackTriggerType.HERE_MENTION,
            policy.classifyForPersonalRead(
                message(hasHereMention = true, text = "@here please review the release plan."),
            ),
        )
    }

    @Test
    fun `FYI and no action @here broadcasts are excluded from personal actions`() {
        val broadcast = message(
            hasHereMention = true,
            text = "@here FYI, for visibility only. No action required.",
        )
        assertEquals(SlackTriggerType.HERE_MENTION, policy.classify(broadcast))
        assertNull(policy.classifyForPersonalRead(broadcast))
    }

    @Test
    fun `ordinary channel messages are ignored`() {
        assertNull(policy.classify(message()))
    }

    @Test
    fun `messages authored by configured user are ignored`() {
        assertNull(policy.classify(message(senderId = "U-CURRENT", kind = ConversationKind.DIRECT_MESSAGE)))
    }

    private fun message(
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        senderId: String = "U-OTHER",
        mentionedUserIds: Set<String> = emptySet(),
        hasHereMention: Boolean = false,
        text: String = "Hello",
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Lab",
        workspaceUrl = "https://app.slack.com/client/T-TEST",
        conversationId = "C-TEST",
        conversationName = "general",
        conversationKind = kind,
        messageTs = "100.200",
        senderId = senderId,
        senderDisplayName = "Tester",
        senderUsername = "tester",
        text = text,
        sentAt = Instant.parse("2026-01-01T00:00:00Z"),
        collectedAt = Instant.parse("2026-01-01T00:00:01Z"),
        permalink = "https://app.slack.com/client/T-TEST/C-TEST/p100200",
        threadRootTs = null,
        threadContextText = null,
        threadMessages = emptyList(),
        mentionedUserIds = mentionedUserIds,
        hasHereMention = hasHereMention,
        attachments = emptyList(),
    )
}
