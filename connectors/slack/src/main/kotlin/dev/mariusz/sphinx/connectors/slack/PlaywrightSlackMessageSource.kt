package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import dev.mariusz.sphinx.application.MessageSource
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.IncomingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class PlaywrightSlackConfig(
    val workspaceName: String,
    val workspaceUrl: String,
    val currentUserId: String,
    val profileDirectory: Path,
    val selectors: SlackDomSelectors,
    /** Optional synthetic HTML fixture used by deterministic tests/local demos only. */
    val mockFixturePath: Path? = null,
    /** Include fixture history on the first scan; never enable this for a live workspace. */
    val emitExistingMessagesOnFirstScan: Boolean = false,
    val cursorFile: Path = profileDirectory.resolveSibling("slack-message-cursor.json"),
    val maxTrackedMessageIdsPerConversation: Int = 1_000,
    val pollIntervalMillis: Long = SlackBrowserConfigLoader.DEFAULT_POLL_INTERVAL_MILLIS,
    val maxConversationsPerCycle: Int = 100,
    val maxMessagesPerConversation: Int = 40,
    val navigationTimeoutMillis: Double = 12_000.0,
    val headless: Boolean = false,
) {
    init {
        require(workspaceName.isNotBlank())
        require(workspaceUrl.startsWith("https://")) { "Slack workspaceUrl must use HTTPS" }
        require(currentUserId.isNotBlank()) { "currentUserId must be configured" }
        require(pollIntervalMillis in SlackBrowserConfigLoader.MIN_POLL_INTERVAL_MILLIS..SlackBrowserConfigLoader.MAX_POLL_INTERVAL_MILLIS) {
            "pollIntervalMillis must be between ${SlackBrowserConfigLoader.MIN_POLL_INTERVAL_MILLIS} and ${SlackBrowserConfigLoader.MAX_POLL_INTERVAL_MILLIS} ms (inclusive), was $pollIntervalMillis"
        }
        require(maxConversationsPerCycle > 0)
        require(maxMessagesPerConversation > 0)
        require(maxTrackedMessageIdsPerConversation >= maxMessagesPerConversation)
        selectors.validate()
    }
}

/** Scan result carrier; top-level in this file so tests and subclasses can reference it. */
data class SlackScanResult(
    val conversationIds: Set<String>,
    val messages: List<SlackMessageSnapshot>,
)

/**
 * Reads Slack through the visible web application only.
 *
 * Every selector is injected from config because Slack's DOM has not yet been
 * verified against the operator's workspace. The source uses a persistent,
 * separately-owned Playwright browser profile and never reads Slack APIs.
 *
 * Scans are serialized through a single in-flight lock so that scheduled
 * ticks and on-demand MCP refreshes never navigate the browser concurrently.
 * Cursor advancement happens after each snapshot has been handed to downstream
 * processing, preserving the persistence boundary contract.
 */
