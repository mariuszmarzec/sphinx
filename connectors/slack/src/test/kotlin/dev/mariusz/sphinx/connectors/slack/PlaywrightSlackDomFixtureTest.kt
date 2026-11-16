package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaywrightSlackDomFixtureTest {
    @Test
    fun `mock Slack DOM exposes conversation message mention thread and attachment context`() {
        val selectors = fixtureSelectors()
        selectors.validate()

        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)

                val conversations = page.locator(selectors.conversationItems)
                assertEquals(2, conversations.count())
                assertEquals("C-MOCK-CHANNEL", conversations.nth(0).getAttribute(selectors.conversationIdAttribute))
                assertEquals("channel", conversations.nth(0).getAttribute(selectors.conversationKindAttribute))
                assertEquals("D-MOCK-DM", conversations.nth(1).getAttribute(selectors.conversationIdAttribute))

                val messages = page.locator(selectors.messageContainers)
                assertEquals(1, messages.count())
                val message = messages.first()
                assertEquals("1794852000.000100", message.getAttribute(selectors.messageIdAttribute))
                assertEquals("U-ALICE", message.locator(selectors.senderIdSelector).getAttribute(selectors.senderIdAttribute))
                assertTrue(message.locator(selectors.messageText).innerText().contains("@here"))
                assertEquals(
                    setOf("U-MARIUSZ"),
                    buildSet {
                        val mentions = message.locator(selectors.mentionTargetSelector!!)
                        repeat(mentions.count()) {
                            mentions.nth(it).getAttribute(selectors.mentionTargetAttribute!!)?.let(::add)
                        }
                    },
                )

                val thread = message.locator(selectors.threadMessageContainers!!)
                assertEquals(2, thread.count())
                assertEquals("U-BOB", thread.nth(0).locator(selectors.threadMessageSenderIdSelector!!)
                    .getAttribute(selectors.threadMessageSenderIdAttribute!!))
                assertEquals("I can take the QA checklist.", thread.nth(1).locator(selectors.threadMessageTextSelector!!).innerText())

                val attachment = message.locator(selectors.attachmentSelector!!)
                assertEquals(1, attachment.count())
                assertEquals("https://example.invalid/files/release-plan.pdf", attachment.first().getAttribute("href"))
                assertEquals("release-plan.pdf", attachment.first().locator(selectors.attachmentNameSelector!!).innerText())
            } finally {
                browser.close()
            }
        }
    }

    private fun fixtureSelectors() = SlackDomSelectors(
        conversationItems = "[data-sphinx='conversation']",
        conversationIdAttribute = "data-channel-id",
        conversationKindAttribute = "data-channel-kind",
        conversationTitle = "[data-sphinx='conversation-title']",
        messageContainers = "[data-sphinx='message']",
        messageIdAttribute = "data-message-id",
        messageText = "[data-sphinx='message-text']",
        senderName = "[data-sphinx='sender-name']",
        senderIdSelector = "[data-sphinx='sender']",
        senderIdAttribute = "data-user-id",
        timestampSelector = "[data-sphinx='timestamp']",
        timestampAttribute = "datetime",
        permalinkSelector = "[data-sphinx='permalink']",
        threadRootAttribute = "data-thread-root",
        threadContextSelector = "[data-sphinx='thread-context']",
        threadMessageContainers = "[data-sphinx='thread-message']",
        threadMessageIdAttribute = "data-thread-message-id",
        threadMessageSenderIdSelector = "[data-sphinx='thread-sender']",
        threadMessageSenderIdAttribute = "data-user-id",
        threadMessageSenderNameSelector = "[data-sphinx='thread-sender-name']",
        threadMessageTimestampSelector = "[data-sphinx='thread-timestamp']",
        threadMessageTimestampAttribute = "datetime",
        threadMessageTextSelector = "[data-sphinx='thread-text']",
        threadMessagePermalinkSelector = "[data-sphinx='thread-permalink']",
        mentionTargetSelector = "[data-sphinx='mention']",
        mentionTargetAttribute = "data-user-id",
        attachmentSelector = "[data-sphinx='attachment']",
        attachmentNameSelector = "[data-sphinx='attachment-name']",
    )
}
