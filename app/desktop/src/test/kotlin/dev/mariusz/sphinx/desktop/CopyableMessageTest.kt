package dev.mariusz.sphinx.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

class CopyableMessageTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `copy button returns the full error message without truncation`() = runComposeUiTest {
        val error = "Slack collector failed.\nCause: browser process exited unexpectedly.\nDetails: selector [data-qa=threads] was not found."
        var copied: String? = null

        setContent {
            MaterialTheme {
                CopyableMessage(
                    text = error,
                    onCopy = { copied = it },
                )
            }
        }

        onNodeWithText(error).assertExists()
        onNodeWithTag(COPYABLE_MESSAGE_BUTTON_TAG).performClick()

        assertEquals(error, copied)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `copy button copies an entire multiline startup failure`() = runComposeUiTest {
        val error = "Slack watcher configuration failed.\nIllegalStateException: invalid selector.\nNo Slack session was started."
        var copied: String? = null

        setContent {
            MaterialTheme {
                CopyableMessage(
                    text = error,
                    onCopy = { copied = it },
                )
            }
        }

        onNodeWithTag(COPYABLE_MESSAGE_BUTTON_TAG).performClick()

        assertEquals(error, copied)
    }
}