open class PlaywrightSlackMessageSource(
    private val config: PlaywrightSlackConfig,
    private val onScanError: (Throwable) -> Unit = {},
) : MessageSource, AutoCloseable {
    override val sourceName: String = "slack-playwright"

    /** Maximum number of concurrent in-flight Playwright scans per instance (observability). */
    val maxConcurrentScans: AtomicInteger = AtomicInteger(0)
    private val activeScans: AtomicInteger = AtomicInteger(0)
    private val shuttingDown = AtomicBoolean(false)

    /** Reentrant blocking lock that serializes scheduled ticks and on-demand refreshOnce calls. */
    private val scanLock = Mutex()

    private val browserDispatcher: kotlinx.coroutines.ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "sphinx-slack-playwright").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    private var playwright: Playwright? = null
    private var context: BrowserContext? = null
    private var page: Page? = null

    fun observeSnapshots(): Flow<SlackMessageSnapshot> = flow {
        if (shuttingDown.get()) return@flow
        try {
            val cursor = withContext(browserDispatcher) { loadCursor() }
            val watcherStartedAt = Instant.now()

            while (currentCoroutineContext().isActive && !shuttingDown.get()) {
                try {
                    scanLock.withLock {
                        if (!shuttingDown.get()) {
                            runScanIteration(cursor, watcherStartedAt) { msg -> emit(msg) }
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    onScanError(error)
                }
                delay(config.pollIntervalMillis)
            }
        } finally {
            // Lock is released after each iteration; nothing to do here.
        }
    }

    override fun observeMessages(): Flow<IncomingMessage> = flow {
        val mapper = SlackMessageMapper(config.currentUserId)
        observeSnapshots().collect { emit(mapper.map(it)) }
    }

    /**
     * On-demand single-scan entry point used by MCP refresh requests.
     * Joins/serializes with an active scheduled tick via the same lock so no
     * concurrent Playwright navigation is possible.
     *
     * Cursors advance only after `onNewMessage` returns (post-processing).
     * If called while the scheduled collector is active, this call suspends
     * until the scheduled iteration finishes; it does not wait for the next
     * timer tick.
     */
    suspend fun refreshOnce(onNewMessage: suspend (SlackMessageSnapshot) -> Unit) {
        if (shuttingDown.get()) return
        scanLock.withLock {
            if (shuttingDown.get()) return@withLock
            val cursor = withContext(browserDispatcher) { loadCursor() }
            val watcherStartedAt = Instant.now()
            runScanIteration(cursor, watcherStartedAt, onNewMessage)
        }
    }

    private suspend fun runScanIteration(
        cursor: MutableMap<String, LinkedHashSet<String>>,
        watcherStartedAt: Instant,
        onNewMessage: suspend (SlackMessageSnapshot) -> Unit,
    ) {
        activeScans.incrementAndGet()
        maxConcurrentScans.updateAndGet { maxConcurrentScans.get().coerceAtLeast(activeScans.get()) }
        try {
            val scan = withContext(browserDispatcher) { scanOnce() }
            for (conversationId in scan.conversationIds) {
                val messages = scan.messages
                    .asSequence()
                    .filter { it.conversationId == conversationId }
                    .sortedBy { it.sentAt }
                    .toList()
                val knownIds = cursor[conversationId]
                if (knownIds == null) {
                    // First observation of an existing conversation establishes
                    // a baseline. Messages older than watcher start are not sent
                    // to Manul as a backlog. New conversations discovered later
                    // still pass messages created after this Sphinx process began.
                    val baselineIds = if (config.emitExistingMessagesOnFirstScan) {
                        linkedSetOf()
                    } else {
                        messages
                            .filter { it.sentAt.isBefore(watcherStartedAt) }
                            .takeLast(config.maxTrackedMessageIdsPerConversation)
                            .mapTo(linkedSetOf()) { it.messageTs }
                    }
                    cursor[conversationId] = baselineIds
                    withContext(browserDispatcher) { persistCursor(cursor) }
                }

                val seen = cursor.getValue(conversationId)
                val eligible = if (knownIds == null) {
                    if (config.emitExistingMessagesOnFirstScan) messages
                    else messages.filter { !it.sentAt.isBefore(watcherStartedAt) }
                } else {
                    messages
                }

                for (message in eligible) {
                    if (message.messageTs in seen) continue
                    // Process the message through the provided handler before advancing
                    // the cursor. This preserves the persistence/processing boundary:
                    // cursor only advances after successful inbox/log persistence.
                    // onNewMessage throwing means the cursor does NOT advance for this message.
                    try {
                        onNewMessage(message)
                    } catch (e: Exception) {
                        onScanError(e)
                        // Cursor not advanced — same message will be re-offered on next scan.
                        continue
                    }
                    seen += message.messageTs
                    while (seen.size > config.maxTrackedMessageIdsPerConversation) {
                        seen.remove(seen.first())
                    }
                    withContext(browserDispatcher) { persistCursor(cursor) }
                }
            }
        } finally {
            activeScans.decrementAndGet()
        }
    }

    /** Test hook: subclasses can override to provide deterministic scan results without a real browser. */
    protected open suspend fun scanOnce(): SlackScanResult {
        val activePage = ensureBrowser()
        val selectors = config.selectors
        config.mockFixturePath?.let { fixture ->
            require(Files.isRegularFile(fixture)) { "Configured Slack mock fixture does not exist: $fixture" }
            activePage.setContent(Files.readString(fixture))
        }

        val navigation = activePage.locator(selectors.conversationItems)
        val navigationCount = navigation.count()
        if (navigationCount == 0) {
            throw IllegalStateException(
                "No Slack conversation items matched the configured DOM selector. Confirm that Slack is signed in and re-check the selector profile.",
            )
        }

        data class ConversationTarget(
            val id: String,
            val name: String,
            val kind: ConversationKind,
            val url: String,
        )

        val targets = buildList {
            val limit = minOf(navigationCount, config.maxConversationsPerCycle)
            for (index in 0 until limit) {
                val item = navigation.nth(index)
                val href = item.getAttribute("href")?.takeIf(String::isNotBlank) ?: continue
                val resolvedUrl = URI(config.workspaceUrl).resolve(href)
                val id = item.getAttribute(selectors.conversationIdAttribute)
                    ?.takeIf(String::isNotBlank)
                    ?: resolvedUrl.path.substringAfterLast('/').takeIf(String::isNotBlank)
                    ?: continue
                val kindText = item.getAttribute(selectors.conversationKindAttribute)?.takeIf(String::isNotBlank) ?: continue
                val name = runCatching { item.innerText().trim() }.getOrDefault(id)
                add(
                    ConversationTarget(
                        id = id,
                        name = name,
                        kind = parseConversationKind(kindText),
                        url = resolvedUrl.toString(),
                    ),
                )
            }
        }

        val collected = ArrayList<SlackMessageSnapshot>()
        for (target in targets.distinctBy { it.id }) {
            if (config.mockFixturePath == null) activePage.navigate(target.url)
            activePage.setDefaultTimeout(config.navigationTimeoutMillis)
            val allContainers = activePage.locator(selectors.messageContainers)
            val containers = buildList {
                for (index in 0 until allContainers.count()) {
                    val candidate = allContainers.nth(index)
                    val conversationAttribute = selectors.messageConversationIdAttribute
                    if (conversationAttribute == null ||
                        candidate.getAttribute(conversationAttribute) == target.id
                    ) {
                        add(candidate)
                    }
                }
            }
            val count = containers.size
            if (count == 0) continue

            val title = activePage.locator(selectors.conversationTitle)
            val conversationName = if (config.mockFixturePath != null) {
                target.name
            } else if (title.count() > 0) {
                runCatching { title.first().innerText().trim() }.getOrDefault(target.name).ifBlank { target.name }
            } else {
                target.name
            }

            val startIndex = maxOf(0, count - config.maxMessagesPerConversation)
            for (index in startIndex until count) {
                val message = containers[index]
                val messageId = message.getAttribute(selectors.messageIdAttribute)?.takeIf(String::isNotBlank) ?: continue
                val text = innerText(message, selectors.messageText)
                if (text.isBlank()) continue

                val senderId = attribute(message, selectors.senderIdSelector, selectors.senderIdAttribute)?.takeIf(String::isNotBlank) ?: continue
                val senderName = innerText(message, selectors.senderName).ifBlank { "Unknown sender" }
                val timestampValue = attribute(message, selectors.timestampSelector, selectors.timestampAttribute)
                    ?: continue
                val sentAt = parseSlackTimestamp(timestampValue) ?: continue
                val permalink = selectors.permalinkSelector?.let { href(message, it) }
                val threadRoot = selectors.threadRootAttribute?.let { message.getAttribute(it) }
                val renderedThreadMessages = readThreadMessages(message, selectors)
                val threadContext = selectors.threadContextSelector
                    ?.let { innerText(message, it).ifBlank { null } }
                    ?: renderedThreadMessages.takeIf { it.isNotEmpty() }
                        ?.joinToString("\n") { "${it.senderName ?: it.senderId ?: "Unknown"}: ${it.text}" }
                val mentionIds = selectorAttributeValues(
                    message,
                    selectors.mentionTargetSelector,
                    selectors.mentionTargetAttribute,
                )
                val attachments = readAttachments(message, selectors)
                val threadMessages = when {
                    renderedThreadMessages.isNotEmpty() -> renderedThreadMessages
                    threadContext != null -> listOf(
                        SlackThreadMessageSnapshot(
                            messageId = threadRoot,
                            senderId = null,
                            senderName = null,
                            sentAt = null,
                            text = threadContext,
                            permalink = null,
                        ),
                    )
                    else -> emptyList()
                }

                val rootSnapshot = SlackMessageSnapshot(
                    workspaceName = config.workspaceName,
                    workspaceUrl = config.workspaceUrl,
                    conversationId = target.id,
                    conversationName = conversationName,
                    conversationKind = target.kind,
                    messageTs = messageId,
                    senderId = senderId,
                    senderDisplayName = senderName,
                    senderUsername = null,
                    text = text,
                    sentAt = sentAt,
                    collectedAt = Instant.now(),
                    permalink = permalink,
                    threadRootTs = threadRoot,
                    threadContextText = threadContext,
                    threadMessages = threadMessages,
                    mentionedUserIds = mentionIds,
                    hasHereMention = HERE_MENTION.containsMatchIn(text),
                    attachments = attachments,
                )
                collected += rootSnapshot

                // A thread reply is a message in its own right. Emit it with
                // its own timestamp/ID so a new @mention in an old thread is
                // not hidden behind an already-seen root message ID.
                for (reply in renderedThreadMessages) {
                    val replyId = reply.messageId?.takeIf(String::isNotBlank) ?: continue
                    if (replyId == messageId) continue
                    val replySenderId = reply.senderId?.takeIf(String::isNotBlank) ?: continue
                    val replySentAt = reply.sentAt?.let(::parseSlackTimestamp) ?: continue
                    val replyName = reply.senderName?.takeIf(String::isNotBlank) ?: "Unknown sender"
                    val replyContext = buildString {
                        append("Parent message: ")
                        append(text)
                        if (threadMessages.isNotEmpty()) {
                            append("\nThread replies:")
                            threadMessages.forEach { threadMessage ->
                                append("\n")
                                append(threadMessage.senderName ?: threadMessage.senderId ?: "Unknown sender")
                                append(": ")
                                append(threadMessage.text)
                            }
                        }
                    }
                    collected += rootSnapshot.copy(
                        messageTs = replyId,
                        senderId = replySenderId,
                        senderDisplayName = replyName,
                        text = reply.text,
                        sentAt = replySentAt,
                        permalink = reply.permalink ?: permalink,
                        threadRootTs = threadRoot ?: messageId,
                        threadContextText = replyContext,
                        mentionedUserIds = reply.mentionedUserIds,
                        hasHereMention = reply.hasHereMention,
                        attachments = reply.attachments,
                    )
                }
            }
        }

        // Return the browser to the workspace landing view so the next poll
        // starts from the same navigation surface.
        if (config.mockFixturePath == null) activePage.navigate(config.workspaceUrl)
        return SlackScanResult(
            conversationIds = targets.mapTo(linkedSetOf()) { it.id },
            messages = collected,
        )
    }

    

    private fun loadCursor(): MutableMap<String, LinkedHashSet<String>> {
        if (!Files.isRegularFile(config.cursorFile)) return linkedMapOf()
        val parsed = Json.parseToJsonElement(config.cursorFile.toFile().readText()).jsonObject
        return parsed.mapValuesTo(linkedMapOf()) { (_, value) ->
            value.jsonArray.mapNotNullTo(linkedSetOf()) { it.jsonPrimitive.contentOrNull }
        }
    }

    private fun persistCursor(cursor: Map<String, Set<String>>) {
        val target = config.cursorFile.toAbsolutePath()
        Files.createDirectories(target.parent)
        val json = buildJsonObject {
            cursor.forEach { (conversationId, messageIds) ->
                put(
                    conversationId,
                    JsonArray(messageIds.map(::JsonPrimitive)),
                )
            }
        }.toString()
        val temporary = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.writeString(temporary, json)
        runCatching {
            Files.setPosixFilePermissions(target.parent, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(temporary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        }
        try {
            Files.move(
                temporary,
                target,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun ensureBrowser(): Page {
        page?.let { return it }

        Files.createDirectories(config.profileDirectory)
        val pw = Playwright.create()
        val options = com.microsoft.playwright.BrowserType.LaunchPersistentContextOptions()
            .setHeadless(config.headless)
            .setArgs(listOf("--start-maximized"))
        val browserContext = pw.chromium().launchPersistentContext(config.profileDirectory, options)
        val activePage = browserContext.pages().firstOrNull() ?: browserContext.newPage()
        activePage.setDefaultNavigationTimeout(config.navigationTimeoutMillis)
        if (config.mockFixturePath == null) activePage.navigate(config.workspaceUrl)

        playwright = pw
        context = browserContext
        page = activePage
        return activePage
    }

    private fun parseConversationKind(value: String): ConversationKind = when (value.lowercase()) {
        "im", "dm", "direct_message", "direct-message" -> ConversationKind.DIRECT_MESSAGE
        "mpim", "group_dm", "group-direct-message", "group_direct_message" -> ConversationKind.GROUP_DIRECT_MESSAGE
        "private_channel", "private-channel", "private" -> ConversationKind.PRIVATE_CHANNEL
        "channel", "public_channel", "public-channel", "public" -> ConversationKind.PUBLIC_CHANNEL
        else -> throw IllegalArgumentException("Unsupported Slack conversation kind '$value' from configured DOM attribute")
    }

    private fun innerText(parent: Locator, selector: String): String =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) "" else locator.first().innerText().trim()
        }.getOrDefault("")

    private fun attribute(parent: Locator, selector: String, name: String): String? =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) null else locator.first().getAttribute(name)
        }.getOrNull()

    private fun href(parent: Locator, selector: String): String? =
        runCatching {
            val locator = parent.locator(selector)
            if (locator.count() == 0) null else locator.first().getAttribute("href")
        }.getOrNull()

    private fun selectorAttributeValues(
        parent: Locator,
        selector: String?,
        attribute: String?,
    ): Set<String> {
        if (selector == null || attribute == null) return emptySet()
        val locator = parent.locator(selector)
        return buildSet {
            for (index in 0 until locator.count()) {
                locator.nth(index).getAttribute(attribute)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }

    private fun readThreadMessages(
        parent: Locator,
        selectors: SlackDomSelectors,
    ): List<SlackThreadMessageSnapshot> {
        val containersSelector = selectors.threadMessageContainers ?: return emptyList()
        val messageIdAttribute = selectors.threadMessageIdAttribute ?: return emptyList()
        val senderIdSelector = selectors.threadMessageSenderIdSelector ?: return emptyList()
        val senderIdAttribute = selectors.threadMessageSenderIdAttribute ?: return emptyList()
        val senderNameSelector = selectors.threadMessageSenderNameSelector ?: return emptyList()
        val timestampSelector = selectors.threadMessageTimestampSelector ?: return emptyList()
        val timestampAttribute = selectors.threadMessageTimestampAttribute ?: return emptyList()
        val textSelector = selectors.threadMessageTextSelector ?: return emptyList()
        val containers = parent.locator(containersSelector)
        return buildList {
            for (index in 0 until containers.count()) {
                val item = containers.nth(index)
                val text = innerText(item, textSelector)
                if (text.isBlank()) continue
                add(
                    SlackThreadMessageSnapshot(
                        messageId = item.getAttribute(messageIdAttribute),
                        senderId = attribute(item, senderIdSelector, senderIdAttribute),
                        senderName = innerText(item, senderNameSelector).ifBlank { null },
                        sentAt = attribute(item, timestampSelector, timestampAttribute),
                        text = text,
                        permalink = selectors.threadMessagePermalinkSelector?.let { href(item, it) },
                        mentionedUserIds = selectorAttributeValues(
                            item,
                            selectors.mentionTargetSelector,
                            selectors.mentionTargetAttribute,
                        ),
                        hasHereMention = HERE_MENTION.containsMatchIn(text),
                        attachments = readAttachments(item, selectors),
                    ),
                )
            }
        }
    }

    private fun readAttachments(
        parent: Locator,
        selectors: SlackDomSelectors,
    ): List<SlackAttachmentSnapshot> {
        val selector = selectors.attachmentSelector ?: return emptyList()
        val nameSelector = selectors.attachmentNameSelector
        val locator = parent.locator(selector)
        return buildList {
            for (index in 0 until locator.count()) {
                val item = locator.nth(index)
                val url = item.getAttribute("href")?.takeIf(String::isNotBlank) ?: continue
                val name = nameSelector?.let { innerText(item, it).ifBlank { null } }
                add(SlackAttachmentSnapshot(name, url))
            }
        }
    }

    private fun parseSlackTimestamp(value: String): Instant? {
        runCatching { Instant.parse(value) }.getOrNull()?.let { return it }
        runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()?.let { return it }
        val epoch = value.toDoubleOrNull() ?: return null
        val seconds = epoch.toLong()
        val nanos = ((epoch - seconds) * 1_000_000_000).toLong().coerceIn(0, 999_999_999)
        return runCatching { Instant.ofEpochSecond(seconds, nanos) }.getOrNull()
    }

    override fun close() {
        shuttingDown.set(true)
        // Wait up to 30s for an in-flight scan to finish before destroying the browser.
        try {
            runBlocking {
                withTimeoutOrNull(30_000) {
                    scanLock.withLock { Unit }
                }
            }
        } catch (e: CancellationException) {
            throw e
        }
        // Now it's safe to close the browser on the browser dispatcher.
        runBlocking {
            withContext(browserDispatcher) {
                runCatching { context?.close() }
                runCatching { playwright?.close() }
                context = null
                playwright = null
                page = null
            }
        }
        browserDispatcher.close()
    }

    private companion object {
        val HERE_MENTION = Regex("(?i)(?:^|\\s)@here\\b")
    }
}