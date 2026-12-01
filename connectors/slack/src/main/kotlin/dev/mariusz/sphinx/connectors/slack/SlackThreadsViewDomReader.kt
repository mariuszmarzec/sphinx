package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import java.net.URI
import java.time.Instant

/**
 * DOM selectors observed in sanitized Sphinx Lab captures (inventory schema v4,
 * 2026-11-22). View/list/message selectors support the passive Threads reader;
 * sidebar tree/tablist selectors scope the separate explicit navigation action.
 * The reader itself never clicks, scrolls or navigates.
 */
data class SlackThreadsDomSelectors(
    /** Sidebar semantics observed in the 2026-11-22 schema-v4 capture. */
    val sidebarTree: String = "[role='tree']",
    val sidebarTreeItems: String = "[role='treeitem']",
    val viewContainer: String = "[role='group'][aria-label='Threads']",
    val list: String = "[role='list']",
    val listItems: String = "[role='listitem'][data-qa='virtual-list-item']",
    val rootLink: String = "a[href*='/archives/']",
    val channelIdSelector: String = "[data-channel-id]",
    val channelIdAttribute: String = "data-channel-id",
    val messageContainer: String = "[data-qa='message_container']",
    val messageIdAttribute: String = "data-msg-ts",
    val messageConversationIdAttribute: String = "data-msg-channel-id",
    val messageTextSelector: String = "[data-qa='message_content']",
    val senderNameSelector: String = "[data-qa='message_sender_name']",
    val senderIdAttribute: String = "data-message-sender",
    val timestampSelector: String = "[data-ts]",
    val timestampAttribute: String = "data-ts",
    val messagePermalinkSelector: String = "a[data-ts][href*='/archives/']",
    val replyComposerSelector: String = "[data-qa='reply_container'] [data-qa='message_input'][data-thread-ts]",
    val replyComposerChannelIdAttribute: String = "data-channel-id",
    val replyComposerRootTimestampAttribute: String = "data-thread-ts",
    val mentionTargetSelector: String = "[data-member-id]",
    val mentionTargetAttribute: String = "data-member-id",
    /** Global app-shell navigation tabs, distinct from workspace sidebar tree items. */
    val sidebarTabList: String = "[role='tablist']",
    val sidebarTabs: String = "[role='tab']",
) {
    fun validate() {
        val values = listOf(
            sidebarTree, sidebarTreeItems, sidebarTabList, sidebarTabs, viewContainer, list, listItems, rootLink, channelIdSelector, channelIdAttribute,
            messageContainer, messageIdAttribute, messageConversationIdAttribute,
            messageTextSelector, senderNameSelector, senderIdAttribute, timestampSelector,
            timestampAttribute, messagePermalinkSelector, replyComposerSelector,
            replyComposerChannelIdAttribute, replyComposerRootTimestampAttribute,
            mentionTargetSelector, mentionTargetAttribute,
        )
        require(values.all(String::isNotBlank)) { "Global Slack Threads selectors must not be blank" }
    }
}

/** Read-only access to the currently open global Threads view. */
fun interface SlackThreadsViewReader {
    /**
     * Returns null when the global Threads view is not currently open or its
     * structure cannot be identified unambiguously. No navigation is attempted.
     */
    suspend fun readThreadsViewNow(): SlackThreadsViewSnapshot?

    /** Optional correlation hook for connector → Playwright diagnostics. */
    suspend fun readThreadsViewNow(traceId: String): SlackThreadsViewSnapshot? = readThreadsViewNow()
}

/**
 * Extracts global Threads entries from the evidence-backed list structure.
 *
 * Slack renders each thread as a heading list item (root permalink + channel ID),
 * followed by message list items and a reply-composer list item whose
 * data-thread-ts identifies the root. The composer is a group boundary, not a
 * reply message. Partial groups at the visible-list boundary are retained.
 */
internal object SlackThreadsViewDomReader {
    private val archiveRoot = Regex("^/archives/([CDG][A-Z0-9]{4,30})/p([0-9]{11,20})$")
    private val slackConversationId = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val HERE_MENTION = Regex("(?i)(?:^|\\s)@here\\b")

