package dev.mariusz.sphinx.connectors.slack

/**
 * Fail-closed outcome for verifying a newly posted reply in the global Threads view.
 *
 * VERIFIED means the exact target root was observed once before and after the
 * operation, the post-send snapshot is newer, and its latest grouped reply has
 * the exact requested body, the operator as author, and a timestamp newer than
 * the previous latest reply. This is a post-condition check, not permission to
 * send and not proof that the provider click itself was causal.
 */
internal enum class SlackThreadReplyPostSendVerificationStatus {
    VERIFIED,
    INVALID_EXPECTED_TARGET,
    BASELINE_ROOT_MISSING,
    BASELINE_ROOT_AMBIGUOUS,
    BASELINE_LATEST_REPLY_UNAVAILABLE,
    AFTER_SNAPSHOT_NOT_FRESH,
    AFTER_ROOT_MISSING,
    AFTER_ROOT_AMBIGUOUS,
    AFTER_LATEST_REPLY_MISSING,
    AFTER_REPLY_ID_INVALID,
    AFTER_REPLY_NOT_NEW,
    AFTER_REPLY_AUTHOR_MISMATCH,
    AFTER_REPLY_BODY_MISMATCH,
}

/** Minimal result metadata; message body and user-facing labels are not copied into diagnostics. */
internal data class SlackThreadReplyPostSendVerification(
    val status: SlackThreadReplyPostSendVerificationStatus,
    val verifiedReplyMessageId: String? = null,
    val verifiedReplyPermalink: String? = null,
) {
    val isVerified: Boolean
        get() = status == SlackThreadReplyPostSendVerificationStatus.VERIFIED
}

/**
 * Verifies the post-send state using two passive snapshots of the same global
 * Threads view. The caller must take both snapshots while holding the same
 * browser-profile lock as the UI operation and must supply raw root observation
 * counts from the DOM reader before its display-only deduplication.
 *
 * This verifier deliberately requires a known pre-send latest reply. When the
 * baseline cannot establish a timestamp floor, an old or concurrent message
 * could be mistaken for the reply just sent; that state remains unverified.
 * A failed/ambiguous result must never trigger an automatic retry.
 */
internal object SlackThreadReplyPostSendVerifier {
    private val slackConversationId = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val slackTimestamp = Regex("^\\d{10}\\.\\d{6}$")
    private val slackUserId = Regex("^U[A-Z0-9]{6,30}$")

    fun verify(
        conversationId: String,
        rootMessageTs: String,
        operatorUserId: String,
        exactBody: String,
        baseline: SlackThreadsViewSnapshot,
        baselineRootObservationCount: Int,
        after: SlackThreadsViewSnapshot,
        afterRootObservationCount: Int,
    ): SlackThreadReplyPostSendVerification {
        if (!slackConversationId.matches(conversationId) ||
            !slackTimestamp.matches(rootMessageTs) ||
            !slackUserId.matches(operatorUserId) ||
            exactBody.isBlank() ||
            baselineRootObservationCount < 0 ||
            afterRootObservationCount < 0
        ) {
            return result(SlackThreadReplyPostSendVerificationStatus.INVALID_EXPECTED_TARGET)
        }

        when (baselineRootObservationCount) {
            0 -> return result(SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_MISSING)
            1 -> Unit
            else -> return result(SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_AMBIGUOUS)
        }
        val baselineRoot = baseline.entries.filter {
            it.conversationId == conversationId && it.rootMessageTs == rootMessageTs
        }.singleOrNull() ?: return result(
            if (baseline.entries.any { it.conversationId == conversationId && it.rootMessageTs == rootMessageTs }) {
                SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_AMBIGUOUS
            } else {
                SlackThreadReplyPostSendVerificationStatus.BASELINE_ROOT_MISSING
            },
        )

        // A brand-new thread legitimately has no latest reply yet. In that case the
        // root timestamp is the lower bound for any reply. Existing threads use their
        // latest observed reply timestamp as the stronger floor.
        val baselineLatestReplyId = baselineRoot.latestReply?.messageId
        val baselineLatestReplyTimestamp = if (baselineLatestReplyId == null) {
            rootMessageTs.toBigDecimalOrNull()
                ?: return result(SlackThreadReplyPostSendVerificationStatus.BASELINE_LATEST_REPLY_UNAVAILABLE)
        } else {
            baselineLatestReplyId.takeIf(slackTimestamp::matches)
                ?.toBigDecimalOrNull()
                ?: return result(SlackThreadReplyPostSendVerificationStatus.BASELINE_LATEST_REPLY_UNAVAILABLE)
        }

        if (!after.capturedAt.isAfter(baseline.capturedAt)) {
            return result(SlackThreadReplyPostSendVerificationStatus.AFTER_SNAPSHOT_NOT_FRESH)
        }
        when (afterRootObservationCount) {
            0 -> return result(SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_MISSING)
            1 -> Unit
            else -> return result(SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_AMBIGUOUS)
        }

        val afterRoot = after.entries.filter {
            it.conversationId == conversationId && it.rootMessageTs == rootMessageTs
        }.singleOrNull() ?: return result(
            if (after.entries.any { it.conversationId == conversationId && it.rootMessageTs == rootMessageTs }) {
                SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_AMBIGUOUS
            } else {
                SlackThreadReplyPostSendVerificationStatus.AFTER_ROOT_MISSING
            },
        )
        val reply = afterRoot.latestReply
            ?: return result(SlackThreadReplyPostSendVerificationStatus.AFTER_LATEST_REPLY_MISSING)
        val replyId = reply.messageId
            ?.takeIf(slackTimestamp::matches)
            ?: return result(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_ID_INVALID)
        val replyTimestamp = replyId.toBigDecimalOrNull()
            ?: return result(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_ID_INVALID)

        // The global Threads DOM reader groups each reply under its validated root.
        // Requiring a strictly newer latest reply prevents a pre-existing duplicate
        // body from being accepted as evidence of this operation.
        if (replyTimestamp <= baselineLatestReplyTimestamp ||
            replyId in baselineRoot.observedReplyMessageIds
        ) {
            return result(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_NOT_NEW)
        }
        if (reply.senderId != operatorUserId) {
            return result(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_AUTHOR_MISMATCH)
        }
        if (reply.text != exactBody) {
            return result(SlackThreadReplyPostSendVerificationStatus.AFTER_REPLY_BODY_MISMATCH)
        }

        return SlackThreadReplyPostSendVerification(
            status = SlackThreadReplyPostSendVerificationStatus.VERIFIED,
            verifiedReplyMessageId = replyId,
            verifiedReplyPermalink = reply.permalink,
        )
    }

    private fun result(status: SlackThreadReplyPostSendVerificationStatus) =
        SlackThreadReplyPostSendVerification(status = status)
}
