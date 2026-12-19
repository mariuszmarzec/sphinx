package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.WorkspaceReference
import java.net.URI

/**
 * Structural outcome of resolving a thread-specific reply editor.
 *
 * RESOLVED identifies the canonical reply composer inside the global Threads list item.
 * Slack may mirror that composer in the right-hand Thread detail pane; those renderings
 * are retained separately and must agree on draft/Send state before the canonical control
 * is clicked. This does not authorize a send.
 */
internal enum class SlackThreadReplyComposerResolutionStatus {
    RESOLVED,
    WORKSPACE_MISMATCH,
    CONVERSATION_MISMATCH,
    INVALID_THREAD_REFERENCE,
    THREADS_VIEW_NOT_CONFIRMED,
    ROOT_NOT_FOUND,
    ROOT_AMBIGUOUS,
    REPLY_LIST_NOT_FOUND,
    REPLY_LIST_AMBIGUOUS,
    COMPOSER_NOT_FOUND,
    COMPOSER_AMBIGUOUS,
    REPLY_CONTAINER_NOT_FOUND,
    REPLY_CONTAINER_AMBIGUOUS,
    EDITOR_NOT_FOUND,
    EDITOR_AMBIGUOUS,
    SEND_CONTROL_AMBIGUOUS,
}

/** One visible rendering of the same Slack thread reply composer. */
internal data class SlackThreadReplyComposerRendering(
    val composer: Locator,
    val replyContainer: Locator,
    val editor: Locator,
    val sendButton: Locator?,
    /** True only for the rendering nested in the list containing the exact root heading. */
    val canonicalThreadsListRendering: Boolean,
)

/** A read-only binding between one explicit root reference and its rendered reply editor. */
internal data class SlackThreadReplyComposerResolution(
    val status: SlackThreadReplyComposerResolutionStatus,
    val root: SlackThreadListEntrySnapshot? = null,
    val composer: Locator? = null,
    val editor: Locator? = null,
    val replyContainer: Locator? = null,
    val sendButton: Locator? = null,
    val renderings: List<SlackThreadReplyComposerRendering> = emptyList(),
)

/**
 * Resolves the reply editor for an explicit Slack ThreadReference from the
 * currently open, evidence-backed global Threads view.
 *
 * The canonical composer must be in the one visible list that contains the exact root
 * heading. Slack also mirrors the same composer in a separate detail-pane list; at most
 * one such mirror is accepted, and every rendering must have its own reply_container and
 * editor. The sender separately verifies that their draft and Send states stay synchronized.
 */
internal object SlackThreadReplyComposerResolver {
    private val slackConversationId = Regex("^[CDG][A-Z0-9]{4,30}$")
    private val slackWorkspaceRoute = Regex("^/client/(T[A-Z0-9]{6,30})(?:/.*)?$")
    private val slackTimestamp = Regex("^\\d{10}\\.\\d{6}$")

