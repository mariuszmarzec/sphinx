package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.net.URI
import java.time.Instant

/**
 * Resolves a reply composer by opening the thread from the exact root message in the
 * already-active conversation. Unlike [SlackThreadReplyComposerResolver], this path does
 * not require the global Threads feed and works for channel, 1:1 DM and Group DM roots.
 *
 * The caller must independently verify the active conversation, peer/member identity,
 * positive READ evidence and outbound authorization before invoking this resolver.
 */
internal enum class SlackConversationThreadPaneStatus {
    AVAILABLE,
    WORKSPACE_MISMATCH,
    INVALID_THREAD_REFERENCE,
    ROOT_NOT_VISIBLE,
    ROOT_AMBIGUOUS,
    OPEN_BUTTON_NOT_FOUND,
    OPEN_BUTTON_AMBIGUOUS,
    OPEN_OUTCOME_UNKNOWN,
    THREAD_PANE_NOT_OPEN,
    THREAD_PANE_AMBIGUOUS,
    ROOT_NOT_CONFIRMED,
    COMPOSER_NOT_FOUND,
    COMPOSER_AMBIGUOUS,
    REPLY_CONTAINER_NOT_FOUND,
    REPLY_CONTAINER_AMBIGUOUS,
    EDITOR_NOT_FOUND,
    EDITOR_AMBIGUOUS,
    SEND_CONTROL_NOT_CONFIRMED,
}

/** A read of the exact selected thread pane and its single canonical reply composer. */
internal data class SlackConversationThreadPaneReadResult(
    val status: SlackConversationThreadPaneStatus,
    val composer: SlackThreadReplyComposerResolution? = null,
    val snapshot: SlackThreadsViewSnapshot? = null,
    val rootObservationCount: Int = 0,
)

/**
 * Slack's normal conversation UI opens a thread from the root message's "Reply in thread"
 * action. After the click, the pane's reply composer is bound by both conversation ID and
 * root timestamp. The pane/root/composer must all be unique before any draft is changed.
 */
internal object SlackConversationThreadPaneResolver {
    private val slackConversationId = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val slackTimestamp = Regex("^\\d{10}\\.\\d{6}$")
    private val slackWorkspaceRoute = Regex("^/client/(T[A-Z0-9]{6,30})(?:/.*)?$")

