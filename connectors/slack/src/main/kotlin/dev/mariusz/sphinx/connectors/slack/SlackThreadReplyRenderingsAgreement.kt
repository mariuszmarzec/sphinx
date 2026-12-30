package dev.mariusz.sphinx.connectors.slack

/**
 * Exact, non-content-bearing outcomes for comparing Slack's mirrored thread composers.
 *
 * The editor draft is inspected only in memory. None of these statuses contains
 * the draft text or any user-facing message content.
 */
internal enum class SlackThreadReplyRenderingsAgreementStatus {
    AGREED,
    RENDERING_SET_INVALID,
    EDITOR_VALUE_UNAVAILABLE,
    COMPOSER_NOT_EMPTY,
    COMPOSER_DRAFT_MISMATCH,
    MIRRORED_DRAFT_MISMATCH,
    SEND_CONTROL_STATE_UNREADABLE,
    MIRRORED_SEND_CONTROL_STATE_MISMATCH,
    MIRRORED_SEND_READINESS_MISMATCH,
    SEND_CONTROL_READY_WHILE_COMPOSER_EMPTY,
    SEND_CONTROL_DISABLED_AFTER_DRAFT,
}

/** Transient DOM facts used only for the in-memory composer agreement check. */
internal data class SlackThreadReplyRenderingState(
    val draft: String?,
    val ariaDisabled: String?,
    val nativeDisabled: Boolean,
    val playwrightEnabled: Boolean,
    val sendReady: Boolean,
)

internal object SlackThreadReplyRenderingsAgreementValidator {
    fun evaluate(
        states: List<SlackThreadReplyRenderingState>,
        expectedBody: String,
        expectSendEnabled: Boolean?,
    ): SlackThreadReplyRenderingsAgreementStatus {
        if (states.isEmpty()) return SlackThreadReplyRenderingsAgreementStatus.RENDERING_SET_INVALID
        if (states.any { it.draft == null }) {
            return SlackThreadReplyRenderingsAgreementStatus.EDITOR_VALUE_UNAVAILABLE
        }

        // Chromium may expose an empty contenteditable as whitespace/newline in innerText.
        // Normalize only the empty-state comparison; non-empty message bodies remain byte-exact.
        val drafts = states.map { requireNotNull(it.draft) }
        val comparableDrafts = if (expectedBody.isEmpty()) {
            drafts.map { if (it.isBlank()) "" else it }
        } else {
            drafts
        }
        if (comparableDrafts.distinct().size > 1) {
            return SlackThreadReplyRenderingsAgreementStatus.MIRRORED_DRAFT_MISMATCH
        }
        if (comparableDrafts.any { it != expectedBody }) {
            return if (expectedBody.isEmpty()) {
                SlackThreadReplyRenderingsAgreementStatus.COMPOSER_NOT_EMPTY
            } else {
                SlackThreadReplyRenderingsAgreementStatus.COMPOSER_DRAFT_MISMATCH
            }
        }

        // During the clear phase only mirrored text values are authoritative. Some Slack
        // composer variants keep Send enabled while empty; no click is possible in this phase.
        // After the exact body is filled, callers pass true and all button state checks apply.
        if (expectSendEnabled != null) {
            val rawSendStates = states.map {
                listOf(
                    it.ariaDisabled ?: "<null>",
                    it.nativeDisabled.toString(),
                    it.playwrightEnabled.toString(),
                )
            }
            if (rawSendStates.distinct().size > 1) {
                return SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_CONTROL_STATE_MISMATCH
            }
            if (states.map { it.sendReady }.distinct().size > 1) {
                return SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_READINESS_MISMATCH
            }

            val sendReady = states.all { it.sendReady }
            if (expectSendEnabled && !sendReady) {
                return SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_DISABLED_AFTER_DRAFT
            }
            if (!expectSendEnabled && sendReady) {
                return SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_READY_WHILE_COMPOSER_EMPTY
            }
        }
        return SlackThreadReplyRenderingsAgreementStatus.AGREED
    }
}

internal fun SlackThreadReplyRenderingsAgreementStatus.failureCode(): String = when (this) {
    SlackThreadReplyRenderingsAgreementStatus.AGREED -> "THREAD_REPLY_COMPOSER_READY"
    SlackThreadReplyRenderingsAgreementStatus.RENDERING_SET_INVALID -> "THREAD_REPLY_COMPOSER_RENDERINGS_INVALID"
    SlackThreadReplyRenderingsAgreementStatus.EDITOR_VALUE_UNAVAILABLE -> "THREAD_REPLY_COMPOSER_EDITOR_VALUE_UNAVAILABLE"
    SlackThreadReplyRenderingsAgreementStatus.COMPOSER_NOT_EMPTY -> "THREAD_REPLY_COMPOSER_NOT_EMPTY"
    SlackThreadReplyRenderingsAgreementStatus.COMPOSER_DRAFT_MISMATCH -> "THREAD_REPLY_COMPOSER_DRAFT_MISMATCH"
    SlackThreadReplyRenderingsAgreementStatus.MIRRORED_DRAFT_MISMATCH -> "THREAD_REPLY_COMPOSER_MIRRORED_DRAFT_MISMATCH"
    SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_STATE_UNREADABLE -> "THREAD_REPLY_SEND_CONTROL_STATE_UNREADABLE"
    SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_CONTROL_STATE_MISMATCH -> "THREAD_REPLY_SEND_CONTROL_STATE_MISMATCH"
    SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_READINESS_MISMATCH -> "THREAD_REPLY_SEND_READINESS_MISMATCH"
    SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_READY_WHILE_COMPOSER_EMPTY -> "THREAD_REPLY_SEND_READY_WITH_EMPTY_COMPOSER"
    SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_DISABLED_AFTER_DRAFT -> "THREAD_REPLY_SEND_DISABLED_AFTER_DRAFT"
}
