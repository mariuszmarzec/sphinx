package dev.mariusz.sphinx.connectors.slack

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackThreadReplyPostSendVerifierTest {
    private val conversationId = "C1234567"
    private val rootMessageTs = "1794935736.924989"
    private val operatorUserId = "U1234567"
    private val exactBody = "The deployment check is complete."
    private val baselineTime = Instant.parse("2026-12-18T18:00:00Z")
    private val afterTime = baselineTime.plusSeconds(2)
    private val baselineReplyId = "1794936841.942579"
    private val newReplyId = "1794937000.000001"

    @Test
    fun `verifies exact new reply under the exact root from the operator`() {
        val result = verify(after = snapshot(afterTime, reply(newReplyId, operatorUserId, exactBody)))

        assertEquals(SlackThreadReplyPostSendVerificationStatus.VERIFIED, result.status)
        assertTrue(result.isVerified)
        assertEquals(newReplyId, result.verifiedReplyMessageId)
        assertEquals("https://sphinx-lab.slack.com/archives/$conversationId/p1794937000000001", result.verifiedReplyPermalink)
    }

    @Test
    fun `verifies the first reply in a thread with no existing replies`() {
        val baseline = snapshot(baselineTime, latestReply = null)
        val result = verify(
            baseline = baseline,
            after = snapshot(afterTime, reply(newReplyId, operatorUserId, exactBody)),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.VERIFIED, result.status)
        assertTrue(result.isVerified)
        assertEquals(newReplyId, result.verifiedReplyMessageId)
    }

    @Test
    fun `rejects a reply timestamp that is not newer than the root of an empty thread`() {
        val baseline = snapshot(baselineTime, latestReply = null)
        val result = verify(
            baseline = baseline,
            after = snapshot(afterTime, reply(rootMessageTs, operatorUserId, exactBody)),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_NOT_NEW, result.status)
        assertFalse(result.isVerified)
    }

    @Test
    fun `rejects a missing baseline root`() {
        val result = verify(baselineRootObservationCount = 0)

        assertEquals(SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_MISSING, result.status)
        assertFalse(result.isVerified)
    }

    @Test
    fun `rejects duplicate baseline root observations`() {
        val result = verify(baselineRootObservationCount = 2)

        assertEquals(SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_AMBIGUOUS, result.status)
    }

    @Test
    fun `rejects a missing post-send root`() {
        val result = verify(afterRootObservationCount = 0)

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_MISSING, result.status)
    }

    @Test
    fun `rejects duplicate post-send root observations`() {
        val result = verify(afterRootObservationCount = 2)

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_AMBIGUOUS, result.status)
    }

    @Test
    fun `rejects a post-send snapshot that is not newer than the baseline`() {
        val result = verify(
            after = snapshot(baselineTime, reply(newReplyId, operatorUserId, exactBody)),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_SNAPSHOT_NOT_FRESH, result.status)
    }

    @Test
    fun `does not accept an unchanged latest reply as a newly sent reply`() {
        val result = verify(
            after = snapshot(afterTime, reply(baselineReplyId, operatorUserId, exactBody)),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_NOT_NEW, result.status)
    }

    @Test
    fun `does not accept a reply from another author`() {
        val result = verify(
            after = snapshot(afterTime, reply(newReplyId, "U7654321", exactBody)),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_AUTHOR_MISMATCH, result.status)
    }

    @Test
    fun `does not accept a body that differs by even one character`() {
        val result = verify(
            after = snapshot(afterTime, reply(newReplyId, operatorUserId, "$exactBody ")),
        )

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_BODY_MISMATCH, result.status)
    }

    @Test
    fun `a reply appearing under another root does not verify the requested thread`() {
        val wrongThread = SlackThreadListEntrySnapshot(
            conversationId = conversationId,
            conversationName = "engineering",
            rootMessageTs = "1794935682.674949",
            latestReply = reply(newReplyId, operatorUserId, exactBody),
        )
        val latestReplyInRequestedThread = reply(
            "1794936999.000001",
            "U1234568",
            "A different new reply in the requested thread",
        )
        val after = snapshot(afterTime, latestReplyInRequestedThread)
            .copy(entries = snapshot(afterTime, latestReplyInRequestedThread).entries + wrongThread)

        val result = verify(after = after)

        assertEquals(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_AUTHOR_MISMATCH, result.status)
        assertFalse(result.isVerified)
    }

    @Test
    fun `invalid expected identities are rejected before snapshot inspection`() {
        val result = verify(conversationId = "not-a-slack-channel")

        assertEquals(SlackThreadReplyPostSendVerificationStatus.INVALID_EXPECTED_TARGET, result.status)
    }

    private fun verify(
        conversationId: String = this.conversationId,
        baselineRootObservationCount: Int = 1,
        afterRootObservationCount: Int = 1,
        baseline: SlackThreadsViewSnapshot = snapshot(baselineTime, reply(baselineReplyId, "U1234568", "Earlier reply")),
        after: SlackThreadsViewSnapshot = snapshot(afterTime, reply(newReplyId, operatorUserId, exactBody)),
    ) = SlackThreadReplyPostSendVerifier.verify(
        conversationId = conversationId,
        rootMessageTs = rootMessageTs,
        operatorUserId = operatorUserId,
        exactBody = exactBody,
        baseline = baseline,
        baselineRootObservationCount = baselineRootObservationCount,
        after = after,
        afterRootObservationCount = afterRootObservationCount,
    )

    private fun snapshot(
        capturedAt: Instant,
        latestReply: SlackThreadMessageSnapshot?,
    ) = SlackThreadsViewSnapshot(
        capturedAt = capturedAt,
        entries = listOf(
            SlackThreadListEntrySnapshot(
                conversationId = conversationId,
                conversationName = "engineering",
                rootMessageTs = rootMessageTs,
                latestReply = latestReply,
            ),
        ),
    )

    private fun reply(
        id: String,
        senderId: String,
        text: String,
    ) = SlackThreadMessageSnapshot(
        messageId = id,
        senderId = senderId,
        senderName = null,
        sentAt = null,
        text = text,
        permalink = "https://sphinx-lab.slack.com/archives/$conversationId/p" + id.replace(".", ""),
    )
}