    fun openOrRead(
        page: Page,
        thread: ThreadReference,
        expectedWorkspace: WorkspaceReference,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        conversationMessageContainerSelector: String,
        conversationMessageIdAttribute: String,
        conversationMessageConversationIdAttribute: String,
        selectors: SlackThreadsDomSelectors,
        openIfMissing: Boolean,
        timeoutMillis: Long,
    ): SlackConversationThreadPaneReadResult {
        runCatching { selectors.validate() }.getOrElse {
            return failure(SlackConversationThreadPaneStatus.THREAD_PANE_NOT_OPEN)
        }
        val root = thread.rootMessage
        val conversation = root.conversation
        val workspace = conversation.workspace
        if (workspace.provider.id.value != "slack" ||
            expectedWorkspace.provider.id.value != "slack" ||
            workspace.provider.id != expectedWorkspace.provider.id ||
            workspace.id != expectedWorkspace.id
        ) return failure(SlackConversationThreadPaneStatus.WORKSPACE_MISMATCH)

        val activeWorkspaceId = runCatching {
            val uri = URI(currentPageUrl)
            if (uri.scheme != "https" || uri.userInfo != null || (uri.port != -1 && uri.port != 443)) {
                null
            } else {
                slackWorkspaceRoute.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
            }
        }.getOrNull()
        if (activeWorkspaceId != expectedWorkspace.id.value) {
            return failure(SlackConversationThreadPaneStatus.WORKSPACE_MISMATCH)
        }

        val conversationId = conversation.id.value
        val rootTimestamp = root.id.value
        val kindMatchesId = when {
            conversationId.startsWith("C") ->
                conversation.kind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
            conversationId.startsWith("D") -> conversation.kind == ConversationKind.DIRECT_MESSAGE
            conversationId.startsWith("G") -> conversation.kind == ConversationKind.GROUP_DIRECT_MESSAGE
            else -> false
        }
        if (!slackConversationId.matches(conversationId) ||
            !slackTimestamp.matches(rootTimestamp) ||
            !kindMatchesId ||
            conversationMessageContainerSelector.isBlank() ||
            conversationMessageIdAttribute.isBlank() ||
            conversationMessageConversationIdAttribute.isBlank()
        ) return failure(SlackConversationThreadPaneStatus.INVALID_THREAD_REFERENCE)

        val existing = inspectOpenPane(
            page = page,
            conversationId = conversationId,
            rootTimestamp = rootTimestamp,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            selectors = selectors,
        )
        if (existing.status != SlackConversationThreadPaneStatus.THREAD_PANE_NOT_OPEN) return existing
        if (!openIfMissing) return existing

        val rootMessages = page.locator(conversationMessageContainerSelector)
        val matchingRoots = buildList {
            for (index in 0 until rootMessages.count()) {
                val message = rootMessages.nth(index)
                if (!runCatching { message.isVisible }.getOrDefault(false)) continue
                if (message.getAttribute(conversationMessageIdAttribute) == rootTimestamp &&
                    message.getAttribute(conversationMessageConversationIdAttribute) == conversationId
                ) add(message)
            }
        }
        val rootMessage = matchingRoots.singleOrNull() ?: return failure(
            if (matchingRoots.isEmpty()) {
                SlackConversationThreadPaneStatus.ROOT_NOT_VISIBLE
            } else {
                SlackConversationThreadPaneStatus.ROOT_AMBIGUOUS
            },
        )

        val openButton = try {
            rootMessage.hover()
            rootMessage.locator(selectors.conversationReplyInThreadButtonSelector)
        } catch (_: Exception) {
            return failure(SlackConversationThreadPaneStatus.OPEN_BUTTON_NOT_FOUND)
        }
        if (openButton.count() != 1) {
            return failure(
                if (openButton.count() == 0) {
                    SlackConversationThreadPaneStatus.OPEN_BUTTON_NOT_FOUND
                } else {
                    SlackConversationThreadPaneStatus.OPEN_BUTTON_AMBIGUOUS
                },
            )
        }
        val button = openButton.first()
        if (!runCatching { button.isVisible && button.isEnabled }.getOrDefault(false)) {
            return failure(SlackConversationThreadPaneStatus.OPEN_BUTTON_NOT_FOUND)
        }
        try {
            // A single, exact message-action click. Never retry an ambiguous open.
            button.click(Locator.ClickOptions().setTimeout(timeoutMillis.toDouble()))
        } catch (_: Exception) {
            return failure(SlackConversationThreadPaneStatus.OPEN_OUTCOME_UNKNOWN)
        }

        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(1L) * 1_000_000L
        while (System.nanoTime() < deadline) {
            val opened = inspectOpenPane(
                page = page,
                conversationId = conversationId,
                rootTimestamp = rootTimestamp,
                currentPageUrl = currentPageUrl,
                configuredWorkspaceUrl = configuredWorkspaceUrl,
                selectors = selectors,
            )
            if (opened.status != SlackConversationThreadPaneStatus.THREAD_PANE_NOT_OPEN) return opened
            page.waitForTimeout(50.0)
        }
        return failure(SlackConversationThreadPaneStatus.THREAD_PANE_NOT_OPEN)
    }