    fun capture(
        page: Page,
        currentPageUrl: String,
        selectors: SlackThreadsDomSelectors,
    ): SlackThreadsViewSnapshot? {
        selectors.validate()

        // The capture showed the Threads view group and the virtualized list in
        // separate DOM roots/portals. Verify the view marker first, then locate
        // exactly one list containing the observed root-heading structure.
        val view = page.locator(selectors.viewContainer)
        if (view.count() != 1 || !runCatching { view.isVisible }.getOrDefault(false)) return null

        val lists = page.locator(selectors.list)
        val matchingLists = buildList {
            for (index in 0 until lists.count()) {
                val candidate = lists.nth(index)
                if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                val rows = candidate.locator(selectors.listItems)
                if (rows.count() == 0) continue
                var hasRootHeading = false
                for (rowIndex in 0 until rows.count()) {
                    if (readRootIdentity(rows.nth(rowIndex), selectors) != null) {
                        hasRootHeading = true
                        break
                    }
                }
                if (hasRootHeading) add(candidate)
            }
        }
        if (matchingLists.size != 1) return null

        val rows = matchingLists.single().locator(selectors.listItems)
        // Slack can render the explicit Unread divider as a portal/sibling between
        // virtual list rows. Correlate only markers that fall inside this list's
        // document-order range; sidebar badges and unrelated unread UI are ignored.
        val unreadMarkerScan = unreadListRowIndexes(rows)
        val entries = mutableListOf<SlackThreadListEntrySnapshot>()
        var current: ThreadGroup? = null

        fun flush() {
            val group = current ?: return
            val latestReply = group.messages
                .asSequence()
                .filter { it.messageId != group.rootMessageTs }
                .mapNotNull { message ->
                    message.messageId?.toBigDecimalOrNull()?.let { it to message }
                }
                .maxByOrNull { it.first }
                ?.second
            entries += SlackThreadListEntrySnapshot(
                conversationId = group.conversationId,
                conversationName = group.conversationName,
                rootMessageTs = group.rootMessageTs,
                rootMessagePermalink = group.rootMessagePermalink,
                latestReply = latestReply,
                replyCount = null,
                unreadState = when {
                    group.unreadMarkerDetected -> SlackUnreadState.UNREAD
                    latestReply != null && group.hasConfirmedBoundary && unreadMarkerScan.hasExplicitMarkerInSelectedList -> SlackUnreadState.READ
                    else -> SlackUnreadState.UNKNOWN
                },
            )
            current = null
        }

        for (index in 0 until rows.count()) {
            val row = rows.nth(index)
            val root = readRootIdentity(row, selectors)
            if (root != null) {
                flush()
                current = ThreadGroup(
                    conversationId = root.conversationId,
                    conversationName = root.conversationName,
                    rootMessageTs = root.rootMessageTs,
                    rootMessagePermalink = SlackPermalinkResolver.resolve(
                        currentPageUrl = currentPageUrl,
                        rawHref = root.rawHref,
                        expectedConversationId = root.conversationId,
                        expectedMessageTimestamp = root.rootMessageTs,
                    ),
                    unreadMarkerDetected = index in unreadMarkerScan.rowIndexes,
                )
                continue
            }

            val group = current ?: continue
            if (index in unreadMarkerScan.rowIndexes) group.unreadMarkerDetected = true
            val composers = row.locator(selectors.replyComposerSelector)
            if (composers.count() > 0) {
                val composer = composers.first()
                val composerChannelId = composer.getAttribute(selectors.replyComposerChannelIdAttribute)
                val composerRootTs = composer.getAttribute(selectors.replyComposerRootTimestampAttribute)
                // Only a composer carrying the same root identity closes this
                // group. A mismatched sentinel is ignored rather than merged.
                if (composerChannelId == group.conversationId && composerRootTs == group.rootMessageTs) {
                    group.hasConfirmedBoundary = true
                    flush()
                }
                continue
            }

            val messages = row.locator(selectors.messageContainer)
            for (messageIndex in 0 until messages.count()) {
                val message = readMessage(
                    messages.nth(messageIndex),
                    group.conversationId,
                    currentPageUrl,
                    selectors,
                ) ?: continue
                group.messages += message
            }
        }
        flush()

        return SlackThreadsViewSnapshot(
            capturedAt = Instant.now(),
            navigationUnreadState = SlackUnreadState.UNKNOWN,
            entries = entries.distinctBy { it.conversationId to it.rootMessageTs },
            hasMore = null,
        )
    }

