package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlaywrightSlackDomFixtureTest {
    @Test
    fun `source reports scan lifecycle and cursor persistence`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-health-callback-test")
        var scanStarts = 0
        val scanResults = mutableListOf<Boolean>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            onScanStarted = { scanStarts++ },
            onScanSucceeded = { cursorAdvanced -> scanResults += cursorAdvanced },
        )
        try {
            source.refreshNow { }
            source.refreshNow { }
        } finally {
            source.close()
        }

        assertEquals(2, scanStarts)
        assertEquals(listOf(true, false), scanResults)
    }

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
                assertEquals(7, conversations.count())
                assertTrue(conversations.nth(0).getAttribute("href").orEmpty().endsWith("C-MOCK-CHANNEL"))
                assertEquals("channel", conversations.nth(0).getAttribute(selectors.conversationKindAttribute))
                assertTrue(conversations.nth(5).getAttribute("href").orEmpty().endsWith("D-MOCK-DM"))

                val messages = page.locator(selectors.messageContainers)
                assertEquals(7, messages.count())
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
            runBlocking { source.observeSnapshots().take(9).toList() }
        } finally {
            source.close()
        }

        assertEquals(9, snapshots.size)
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

        val groupDm = snapshots.single { it.messageTs == "1794852300.000100" }
        assertEquals("GROUP_DIRECT_MESSAGE", groupDm.conversationKind.name)
        assertEquals("U-SAM", groupDm.senderId)
        assertTrue(groupDm.text.contains("launch checklist"))
    }

    @Test
    fun `poll interval defaults to sixty seconds and accepts inclusive bounds`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val selectors = fixtureSelectors()
        val defaults = PlaywrightSlackConfig(
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://mock.invalid/client/T-MOCK",
            currentUserId = "U-MARIUSZ",
            profileDirectory = Files.createTempDirectory("sphinx-slack-default-profile"),
            selectors = selectors,
            mockFixturePath = fixture,
        )
        assertEquals(60_000L, defaults.pollIntervalMillis)

        assertEquals(5_000L, fixtureConfig(fixture, 5_000L).pollIntervalMillis)
        assertEquals(3_600_000L, fixtureConfig(fixture, 3_600_000L).pollIntervalMillis)
    }

    @Test
    fun `poll interval rejects values outside the approved range`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        assertFailsWith<IllegalArgumentException> { fixtureConfig(fixture, 4_999L) }
        assertFailsWith<IllegalArgumentException> { fixtureConfig(fixture, 3_600_001L) }
    }

    @Test
    fun `manual refresh is immediate and waits for the active watcher scan`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-refresh-lock-test")
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory),
        )
        val watcherFirstMessageStarted = CompletableDeferred<Unit>()
        val releaseWatcher = CompletableDeferred<Unit>()
        val watcher = launch {
            source.observeSnapshots().collect {
                if (!watcherFirstMessageStarted.isCompleted) {
                    watcherFirstMessageStarted.complete(Unit)
                    releaseWatcher.await()
                }
            }
        }
        try {
            watcherFirstMessageStarted.await()

            val manualRefresh = async { source.refreshNow { } }
            delay(100)
            assertFalse(
                manualRefresh.isCompleted,
                "An on-demand refresh must serialize behind the active watcher scan",
            )

            releaseWatcher.complete(Unit)
            manualRefresh.await()
        } finally {
            releaseWatcher.complete(Unit)
            watcher.cancelAndJoin()
            source.close()
        }
    }
    @Test
    fun `failed intake is retried and successful cursor survives source restart`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-cursor-recovery-test")
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory)

        val firstSource = PlaywrightSlackMessageSource(config)
        try {
            assertFailsWith<IllegalStateException> {
                firstSource.refreshNow { throw IllegalStateException("simulated inbox persistence failure") }
            }
        } finally {
            firstSource.close()
        }

        val recovered = mutableListOf<SlackMessageSnapshot>()
        val retrySource = PlaywrightSlackMessageSource(config)
        try {
            retrySource.refreshNow { recovered += it }
        } finally {
            retrySource.close()
        }
        assertEquals(9, recovered.size, "A failed callback must not advance the cursor")

        val afterRestart = mutableListOf<SlackMessageSnapshot>()
        val restartSource = PlaywrightSlackMessageSource(config)
        try {
            restartSource.refreshNow { afterRestart += it }
        } finally {
            restartSource.close()
        }
        assertTrue(afterRestart.isEmpty(), "A persisted cursor must prevent replay after restart")
    }


    @Test
    fun `offline mock supports group DM navigation reactions threads edits and deletion`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)

                val conversations = page.locator("[data-sphinx='conversation']")
                assertEquals(7, conversations.count())
                val groupConversation = page.locator("[data-sphinx='conversation'][data-channel-id='G-MOCK-GROUP']")
                groupConversation.click()
                assertEquals("Alex and Sam", page.locator("[data-sphinx='conversation-title']").innerText())
                assertEquals("page", groupConversation.getAttribute("aria-current"))
                val groupMessage = page.locator("[data-sphinx='message'][data-message-id='1794852300.000100']")
                assertEquals(null, groupMessage.getAttribute("hidden"))

                page.locator("[data-sphinx='mark-unread']").click()
                assertEquals("true", groupConversation.getAttribute("data-unread"))
                assertEquals("Unread", page.locator("[data-sphinx='unread-status']").innerText())

                val channel = conversations.nth(0)
                channel.click()
                val firstMessage = page.locator("[data-sphinx='message'][data-message-id='1794852000.000100']")
                assertEquals("release-plan.pdf", firstMessage.locator("[data-sphinx='attachment-name']").innerText())

                val reaction = firstMessage.locator("[data-sphinx-action='reaction']")
                reaction.click()
                assertEquals("true", reaction.getAttribute("aria-pressed"))
                assertEquals("1", reaction.locator("[data-sphinx='reaction-count']").innerText())

                firstMessage.locator("[data-sphinx-action='edit']").click()
                firstMessage.locator("[data-sphinx='edit-input']").fill("Updated release plan")
                firstMessage.locator("[data-sphinx-action='save-edit']").click()
                assertTrue(firstMessage.locator("[data-sphinx='message-text']").innerText().contains("Updated release plan"))
                assertEquals("true", firstMessage.getAttribute("data-edited"))

                firstMessage.locator("[data-sphinx-action='reply']").click()
                val threadPane = page.locator("[data-sphinx='thread-pane']")
                assertEquals(null, threadPane.getAttribute("hidden"))
                assertEquals(2, threadPane.locator("[data-sphinx='thread-message']").count())
                page.locator("[data-sphinx='thread-reply-input']").fill("I will verify this in the mock thread.")
                page.locator("[data-sphinx='thread-reply-form'] button[type='submit']").click()
                assertEquals(3, threadPane.locator("[data-sphinx='thread-message']").count())

                groupConversation.click()
                val group = page.locator("[data-sphinx='message'][data-message-id='1794852300.000100']")
                group.locator("[data-sphinx-action='delete']").click()
                assertEquals("true", group.getAttribute("data-deleted"))
                assertTrue(group.locator("[data-sphinx='message-text']").innerText().contains("deleted"))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `offline mock supports history paging burst deduplication and reset`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)
                val messageSelector = "[data-sphinx='message'][data-conversation-id='C-MOCK-CHANNEL']"
                val initialCount = page.locator(messageSelector).count()
                assertEquals(1, initialCount)

                page.locator("[data-sphinx='load-older']").click()
                assertEquals(initialCount + 1, page.locator(messageSelector).count())
                assertTrue(page.locator("[data-sphinx='history-state']").innerText().contains("mock-cursor-1"))

                val requestId = "same-request"
                page.locator("[data-sphinx='request-id']").fill(requestId)
                page.locator("[data-sphinx='composer-input']").fill("A deduplicated mock message")
                page.locator("[data-sphinx='compose-form'] button[type='submit']").click()
                page.locator("[data-sphinx='composer-input']").fill("A duplicate retry")
                page.locator("[data-sphinx='compose-form'] button[type='submit']").click()
                assertEquals(
                    1,
                    page.locator("[data-sphinx='message'][data-request-id='$requestId']").count(),
                )

                page.locator("[data-sphinx='burst']").click()
                assertEquals(3, page.locator("[data-sphinx='message'][data-request-id^='burst-']").count())

                page.locator("[data-sphinx='reset']").click()
                assertEquals(initialCount, page.locator(messageSelector).count())
                assertEquals(0, page.locator("[data-sphinx='message'][data-request-id]").count())
                assertEquals(0, page.locator("[data-sphinx='message'][data-page='older']").count())
                assertEquals("Newest messages loaded", page.locator("[data-sphinx='history-state']").innerText())
                assertEquals("Read", page.locator("[data-sphinx='unread-status']").innerText())
            } finally {
                browser.close()
            }
        }
    }


    @Test
    fun `offline lab provides five channels actor search FYI notifications and keyboard navigation`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)
                val channels = page.locator("[data-sphinx='conversation'][data-channel-kind='channel']")
                assertEquals(5, channels.count())
                assertEquals(2, page.locator("[data-sphinx='conversation'][data-channel-kind='im'], [data-sphinx='conversation'][data-channel-kind='mpim']").count())

                val search = page.locator("[data-sphinx='conversation-search']")
                search.fill("releases")
                assertEquals(1, page.locator("[data-sphinx='conversation']:visible").count())
                val releases = page.locator("[data-sphinx='conversation'][data-channel-id='C-MOCK-RELEASES']")
                releases.focus()
                page.keyboard().press("Enter")
                assertEquals("page", releases.getAttribute("aria-current"))

                val fyi = page.locator("[data-sphinx='message'][data-message-kind='fyi']")
                assertTrue(fyi.locator("[data-sphinx='message-text']").innerText().startsWith("FYI:"))
                page.locator("[data-sphinx='mark-unread']").click()
                assertEquals("1", page.locator("[data-sphinx='notification-count']").innerText())
                assertEquals(1, page.locator("[data-sphinx='notification']").count())
                page.locator("[data-sphinx='notification-open']").click()
                assertEquals("page", releases.getAttribute("aria-current"))

                page.locator("[data-sphinx='conversation-search']").fill("")
                page.locator("[data-sphinx='actor']").selectOption("U-SPHINX-TESTER")
                assertEquals("Acting as Sphinx Tester", page.locator("[data-sphinx='current-actor']").innerText())
                page.locator("[data-sphinx='composer-input']").fill("Message from the test actor")
                page.locator("[data-sphinx='compose-form'] button[type='submit']").click()
                val sent = page.locator("[data-sphinx='message'][data-request-id='mock-request-1']")
                assertEquals("U-SPHINX-TESTER", sent.locator("[data-sphinx='sender']").getAttribute("data-user-id"))
                assertEquals("Sphinx Tester", sent.locator("[data-sphinx='sender-name']").innerText())

                page.locator("[data-sphinx='reset']").click()
                assertEquals("U-MARIUSZ", page.locator("[data-sphinx='actor']").inputValue())
                assertEquals("Acting as Operator", page.locator("[data-sphinx='current-actor']").innerText())
                assertEquals("0", page.locator("[data-sphinx='notification-count']").innerText())
                assertEquals(0, page.locator("[data-sphinx='notification']").count())
            } finally {
                browser.close()
            }
        }
    }

    private fun fixtureConfig(
        fixture: Path,
        pollIntervalMillis: Long,
        temporaryDirectory: Path = Files.createTempDirectory("sphinx-slack-poll-test"),
    ) = PlaywrightSlackConfig(
        workspaceName = "Sphinx Mock",
        workspaceUrl = "https://mock.invalid/client/T-MOCK",
        currentUserId = "U-MARIUSZ",
        profileDirectory = temporaryDirectory.resolve("browser-profile"),
        cursorFile = temporaryDirectory.resolve("cursor.json"),
        selectors = fixtureSelectors(),
        mockFixturePath = fixture,
        emitExistingMessagesOnFirstScan = true,
        pollIntervalMillis = pollIntervalMillis,
        headless = true,
    )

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