    private fun inspectOpenPane(
        page: Page,
        conversationId: String,
        rootTimestamp: String,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): SlackConversationThreadPaneReadResult {
        val panes = page.locator(selectors.conversationThreadPaneSelector)
        val visiblePanes = buildList {
            for (index in 0 until panes.count()) {
                val pane = panes.nth(index)
                if (runCatching { pane.isVisible }.getOrDefault(false)) add(pane)
            }
        }
        val matching = mutableListOf<Locator>()
        for (pane in visiblePanes) {
            val composers = pane.locator(selectors.replyComposerSelector)
            for (index in 0 until composers.count()) {
                val candidate = composers.nth(index)
                if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                if (candidate.getAttribute(selectors.replyComposerChannelIdAttribute) == conversationId &&
                    candidate.getAttribute(selectors.replyComposerRootTimestampAttribute) == rootTimestamp
                ) matching += candidate
            }
        }
        if (matching.isEmpty()) return failure(SlackConversationThreadPaneStatus.THREAD_PANE_NOT_OPEN)
        if (matching.size != 1) return failure(SlackConversationThreadPaneStatus.COMPOSER_AMBIGUOUS)

        val composer = matching.single()
        val owningPanes = visiblePanes.filter { pane ->
            runCatching {
                val paneComposers = pane.locator(selectors.replyComposerSelector)
                (0 until paneComposers.count()).any { index ->
                    val candidate = paneComposers.nth(index)
                    candidate.getAttribute(selectors.replyComposerChannelIdAttribute) == conversationId &&
                        candidate.getAttribute(selectors.replyComposerRootTimestampAttribute) == rootTimestamp
                }
            }.getOrDefault(false)
        }
        if (owningPanes.size != 1) return failure(SlackConversationThreadPaneStatus.THREAD_PANE_AMBIGUOUS)
        val pane = owningPanes.single()

        val paneMessages = pane.locator(selectors.messageContainer)
        val rootMessages = buildList {
            for (index in 0 until paneMessages.count()) {
                val message = paneMessages.nth(index)
                if (!runCatching { message.isVisible }.getOrDefault(false)) continue
                if (message.getAttribute(selectors.messageConversationIdAttribute) == conversationId &&
                    message.getAttribute(selectors.messageIdAttribute) == rootTimestamp
                ) add(message)
            }
        }
        val rootNode = rootMessages.singleOrNull() ?: return failure(
            if (rootMessages.isEmpty()) {
                SlackConversationThreadPaneStatus.ROOT_NOT_CONFIRMED
            } else {
                SlackConversationThreadPaneStatus.ROOT_AMBIGUOUS
            },
        )
        val rootMessage = readMessage(
            message = rootNode,
            expectedConversationId = conversationId,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            selectors = selectors,
        ) ?: return failure(SlackConversationThreadPaneStatus.ROOT_NOT_CONFIRMED)

        val messages = buildList {
            for (index in 0 until paneMessages.count()) {
                val message = paneMessages.nth(index)
                if (!runCatching { message.isVisible }.getOrDefault(false)) continue
                if (message.getAttribute(selectors.messageConversationIdAttribute) != conversationId) continue
                readMessage(
                    message = message,
                    expectedConversationId = conversationId,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                    selectors = selectors,
                )?.let(::add)
            }
        }
        val replies = messages.filter { it.messageId != rootTimestamp }
        val latestReply = replies.maxByOrNull { it.messageId?.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO }

        val containers = composer.locator("xpath=ancestor::*[@data-qa='reply_container'][1]")
        if (containers.count() != 1 ||
            !runCatching { containers.first().isVisible }.getOrDefault(false)
        ) return failure(SlackConversationThreadPaneStatus.REPLY_CONTAINER_NOT_FOUND)
        val replyContainer = containers.first()

        val explicitEditors = composer.locator(selectors.replyComposerEditableSelector)
        val visibleExplicitEditors = buildList {
            for (index in 0 until explicitEditors.count()) {
                val editor = explicitEditors.nth(index)
                if (runCatching { editor.isVisible }.getOrDefault(false)) add(editor)
            }
        }
        val visibleEditors = if (visibleExplicitEditors.isNotEmpty()) {
            visibleExplicitEditors
        } else {
            val fallbackEditors = composer.locator(selectors.replyComposerFallbackEditorSelector)
            buildList {
                for (index in 0 until fallbackEditors.count()) {
                    val editor = fallbackEditors.nth(index)
                    if (runCatching { editor.isVisible }.getOrDefault(false)) add(editor)
                }
            }
        }
        if (visibleEditors.isEmpty()) return failure(SlackConversationThreadPaneStatus.EDITOR_NOT_FOUND)
        if (visibleEditors.size != 1) return failure(SlackConversationThreadPaneStatus.EDITOR_AMBIGUOUS)

        val sendButtons = replyContainer.locator(selectors.replyComposerSendButtonSelector)
        val visibleSendButtons = buildList {
            for (index in 0 until sendButtons.count()) {
                val button = sendButtons.nth(index)
                if (runCatching { button.isVisible }.getOrDefault(false)) add(button)
            }
        }
        if (visibleSendButtons.size != 1) {
            return failure(SlackConversationThreadPaneStatus.SEND_CONTROL_NOT_CONFIRMED)
        }
        val sendButton = visibleSendButtons.single()

        val rootEntry = SlackThreadListEntrySnapshot(
            conversationId = conversationId,
            conversationName = null,
            rootMessageTs = rootTimestamp,
            rootMessagePermalink = rootMessage.permalink,
            latestReply = latestReply,
            replyCount = replies.size,
            observedReplyMessageIds = replies.mapNotNull { it.messageId }.toSet(),
        )
        val resolution = SlackThreadReplyComposerResolution(
            status = SlackThreadReplyComposerResolutionStatus.RESOLVED,
            root = rootEntry,
            composer = composer,
            editor = visibleEditors.single(),
            replyContainer = replyContainer,
            sendButton = sendButton,
            renderings = listOf(
                SlackThreadReplyComposerRendering(
                    composer = composer,
                    replyContainer = replyContainer,
                    editor = visibleEditors.single(),
                    sendButton = sendButton,
                    listComposerRootCount = 1,
                    canonicalThreadsListRendering = true,
                ),
            ),
        )
        return SlackConversationThreadPaneReadResult(
            status = SlackConversationThreadPaneStatus.AVAILABLE,
            composer = resolution,
            snapshot = SlackThreadsViewSnapshot(
                capturedAt = Instant.now(),
                entries = listOf(rootEntry),
            ),
            rootObservationCount = 1,
        )
    }

