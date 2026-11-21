package dev.mariusz.sphinx.connectors.slack

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SlackBrowserConfigLoaderTest {
    @Test
    fun `missing poll interval defaults to sixty seconds`() {
        assertEquals(60_000L, loadSettings(null).browser.pollIntervalMillis)
    }

    @Test
    fun `poll interval loader accepts both inclusive bounds`() {
        assertEquals(5_000L, loadSettings("5000").browser.pollIntervalMillis)
        assertEquals(3_600_000L, loadSettings("3600000").browser.pollIntervalMillis)
    }

    @Test
    fun `poll interval loader rejects out of range and malformed values`() {
        listOf("4999", "3600001", "\"not-a-number\"").forEach { configured ->
            val error = assertFailsWith<IllegalArgumentException> { loadSettings(configured) }
            assertTrue(error.message.orEmpty().contains("pollIntervalMillis"))
        }
    }

    @Test
    fun `conversation navigation safety confirmation defaults to false`() {
        assertEquals(false, loadSettings(null).browser.leaveUnseenMessagesUnreadPreferenceConfirmed)
    }

    @Test
    fun `attachment ID selector is loaded from the Slack DOM profile`() {
        val settings = loadSettings(null)
        assertEquals("[data-file-id]", settings.browser.selectors.attachmentSelector)
        assertEquals("data-file-id", settings.browser.selectors.attachmentIdAttribute)
    }

    private fun loadSettings(pollInterval: String?): LoadedSlackSettings {
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-config-test")
        val pollProperty = pollInterval?.let { "\"pollIntervalMillis\": $it," }.orEmpty()
        val config = """
            {
              "slack": {
                "workspaceName": "Sphinx Test",
                "workspaceUrl": "https://mock.invalid/client/T-TEST",
                "currentUserId": "U-TEST",
                $pollProperty
                "selectors": {
                  "conversationItems": "a",
                  "conversationIdAttribute": "data-id",
                  "conversationKindAttribute": "data-kind",
                  "conversationTitle": "h1",
                  "conversationReadStateAttribute": "data-read-state",
                  "conversationReadValue": "read",
                  "conversationUnreadValue": "unread",
                  "messageContainers": "article",
                  "messageIdAttribute": "data-message-id",
                  "messageText": ".text",
                  "senderName": ".name",
                  "senderIdSelector": ".sender",
                  "senderIdAttribute": "data-user-id",
                  "timestampSelector": "time",
                  "timestampAttribute": "datetime",
                  "mentionTargetSelector": "[data-mention]",
                  "mentionTargetAttribute": "data-user-id",
                  "attachmentSelector": "[data-file-id]",
                  "attachmentIdAttribute": "data-file-id"
                }
              }
            }
        """.trimIndent()
        val configFile = temporaryDirectory.resolve("sphinx.json")
        Files.writeString(configFile, config)
        return SlackBrowserConfigLoader.load(configFile, temporaryDirectory.resolve("profile"))
    }
}
