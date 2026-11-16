package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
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
                assertTrue(conversations.nth(0).getAttribute("href").orEmpty().endsWith("C-MOCK-CHANNEL"))
                assertEquals("channel", conversations.nth(0).getAttribute(selectors.conversationKindAttribute))
                assertTrue(conversations.nth(1).getAttribute("href").orEmpty().endsWith("D-MOCK-DM"))

                val messages = page.locator(selectors.messageContainers)
                assertEquals(2, messages.count())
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
                assertTrue(thread.nth(1).locator(selectors.threadMessageTextSelector!!).innerText().contains("@Mariusz"))

                val attachment = message.locator(selectors.attachmentSelector!!)
                assertEquals(1, attachment.count())
                assertEquals("https://example.invalid/files/release-plan.pdf", attachment.first().getAttribute("href"))
                assertEquals("release-plan.pdf", attachment.first().locator(selectors.attachmentNameSelector!!).innerText())
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `Playwright source emits full DM and mention snapshots from mock Slack UI`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-playwright-test")
        val selectors = fixtureSelectors()
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://mock.invalid/client/T-MOCK",
                currentUserId = "U-MARIUSZ",
                profileDirectory = temporaryDirectory.resolve("browser-profile"),
                cursorFile = temporaryDirectory.resolve("cursor.json"),
                selectors = selectors,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                pollIntervalMillis = 60_000,
                headless = true,
            ),
        )

        val snapshots = try {
            runBlocking { source.observeSnapshots().take(4).toList() }
        } finally {
            source.close()
        }

        assertEquals(4, snapshots.size)
        val channel = snapshots.single { it.messageTs == "1794852000.000100" }
        assertEquals("U-ALICE", channel.senderId)
        assertTrue(channel.text.contains("@here"))
        assertEquals(setOf("U-MARIUSZ"), channel.mentionedUserIds)
        assertEquals(2, channel.threadMessages.size)
        assertEquals("U-BOB", channel.threadMessages.first().senderId)
        assertEquals("release-plan.pdf", channel.attachments.single().name)

        val threadReply = snapshots.single { it.messageTs == "1794852100.000100" }
        assertEquals("U-CHRIS", threadReply.senderId)
        assertEquals(setOf("U-MARIUSZ"), threadReply.mentionedUserIds)
        assertTrue(threadReply.text.contains("@Mariusz"))
        assertEquals("1794851900.000100", threadReply.threadRootTs)

        val dm = snapshots.single { it.messageTs == "1794852200.000100" }
        assertEquals("DIRECT_MESSAGE", dm.conversationKind.name)
        assertEquals("U-ALEX", dm.senderId)
        assertTrue(dm.text.contains("API migration"))
    }

    private fun fixtureSelectors() = SlackDomSelectors(
        conversationItems = "[data-sphinx='conversation']",
        conversationIdAttribute = "data-channel-id",
        conversationKindAttribute = "data-channel-kind",
        conversationTitle = "[data-sphinx='conversation-title']",
        messageContainers = "[data-sphinx='message']",
        messageIdAttribute = "data-message-id",
        messageConversationIdAttribute = "data-conversation-id",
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
