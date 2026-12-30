package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SlackThreadReplyRenderingsAgreementTest {
    @Test
    fun `accepts matching empty mirrors when Send is disabled`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(), state()),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.AGREED, result)
    }

    @Test
    fun `normalizes whitespace-only contenteditable mirrors as empty`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = "\n"), state(draft = "\r\n\t")),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.AGREED, result)
    }

    @Test
    fun `distinguishes a non-empty initial composer`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = "leftover draft"), state(draft = "leftover draft")),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.COMPOSER_NOT_EMPTY, result)
        assertEquals("THREAD_REPLY_COMPOSER_NOT_EMPTY", result.failureCode())
        assertFalse(result.failureCode().contains("leftover draft"))
    }

    @Test
    fun `distinguishes mirrored draft disagreement`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = "draft A"), state(draft = "draft B")),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.MIRRORED_DRAFT_MISMATCH, result)
        assertEquals("THREAD_REPLY_COMPOSER_MIRRORED_DRAFT_MISMATCH", result.failureCode())
    }

    @Test
    fun `fails closed when the editor value cannot be read`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = null), state()),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.EDITOR_VALUE_UNAVAILABLE, result)
        assertEquals("THREAD_REPLY_COMPOSER_EDITOR_VALUE_UNAVAILABLE", result.failureCode())
    }

    @Test
    fun `distinguishes different raw Send control states between mirrors`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(
                state(),
                state(ariaDisabled = "false", nativeDisabled = false, playwrightEnabled = true, sendReady = false),
            ),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_CONTROL_STATE_MISMATCH, result)
    }

    @Test
    fun `distinguishes different effective Send readiness between mirrors`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(), state(sendReady = true)),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.MIRRORED_SEND_READINESS_MISMATCH, result)
    }

    @Test
    fun `ignores Send readiness while validating an empty composer before fill`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(
                state(draft = "\\n", ariaDisabled = "false", nativeDisabled = false, playwrightEnabled = true, sendReady = true),
                state(draft = "", ariaDisabled = "false", nativeDisabled = false, playwrightEnabled = true, sendReady = true),
            ),
            expectedBody = "",
            expectSendEnabled = null,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.AGREED, result)
    }

    @Test
    fun `does not accept an enabled Send control with an empty composer when disabled state is required`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(sendReady = true, ariaDisabled = "false", nativeDisabled = false, playwrightEnabled = true)),
            expectedBody = "",
            expectSendEnabled = false,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_READY_WHILE_COMPOSER_EMPTY, result)
        assertEquals("THREAD_REPLY_SEND_READY_WITH_EMPTY_COMPOSER", result.failureCode())
    }

    @Test
    fun `requires Send readiness after the exact draft is filled`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = "expected body")),
            expectedBody = "expected body",
            expectSendEnabled = true,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.SEND_CONTROL_DISABLED_AFTER_DRAFT, result)
        assertEquals("THREAD_REPLY_SEND_DISABLED_AFTER_DRAFT", result.failureCode())
    }

    @Test
    fun `distinguishes a post-fill draft mismatch`() {
        val result = SlackThreadReplyRenderingsAgreementValidator.evaluate(
            states = listOf(state(draft = "actual"), state(draft = "actual")),
            expectedBody = "expected",
            expectSendEnabled = true,
        )

        assertEquals(SlackThreadReplyRenderingsAgreementStatus.COMPOSER_DRAFT_MISMATCH, result)
    }

    private fun state(
        draft: String? = "",
        ariaDisabled: String? = "true",
        nativeDisabled: Boolean = true,
        playwrightEnabled: Boolean = false,
        sendReady: Boolean = false,
    ) = SlackThreadReplyRenderingState(
        draft = draft,
        ariaDisabled = ariaDisabled,
        nativeDisabled = nativeDisabled,
        playwrightEnabled = playwrightEnabled,
        sendReady = sendReady,
    )
}