    fun resolve(
        page: Page,
        thread: ThreadReference,
        expectedWorkspace: WorkspaceReference,
        expectedConversationId: String,
        currentPageUrl: String,
        configuredWorkspaceUrl: String? = null,
        selectors: SlackThreadsDomSelectors = SlackThreadsDomSelectors(),
    ): SlackThreadReplyComposerResolution {
        selectors.validate()

        val rootReference = thread.rootMessage
        val rootConversation = rootReference.conversation
        val rootWorkspace = rootConversation.workspace
        // Workspace display names are descriptive metadata, not identity. Compare
        // immutable provider/workspace IDs and reject non-Slack references.
        if (rootWorkspace.provider.id.value != "slack" ||
            expectedWorkspace.provider.id.value != "slack" ||
            rootWorkspace.provider.id != expectedWorkspace.provider.id ||
            rootWorkspace.id != expectedWorkspace.id
        ) {
            return failure(SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH)
        }

        // Bind the ThreadReference to the active UI route. A matching reference alone
        // is insufficient if the operator has switched Slack workspaces.
        val activeWorkspaceId = runCatching {
            val uri = URI(currentPageUrl)
            if (uri.scheme != "https" || uri.userInfo != null || (uri.port != -1 && uri.port != 443)) {
                null
            } else {
                slackWorkspaceRoute.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
            }
        }.getOrNull()
        if (activeWorkspaceId != expectedWorkspace.id.value) {
            return failure(SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH)
        }

        val conversationId = rootConversation.id.value
        val rootTimestamp = rootReference.id.value
        if (conversationId != expectedConversationId) {
            return failure(SlackThreadReplyComposerResolutionStatus.CONVERSATION_MISMATCH)
        }
        if (!slackConversationId.matches(conversationId) || !slackTimestamp.matches(rootTimestamp)) {
            return failure(SlackThreadReplyComposerResolutionStatus.INVALID_THREAD_REFERENCE)
        }

        val conversationKindMatchesId = when {
            conversationId.startsWith("C") ->
                rootConversation.kind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
            conversationId.startsWith("D") -> rootConversation.kind == ConversationKind.DIRECT_MESSAGE
            conversationId.startsWith("G") -> rootConversation.kind == ConversationKind.GROUP_DIRECT_MESSAGE
            else -> false
        }
        if (!conversationKindMatchesId) {
            return failure(SlackThreadReplyComposerResolutionStatus.INVALID_THREAD_REFERENCE)
        }

        val viewRead = SlackThreadsViewDomReader.inspect(
            page = page,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            selectors = selectors,
        )
        val snapshot = viewRead.snapshot ?: return failure(
            SlackThreadReplyComposerResolutionStatus.THREADS_VIEW_NOT_CONFIRMED,
        )

        val rootObservationCount = viewRead.rootIdentityCounts
            .firstOrNull { it.conversationId == conversationId && it.rootMessageTs == rootTimestamp }
            ?.observationCount ?: 0
        when (rootObservationCount) {
            0 -> return failure(SlackThreadReplyComposerResolutionStatus.ROOT_NOT_FOUND)
            1 -> Unit
            else -> return failure(SlackThreadReplyComposerResolutionStatus.ROOT_AMBIGUOUS)
        }

        val root = snapshot.entries.singleOrNull { entry ->
            entry.conversationId == conversationId && entry.rootMessageTs == rootTimestamp
        } ?: return failure(SlackThreadReplyComposerResolutionStatus.ROOT_NOT_FOUND)

        // The global Threads card is the only visible list containing the exact root
        // heading. The detail pane mirrors the composer but does not contain that heading.
        val visibleLists = page.locator(selectors.list)
        val rootLists = buildList {
            for (index in 0 until visibleLists.count()) {
                val candidate = visibleLists.nth(index)
                if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                val count = SlackThreadsViewDomReader.rootIdentityObservationCountInList(
                    list = candidate,
                    currentPageUrl = currentPageUrl,
                    configuredWorkspaceUrl = configuredWorkspaceUrl,
                    selectors = selectors,
                    conversationId = conversationId,
                    rootMessageTs = rootTimestamp,
                )
                if (count > 0) add(candidate to count)
            }
        }
        if (rootLists.isEmpty()) return failure(
            SlackThreadReplyComposerResolutionStatus.REPLY_LIST_NOT_FOUND,
            root,
        )
        if (rootLists.size != 1 || rootLists.single().second != 1) return failure(
            SlackThreadReplyComposerResolutionStatus.REPLY_LIST_AMBIGUOUS,
            root,
        )
        val canonicalList = rootLists.single().first

        val composerCandidates = page.locator(selectors.replyComposerSelector)
        val matchingComposers = buildList {
            for (index in 0 until composerCandidates.count()) {
                val candidate = composerCandidates.nth(index)
                if (!runCatching { candidate.isVisible }.getOrDefault(false)) continue
                val candidateConversationId = runCatching {
                    candidate.getAttribute(selectors.replyComposerChannelIdAttribute)
                }.getOrNull()
                val candidateRootTimestamp = runCatching {
                    candidate.getAttribute(selectors.replyComposerRootTimestampAttribute)
                }.getOrNull()
                if (candidateConversationId == conversationId && candidateRootTimestamp == rootTimestamp) {
                    add(candidate)
                }
            }
        }
        if (matchingComposers.isEmpty()) return failure(
            SlackThreadReplyComposerResolutionStatus.COMPOSER_NOT_FOUND,
            root,
        )
        // Current live capture shows at most the canonical card and one synchronized detail-pane mirror.
        if (matchingComposers.size > 2) return failure(
            SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS,
            root,
        )

        val renderings = mutableListOf<SlackThreadReplyComposerRendering>()
        for (candidate in matchingComposers) {
            val listAncestors = candidate.locator("xpath=ancestor::*[@role='list'][1]")
            if (listAncestors.count() != 1 ||
                !runCatching { listAncestors.first().isVisible }.getOrDefault(false)
            ) {
                return failure(SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS, root)
            }
            val listRootCount = SlackThreadsViewDomReader.rootIdentityObservationCountInList(
                list = listAncestors.first(),
                currentPageUrl = currentPageUrl,
                configuredWorkspaceUrl = configuredWorkspaceUrl,
                selectors = selectors,
                conversationId = conversationId,
                rootMessageTs = rootTimestamp,
            )
            if (listRootCount > 1) return failure(
                SlackThreadReplyComposerResolutionStatus.ROOT_AMBIGUOUS,
                root,
            )
            val listIsCanonical = runCatching {
                (listAncestors.first().evaluate(
                    "(element, canonicalList) => element === canonicalList",
                    canonicalList,
                ) as? Boolean) == true
            }.getOrDefault(false)
            val canonicalRendering = listRootCount == 1 && listIsCanonical

            val containers = candidate.locator("xpath=ancestor::*[@data-qa='reply_container'][1]")
            if (containers.count() == 0) return failure(
                SlackThreadReplyComposerResolutionStatus.REPLY_CONTAINER_NOT_FOUND,
                root,
            )
            if (containers.count() != 1 ||
                !runCatching { containers.first().isVisible }.getOrDefault(false)
            ) return failure(SlackThreadReplyComposerResolutionStatus.REPLY_CONTAINER_AMBIGUOUS, root)
            val replyContainer = containers.first()

            // Prefer a real editable element; role=textbox can be an empty accessibility wrapper.
            val explicitEditors = candidate.locator(selectors.replyComposerEditableSelector)
            val visibleExplicitEditors = buildList {
                for (editorIndex in 0 until explicitEditors.count()) {
                    val editorCandidate = explicitEditors.nth(editorIndex)
                    if (runCatching { editorCandidate.isVisible }.getOrDefault(false)) add(editorCandidate)
                }
            }
            val visibleEditors = if (visibleExplicitEditors.isNotEmpty()) {
                visibleExplicitEditors
            } else {
                val fallbacks = candidate.locator(selectors.replyComposerFallbackEditorSelector)
                buildList {
                    for (editorIndex in 0 until fallbacks.count()) {
                        val editorCandidate = fallbacks.nth(editorIndex)
                        if (runCatching { editorCandidate.isVisible }.getOrDefault(false)) add(editorCandidate)
                    }
                }
            }
            if (visibleEditors.isEmpty()) return failure(
                SlackThreadReplyComposerResolutionStatus.EDITOR_NOT_FOUND,
                root,
            )
            if (visibleEditors.size != 1) return failure(
                SlackThreadReplyComposerResolutionStatus.EDITOR_AMBIGUOUS,
                root,
            )

            val sendButtons = replyContainer.locator(selectors.replyComposerSendButtonSelector)
            val visibleSendButtons = buildList {
                for (buttonIndex in 0 until sendButtons.count()) {
                    val button = sendButtons.nth(buttonIndex)
                    if (runCatching { button.isVisible }.getOrDefault(false)) add(button)
                }
            }
            if (visibleSendButtons.size > 1) return failure(
                SlackThreadReplyComposerResolutionStatus.SEND_CONTROL_AMBIGUOUS,
                root,
            )

            renderings += SlackThreadReplyComposerRendering(
                composer = candidate,
                replyContainer = replyContainer,
                editor = visibleEditors.single(),
                sendButton = visibleSendButtons.singleOrNull(),
                canonicalThreadsListRendering = canonicalRendering,
            )
        }

        val canonicalRenderings = renderings.filter { it.canonicalThreadsListRendering }
        if (canonicalRenderings.size != 1) return failure(
            SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS,
            root,
        )
        if (renderings.size == 2 && renderings.count { !it.canonicalThreadsListRendering } != 1) {
            return failure(SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS, root)
        }
        val canonical = canonicalRenderings.single()

        return SlackThreadReplyComposerResolution(
            status = SlackThreadReplyComposerResolutionStatus.RESOLVED,
            root = root,
            composer = canonical.composer,
            editor = canonical.editor,
            replyContainer = canonical.replyContainer,
            sendButton = canonical.sendButton,
            renderings = renderings,
        )
    }

    private fun failure(
        status: SlackThreadReplyComposerResolutionStatus,
        root: SlackThreadListEntrySnapshot? = null,
    ) = SlackThreadReplyComposerResolution(status = status, root = root)
}
