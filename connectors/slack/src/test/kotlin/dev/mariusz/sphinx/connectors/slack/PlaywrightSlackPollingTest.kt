package dev.mariusz.sphinx.connectors.slack

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import dev.mariusz.sphinx.domain.ConversationKind
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PlaywrightSlackPollingTest {

    // ========================================================================
    // Test fixtures
    // ========================================================================

    private fun createTestConfig(
        profileDir: Path,
        pollIntervalMillis: Long = 60_000,
        mockFixturePath: Path? = null,
        emitExistingMessagesOnFirstScan: Boolean = false,
    ): PlaywrightSlackConfig {
        return PlaywrightSlackConfig(
            workspaceName = "Test Workspace",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-TEST",
            profileDirectory = profileDir,
            selectors = fixtureSelectors(),
            mockFixturePath = mockFixturePath,
            emitExistingMessagesOnFirstScan = emitExistingMessagesOnFirstScan,
            pollIntervalMillis = pollIntervalMillis,
            headless = true,
            cursorFile = profileDir.resolve("cursor.json"),
        )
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

    // ========================================================================
    // Config default tests
    // ========================================================================

    @Test
    fun `config default pollIntervalMillis is 60000`() {
        val tempDir = Files.createTempDirectory("sphinx-test-config-default")
        try {
            val config = PlaywrightSlackConfig(
                workspaceName = "Test",
                workspaceUrl = "https://app.slack.com/client/T-TEST",
                currentUserId = "U-TEST",
                profileDirectory = tempDir,
                selectors = fixtureSelectors(),
                // pollIntervalMillis not specified, should default to 60000
            )
            assertEquals(60_000, config.pollIntervalMillis)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `loader constants match spec defaults and bounds`() {
        assertEquals(60_000, SlackBrowserConfigLoader.DEFAULT_POLL_INTERVAL_MILLIS)
        assertEquals(5_000, SlackBrowserConfigLoader.MIN_POLL_INTERVAL_MILLIS)
        assertEquals(3_600_000, SlackBrowserConfigLoader.MAX_POLL_INTERVAL_MILLIS)
    }

    @Test
    fun `loader accepts valid bounds 5000 and 3600000`() {
        val tempDir = Files.createTempDirectory("sphinx-test-loader-bounds")
        try {
            val selectorsJson = """
                {
                  "conversationItems": "[data-sphinx='conversation']",
                  "conversationIdAttribute": "data-channel-id",
                  "conversationKindAttribute": "data-channel-kind",
                  "conversationTitle": "[data-sphinx='conversation-title']",
                  "messageContainers": "[data-sphinx='message']",
                  "messageIdAttribute": "data-message-id",
                  "messageConversationIdAttribute": "data-conversation-id",
                  "messageText": "[data-sphinx='message-text']",
                  "senderName": "[data-sphinx='sender-name']",
                  "senderIdSelector": "[data-sphinx='sender']",
                  "senderIdAttribute": "data-user-id",
                  "timestampSelector": "[data-sphinx='timestamp']",
                  "timestampAttribute": "datetime",
                  "mentionTargetSelector": "[data-sphinx='mention']",
                  "mentionTargetAttribute": "data-user-id"
                }
            """.trimIndent()

            // Write a temp JSON config with pollIntervalMillis = 5000
            val json5000 = """
                {
                  "slack": {
                    "workspaceName": "Test",
                    "workspaceUrl": "https://app.slack.com/client/T-TEST",
                    "currentUserId": "U-TEST",
                    "profileDirectory": "",
                    "pollIntervalMillis": 5000,
                    "selectors": $selectorsJson
                  }
                }
            """.trimIndent()
            val configFile5000 = tempDir.resolve("config5000.json")
            Files.writeString(configFile5000, json5000)
            val loaded5000 = SlackBrowserConfigLoader.load(configFile5000, tempDir)
            assertEquals(5_000, loaded5000.browser.pollIntervalMillis)

            // Write a temp JSON config with pollIntervalMillis = 3600000
            val json3600000 = """
                {
                  "slack": {
                    "workspaceName": "Test",
                    "workspaceUrl": "https://app.slack.com/client/T-TEST",
                    "currentUserId": "U-TEST",
                    "profileDirectory": "",
                    "pollIntervalMillis": 3600000,
                    "selectors": $selectorsJson
                  }
                }
            """.trimIndent()
            val configFile3600000 = tempDir.resolve("config3600000.json")
            Files.writeString(configFile3600000, json3600000)
            val loaded3600000 = SlackBrowserConfigLoader.load(configFile3600000, tempDir)
            assertEquals(3_600_000, loaded3600000.browser.pollIntervalMillis)

            // JSON without pollIntervalMillis key → default 60000
            val jsonDefault = """
                {
                  "slack": {
                    "workspaceName": "Test",
                    "workspaceUrl": "https://app.slack.com/client/T-TEST",
                    "currentUserId": "U-TEST",
                    "profileDirectory": "",
                    "selectors": $selectorsJson
                  }
                }
            """.trimIndent()
            val configFileDefault = tempDir.resolve("configdefault.json")
            Files.writeString(configFileDefault, jsonDefault)
            val loadedDefault = SlackBrowserConfigLoader.load(configFileDefault, tempDir)
            assertEquals(60_000, loadedDefault.browser.pollIntervalMillis)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `config rejects pollIntervalMillis below lower bound`() {
        val tempDir = Files.createTempDirectory("sphinx-test-config-bounds")
        try {
            assertFailsWith<IllegalArgumentException> {
                PlaywrightSlackConfig(
                    workspaceName = "Test",
                    workspaceUrl = "https://app.slack.com/client/T-TEST",
                    currentUserId = "U-TEST",
                    profileDirectory = tempDir,
                    selectors = fixtureSelectors(),
                    pollIntervalMillis = 4_999,
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `config rejects pollIntervalMillis above upper bound`() {
        val tempDir = Files.createTempDirectory("sphinx-test-config-bounds")
        try {
            assertFailsWith<IllegalArgumentException> {
                PlaywrightSlackConfig(
                    workspaceName = "Test",
                    workspaceUrl = "https://app.slack.com/client/T-TEST",
                    currentUserId = "U-TEST",
                    profileDirectory = tempDir,
                    selectors = fixtureSelectors(),
                    pollIntervalMillis = 3_600_001,
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `loader rejects JSON with pollIntervalMillis below lower bound`() {
        val tempDir = Files.createTempDirectory("sphinx-test-loader-bounds-fail")
        try {
            val selectorsJson = """
                {
                  "conversationItems": "[data-sphinx='conversation']",
                  "conversationIdAttribute": "data-channel-id",
                  "conversationKindAttribute": "data-channel-kind",
                  "conversationTitle": "[data-sphinx='conversation-title']",
                  "messageContainers": "[data-sphinx='message']",
                  "messageIdAttribute": "data-message-id",
                  "messageConversationIdAttribute": "data-conversation-id",
                  "messageText": "[data-sphinx='message-text']",
                  "senderName": "[data-sphinx='sender-name']",
                  "senderIdSelector": "[data-sphinx='sender']",
                  "senderIdAttribute": "data-user-id",
                  "timestampSelector": "[data-sphinx='timestamp']",
                  "timestampAttribute": "datetime",
                  "mentionTargetSelector": "[data-sphinx='mention']",
                  "mentionTargetAttribute": "data-user-id"
                }
            """.trimIndent()
            val json = """
                {
                  "slack": {
                    "workspaceName": "Test",
                    "workspaceUrl": "https://app.slack.com/client/T-TEST",
                    "currentUserId": "U-TEST",
                    "profileDirectory": "",
                    "pollIntervalMillis": 4999,
                    "selectors": $selectorsJson
                  }
                }
            """.trimIndent()
            val configFile = tempDir.resolve("config.json")
            Files.writeString(configFile, json)
            assertFailsWith<IllegalArgumentException> {
                SlackBrowserConfigLoader.load(configFile, tempDir)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `loader rejects JSON with pollIntervalMillis above upper bound`() {
        val tempDir = Files.createTempDirectory("sphinx-test-loader-bounds-fail")
        try {
            val selectorsJson = """
                {
                  "conversationItems": "[data-sphinx='conversation']",
                  "conversationIdAttribute": "data-channel-id",
                  "conversationKindAttribute": "data-channel-kind",
                  "conversationTitle": "[data-sphinx='conversation-title']",
                  "messageContainers": "[data-sphinx='message']",
                  "messageIdAttribute": "data-message-id",
                  "messageConversationIdAttribute": "data-conversation-id",
                  "messageText": "[data-sphinx='message-text']",
                  "senderName": "[data-sphinx='sender-name']",
                  "senderIdSelector": "[data-sphinx='sender']",
                  "senderIdAttribute": "data-user-id",
                  "timestampSelector": "[data-sphinx='timestamp']",
                  "timestampAttribute": "datetime",
                  "mentionTargetSelector": "[data-sphinx='mention']",
                  "mentionTargetAttribute": "data-user-id"
                }
            """.trimIndent()
            val json = """
                {
                  "slack": {
                    "workspaceName": "Test",
                    "workspaceUrl": "https://app.slack.com/client/T-TEST",
                    "currentUserId": "U-TEST",
                    "profileDirectory": "",
                    "pollIntervalMillis": 3600001,
                    "selectors": $selectorsJson
                  }
                }
            """.trimIndent()
            val configFile = tempDir.resolve("config.json")
            Files.writeString(configFile, json)
            assertFailsWith<IllegalArgumentException> {
                SlackBrowserConfigLoader.load(configFile, tempDir)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ========================================================================
    // Single in-flight scan serialization test
    // ========================================================================

    @Test
    fun `single in-flight scan scheduled and refreshOnce serialize`() = runBlocking {
        val tempDir = Files.createTempDirectory("sphinx-test-serialization")
        try {
            val concurrentCounter = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val firstScanReleased = AtomicBoolean(false)
            val scanCompleted = AtomicBoolean(false)

            // Use minimum valid poll interval per spec
            val config = createTestConfig(tempDir, pollIntervalMillis = 5_000)

            val source = object : PlaywrightSlackMessageSource(config) {
                override suspend fun scanOnce(): SlackScanResult {
                    concurrentCounter.incrementAndGet()
                    maxConcurrent.updateAndGet { it.coerceAtLeast(concurrentCounter.get()) }
                    if (!firstScanReleased.get()) {
                        // First scan (scheduled): wait until we release it
                        while (!firstScanReleased.get()) {
                            delay(10)
                        }
                    }
                    concurrentCounter.decrementAndGet()
                    scanCompleted.set(true)
                    return SlackScanResult(
                        conversationIds = setOf("C-TEST"),
                        messages = emptyList()
                    )
                }
            }

            // Start the scheduled loop in a background job
            val job = launch {
                source.observeSnapshots().collect { }
            }

            // Give the scheduled loop time to start and acquire the lock
            delay(50)

            // Fire refreshOnce concurrently - it should block on the lock (held by scheduled scan)
            val refreshDeferred = launch {
                source.refreshOnce { }
            }

            // Wait a bit to ensure refreshOnce is waiting on the lock
            delay(50)

            // At this point, the scheduled scan should be in-flight (holding the lock)
            // and refreshOnce should be waiting. Max concurrent should be 1.
            assertEquals(1, maxConcurrent.get(), "Max concurrent scans should be 1")

            // Release the first scan to let it complete and release the lock
            firstScanReleased.set(true)

            // refreshOnce should now complete immediately (not wait for next poll tick)
            withTimeout(5_000) { refreshDeferred.join() }

            // Verify refreshOnce completed after gate release, not after poll interval
            assertTrue(scanCompleted.get())

            job.cancel()
            source.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ========================================================================
    // Cursor recovery test
    // ========================================================================

    @Test
    fun `cursor recovery old message not re-emitted new message emitted`() = runBlocking {
        val tempDir = Files.createTempDirectory("sphinx-test-cursor-recovery")
        try {
            val messagesToEmit = AtomicReference<List<SlackMessageSnapshot>>(emptyList())
            var scanCallCount = 0

            // Use emitExistingMessagesOnFirstScan = true so messages with sentAt before watcher start are emitted
            val config = createTestConfig(tempDir, emitExistingMessagesOnFirstScan = true)

            // First source instance
            val source1 = object : PlaywrightSlackMessageSource(config) {
                override suspend fun scanOnce(): SlackScanResult {
                    scanCallCount++
                    val msgs = messagesToEmit.get()
                    return SlackScanResult(
                        conversationIds = msgs.map { it.conversationId }.toSet(),
                        messages = msgs
                    )
                }
            }

            // Emit one message on first scan (sentAt before watcher start, but emitExistingMessagesOnFirstScan=true)
            val msg1 = createSnapshot("msg-1", "C-TEST", Instant.now().minusSeconds(10))
            messagesToEmit.set(listOf(msg1))

            val snapshots1 = source1.observeSnapshots().take(1).toList()
            assertEquals(1, snapshots1.size)
            assertEquals("msg-1", snapshots1.first().messageTs)

            source1.close()

            // Cursor file should now contain msg-1
            val cursorFile = config.cursorFile
            assertTrue(Files.isRegularFile(cursorFile))
            val cursorContent = Files.readString(cursorFile)
            assertTrue(cursorContent.contains("msg-1"))

            // Second source instance over same profile/cursor
            val source2 = object : PlaywrightSlackMessageSource(config) {
                override suspend fun scanOnce(): SlackScanResult {
                    scanCallCount++
                    val msgs = messagesToEmit.get()
                    return SlackScanResult(
                        conversationIds = msgs.map { it.conversationId }.toSet(),
                        messages = msgs
                    )
                }
            }

            // Emit the old message + a new one (new one has sentAt = now, after watcher start)
            val msg2 = createSnapshot("msg-2", "C-TEST", Instant.now())
            messagesToEmit.set(listOf(msg1, msg2))

            val snapshots2 = source2.observeSnapshots().take(1).toList()
            assertEquals(1, snapshots2.size, "Only the new message should be emitted")
            assertEquals("msg-2", snapshots2.first().messageTs)

            // Cursor should now contain both
            val cursorContent2 = Files.readString(cursorFile)
            assertTrue(cursorContent2.contains("msg-1"))
            assertTrue(cursorContent2.contains("msg-2"))

            source2.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ========================================================================
    // Failure/retry test
    // ========================================================================

    @Test
    fun `failure retry handler throws cursor not advanced message re-offered on next scan`() = runBlocking {
        val tempDir = Files.createTempDirectory("sphinx-test-failure-retry")
        try {
            val message = createSnapshot("msg-fail", "C-TEST", Instant.now())
            val errors = mutableListOf<Throwable>()

            // emitExistingMessagesOnFirstScan = true ensures the message is emitted on
            // the first scan even though its sentAt predates watcher start.
            val config = createTestConfig(tempDir, emitExistingMessagesOnFirstScan = true)

            val source = object : PlaywrightSlackMessageSource(config, onScanError = { errors.add(it) }) {
                override suspend fun scanOnce(): SlackScanResult {
                    return SlackScanResult(
                        conversationIds = setOf("C-TEST"),
                        messages = listOf(message)
                    )
                }
            }

            // First on-demand scan: handler throws. refreshOnce must not propagate the
            // exception; it is routed through onScanError and the cursor is left untouched.
            val firstHandlerCalled = AtomicBoolean(false)
            source.refreshOnce { _ ->
                if (!firstHandlerCalled.getAndSet(true)) {
                    throw RuntimeException("Simulated handler failure")
                }
            }

            // Wait for the error to be reported through onScanError.
            withTimeout(5_000) {
                while (errors.isEmpty()) {
                    delay(10)
                }
            }
            assertEquals(1, errors.size)
            assertTrue(errors.first().message?.contains("Simulated handler failure") == true)

            // Cursor should NOT contain the failed message
            val cursorContent1 = Files.readString(config.cursorFile)
            assertFalse(cursorContent1.contains("msg-fail"))

            // Second on-demand scan: handler succeeds. The same message must be
            // re-offered because the cursor did not advance on the failed attempt.
            var collected: SlackMessageSnapshot? = null
            source.refreshOnce { msg ->
                collected = msg
            }
            assertNotNull(collected)
            assertEquals("msg-fail", collected.messageTs)

            // Cursor should NOW contain the message
            val cursorContent2 = Files.readString(config.cursorFile)
            assertTrue(cursorContent2.contains("msg-fail"))

            source.close()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    // ========================================================================
    // Shutdown/restart test
    // ========================================================================

    @Test
    fun `shutdown close waits for in-flight scan refreshOnce after close is no-op`() = runBlocking {
        val tempDir = Files.createTempDirectory("sphinx-test-shutdown")
        try {
            val scanGate = Channel<Unit>(0)
            val scanStarted = AtomicBoolean(false)
            val scanReleased = AtomicBoolean(false)

            val config = createTestConfig(tempDir, pollIntervalMillis = 5_000)

            val source = object : PlaywrightSlackMessageSource(config) {
                override suspend fun scanOnce(): SlackScanResult {
                    scanStarted.set(true)
                    scanGate.receive() // wait for release
                    scanReleased.set(true)
                    return SlackScanResult(
                        conversationIds = setOf("C-TEST"),
                        messages = emptyList()
                    )
                }
            }

            // Start scheduled loop
            val job = launch {
                source.observeSnapshots().collect { }
            }

            delay(10) // let scheduled scan start and acquire lock

            // Verify scan is in-flight
            assertTrue(scanStarted.get())

            // Close should wait for the scan to finish (up to 30s)
            val closeStart = System.currentTimeMillis()
            val closeDeferred = launch { source.close() }
            // Give close() time to start waiting
            delay(10)

            // Release the scan
            scanGate.send(Unit)

            // Close should complete shortly after (not after 30s timeout)
            withTimeout(5_000) { closeDeferred.join() }
            val closeDuration = System.currentTimeMillis() - closeStart
            assertTrue(closeDuration < 10_000, "Close should complete after scan releases, not after 30s timeout")

            assertTrue(scanReleased.get())

            // refreshOnce after close should be a no-op (return quickly, not throw)
            val refreshStart = System.currentTimeMillis()
            source.refreshOnce { throw AssertionError("Should not be called") }
            val refreshDuration = System.currentTimeMillis() - refreshStart
            assertTrue(refreshDuration < 1000, "refreshOnce after close should return immediately")

            job.cancel()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun createSnapshot(
        messageTs: String,
        conversationId: String,
        sentAt: Instant
    ): SlackMessageSnapshot {
        return SlackMessageSnapshot(
            workspaceName = "Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            conversationId = conversationId,
            conversationName = "test",
            conversationKind = ConversationKind.PUBLIC_CHANNEL,
            messageTs = messageTs,
            senderId = "U-SENDER",
            senderDisplayName = "Sender",
            senderUsername = null,
            text = "Test message",
            sentAt = sentAt,
            collectedAt = Instant.now(),
            permalink = null,
            threadRootTs = null,
            threadContextText = null,
            threadMessages = emptyList(),
            mentionedUserIds = emptySet(),
            hasHereMention = false,
            attachments = emptyList(),
        )
    }

    private fun Path.deleteRecursively() {
        if (toFile().isDirectory) {
            toFile().listFiles()?.forEach { it.toPath().deleteRecursively() }
        }
        try {
            toFile().delete()
        } catch (e: Exception) {
            // Ignore cleanup failures in tests
        }
    }
}