    private fun readMessage(
        message: Locator,
        expectedConversationId: String,
        currentPageUrl: String,
        configuredWorkspaceUrl: String?,
        selectors: SlackThreadsDomSelectors,
    ): SlackThreadMessageSnapshot? = runCatching {
        val messageId = message.getAttribute(selectors.messageIdAttribute)
            ?.takeIf(slackTimestamp::matches) ?: return null
        if (message.getAttribute(selectors.messageConversationIdAttribute) != expectedConversationId) return null

        val timestampNodes = message.locator(selectors.timestampSelector)
        val timestamp = if (timestampNodes.count() > 0) {
            timestampNodes.first().getAttribute(selectors.timestampAttribute)
        } else {
            null
        }
        if (timestamp != null && timestamp.toBigDecimalOrNull() != messageId.toBigDecimalOrNull()) return null

        val senderNodes = message.locator(selectors.senderNameSelector)
        val senderNode = senderNodes.firstOrNullVisible()
        val senderId = senderNode?.getAttribute(selectors.senderIdAttribute)?.takeIf {
            it.matches(Regex("^U[A-Z0-9]{4,30}$"))
        }
        val senderName = senderNode?.let {
            runCatching { it.innerText().trim().takeIf(String::isNotBlank) }.getOrNull()
        }
        val textNodes = message.locator(selectors.messageTextSelector)
        val text = if (textNodes.count() > 0) {
            runCatching { textNodes.first().innerText() }.getOrDefault("")
        } else {
            ""
        }
        val permalinkNodes = message.locator(selectors.messagePermalinkSelector)
        val rawPermalink = permalinkNodes.firstOrNullVisible()?.getAttribute("href")
        SlackThreadMessageSnapshot(
            messageId = messageId,
            senderId = senderId,
            senderName = senderName,
            sentAt = timestamp,
            text = text,
            permalink = SlackPermalinkResolver.resolve(
                currentPageUrl = currentPageUrl,
                rawHref = rawPermalink,
                expectedConversationId = expectedConversationId,
                expectedMessageTimestamp = messageId,
                configuredWorkspaceUrl = configuredWorkspaceUrl,
            ),
            mentionedUserIds = buildSet {
                val mentions = message.locator(selectors.mentionTargetSelector)
                for (index in 0 until mentions.count()) {
                    mentions.nth(index).getAttribute(selectors.mentionTargetAttribute)
                        ?.takeIf { it.matches(Regex("^U[A-Z0-9]{4,30}$")) }
                        ?.let(::add)
                }
            },
        )
    }.getOrNull()

    private fun Locator.firstOrNullVisible(): Locator? {
        for (index in 0 until count()) {
            val candidate = nth(index)
            if (runCatching { candidate.isVisible }.getOrDefault(false)) return candidate
        }
        return null
    }

    private fun failure(status: SlackConversationThreadPaneStatus) =
        SlackConversationThreadPaneReadResult(status = status)
}