    /**
     * Finds explicit unread markers in the same visible list, including Slack's
     * portal-rendered divider that can sit between two `[role=listitem]` rows.
     *
     * A marker inside a row belongs to that row. A marker rendered between rows
     * belongs to the first following row. The document-order range guard excludes
     * unrelated sidebar unread badges elsewhere in the workspace shell.
     */
    private fun unreadListRowIndexes(rows: Locator): UnreadMarkerScan {
        val values = runCatching {
            rows.evaluateAll(
                """
                rows => {
                  if (!rows.length) return [[], false];
                  const unreadPattern =
                    /(^|[\s_-])unread([\s_-]|$)|unread[_-](badge|count|indicator)/;
                  const isUnreadMarker = element => {
                    for (let current = element, depth = 0;
                         current && depth < 5;
                         current = current.parentElement, depth += 1) {
                      const marker = [
                        current.getAttribute('aria-label') || '',
                        current.getAttribute('data-qa') || '',
                        current.getAttribute('data-testid') || '',
                        typeof current.className === 'string' ? current.className : ''
                      ].join(' ').toLowerCase();
                      if (unreadPattern.test(marker)) return true;
                    }
                    return false;
                  };
                  const isVisible = element => {
                    const rect = element.getBoundingClientRect();
                    const style = window.getComputedStyle(element);
                    return rect.width > 0 && rect.height > 0 &&
                      style.visibility !== 'hidden' && style.display !== 'none';
                  };
                  const isBefore = (left, right) =>
                    Boolean(left.compareDocumentPosition(right) & Node.DOCUMENT_POSITION_FOLLOWING);
                  const first = rows[0];
                  const last = rows[rows.length - 1];
                  const markers = Array.from(document.querySelectorAll('body *'))
                    .filter(element => isVisible(element) && isUnreadMarker(element));
                  const matched = new Set();
                  let explicitMarkerInSelectedList = false;

                  for (const marker of markers) {
                    const containingRow = rows.findIndex(row => row === marker || row.contains(marker));
                    if (containingRow >= 0) {
                      explicitMarkerInSelectedList = true;
                      matched.add(containingRow);
                      continue;
                    }
                    // Ignore sidebar badges and markers outside the selected list's
                    // first/last row range, even if they also contain "unread".
                    if (!isBefore(first, marker) || !isBefore(marker, last)) continue;
                    explicitMarkerInSelectedList = true;
                    const followingRow = rows.findIndex(row => isBefore(marker, row));
                    if (followingRow >= 0) matched.add(followingRow);
                  }
                  // Absence can support READ only when this same list proves that
                  // the explicit unread-marker detector is observing Slack's divider.
                  return [Array.from(matched), explicitMarkerInSelectedList];
                }
                """.trimIndent(),
            ) as? List<*> ?: emptyList<Any>()
        }.getOrDefault(emptyList())
        val rowIndexes = values.getOrNull(0) as? List<*> ?: emptyList<Any>()
        return UnreadMarkerScan(
            rowIndexes = rowIndexes.mapNotNull { (it as? Number)?.toInt() }.toSet(),
            hasExplicitMarkerInSelectedList = values.getOrNull(1) as? Boolean ?: false,
        )
    }

    private fun readRootIdentity(row: Locator, selectors: SlackThreadsDomSelectors): RootIdentity? =
        runCatching {
            if (row.locator(selectors.messageContainer).count() > 0 ||
                row.locator(selectors.replyComposerSelector).count() > 0
            ) return null

            val links = row.locator(selectors.rootLink)
            val channelNodes = row.locator(selectors.channelIdSelector)
            if (links.count() == 0 || channelNodes.count() == 0) return null

            val channelNode = channelNodes.first()
            val channelId = channelNode.getAttribute(selectors.channelIdAttribute)
                ?.takeIf(slackConversationId::matches) ?: return null
            val conversationName = runCatching {
                channelNode.innerText().trim().takeIf(String::isNotBlank)
            }.getOrNull()
            for (index in 0 until links.count()) {
                val href = links.nth(index).getAttribute("href") ?: continue
                val path = runCatching {
                    val uri = URI(href)
                    if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null ||
                        uri.rawFragment != null
                    ) return@runCatching null
                    uri.path
                }.getOrNull() ?: continue
                val match = archiveRoot.matchEntire(path) ?: continue
                val linkConversationId = match.groupValues[1]
                if (linkConversationId != channelId) continue
                val digits = match.groupValues[2].removePrefix("p")
                val timestamp = digits.take(10) + "." + digits.drop(10)
                if (timestamp.toBigDecimalOrNull() == null) continue
                return RootIdentity(channelId, conversationName, timestamp, href)
            }
            null
        }.getOrNull()

    private fun readMessage(
        message: Locator,
        expectedConversationId: String,
        currentPageUrl: String,
        selectors: SlackThreadsDomSelectors,
    ): SlackThreadMessageSnapshot? = runCatching {
        val messageId = message.getAttribute(selectors.messageIdAttribute)
            ?.takeIf(String::isNotBlank) ?: return null
        if (message.getAttribute(selectors.messageConversationIdAttribute) != expectedConversationId) {
            return null
        }

        val timestampNode = message.locator(selectors.timestampSelector)
        val timestamp = if (timestampNode.count() > 0) {
            timestampNode.first().getAttribute(selectors.timestampAttribute)
        } else {
            null
        }
        if (timestamp != null && timestamp.toBigDecimalOrNull() != messageId.toBigDecimalOrNull()) {
            return null
        }

        val sender = message.locator(selectors.senderNameSelector)
        val senderNode = sender.first()
        val senderId = if (sender.count() > 0) {
            senderNode.getAttribute(selectors.senderIdAttribute)?.takeIf(String::isNotBlank)
        } else {
            null
        }
        val senderName = if (sender.count() > 0) {
            runCatching { senderNode.innerText().trim().takeIf(String::isNotBlank) }.getOrNull()
        } else {
            null
        }
        val textNode = message.locator(selectors.messageTextSelector)
        val text = if (textNode.count() > 0) {
            runCatching { textNode.first().innerText() }.getOrDefault("")
        } else {
            ""
        }
        val permalinkNodes = message.locator(selectors.messagePermalinkSelector)
        val rawPermalink = if (permalinkNodes.count() > 0) {
            permalinkNodes.first().getAttribute("href")
        } else {
            null
        }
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
            ),
            mentionedUserIds = buildSet {
                val mentions = message.locator(selectors.mentionTargetSelector)
                for (index in 0 until mentions.count()) {
                    mentions.nth(index).getAttribute(selectors.mentionTargetAttribute)
                        ?.takeIf { it.matches(Regex("^U[A-Z0-9]{6,30}$")) }
                        ?.let(::add)
                }
            },
            hasHereMention = HERE_MENTION.containsMatchIn(text),
        )
    }.getOrNull()

    private data class UnreadMarkerScan(
        val rowIndexes: Set<Int>,
        val hasExplicitMarkerInSelectedList: Boolean,
    )

    private data class RootIdentity(
        val conversationId: String,
        val conversationName: String?,
        val rootMessageTs: String,
        val rawHref: String,
    )

    private data class ThreadGroup(
        val conversationId: String,
        val conversationName: String?,
        val rootMessageTs: String,
        val rootMessagePermalink: String?,
        var unreadMarkerDetected: Boolean = false,
        var hasConfirmedBoundary: Boolean = false,
        val messages: MutableList<SlackThreadMessageSnapshot> = mutableListOf(),
    )
}
