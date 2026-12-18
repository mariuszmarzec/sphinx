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
 * RESOLVED means only that the currently visible global Threads UI contains one
 * matching root and one matching reply editor. It does not prove a send control
 * or authorize a send; callers must keep thread sending disabled until those
 * separate gates have evidence-backed selectors and post-send verification.
 */
internal enum class SlackThreadReplyComposerResolutionStatus {
    RESOLVED,
    WORKSPACE_MISMATCH,
    CONVERSATION_MISMATCH,
    INVALID_THREAD_REFERENCE,
    THREADS_VIEW_NOT_CONFIRMED,
    ROOT_NOT_FOUND,
    ROOT_AMBIGUOUS,
    COMPOSER_NOT_FOUND,
    COMPOSER_AMBIGUOUS,
    EDITOR_NOT_FOUND,
    EDITOR_AMBIGUOUS,
}

/** A read-only binding between one explicit root reference and its rendered reply editor. */
internal data class SlackThreadReplyComposerResolution(
    val status: SlackThreadReplyComposerResolutionStatus,
    val root: SlackThreadListEntrySnapshot? = null,
    val composer: Locator? = null,
    val editor: Locator? = null,
)

/**
 * Resolves the reply editor for an explicit Slack ThreadReference from the
 * currently open, evidence-backed global Threads view.
 *
 * This helper is intentionally read-only: it does not fill the editor, click,
 * navigate, scroll, or send. It requires the root identity to be present in the
 * Threads reader's verified root list and then requires exactly one visible
 * composer carrying the same channel ID and root timestamp.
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
        // the immutable provider/workspace IDs and reject non-Slack references.
        if (rootWorkspace.provider.id.value != "slack" ||
            expectedWorkspace.provider.id.value != "slack" ||
            rootWorkspace.provider.id != expectedWorkspace.provider.id ||
            rootWorkspace.id != expectedWorkspace.id
        ) {
            return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH,
            )
        }

        // Bind the provider reference to the active UI route as well. A matching
        // ThreadReference alone is insufficient if the operator has switched workspaces.
        val activeWorkspaceId = runCatching {
            val uri = URI(currentPageUrl)
            if (uri.scheme != "https" || uri.userInfo != null || (uri.port != -1 && uri.port != 443)) {
                null
            } else {
                slackWorkspaceRoute.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
            }
        }.getOrNull()
        if (activeWorkspaceId != expectedWorkspace.id.value) {
            return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.WORKSPACE_MISMATCH,
            )
        }

        val conversationId = rootConversation.id.value
        val rootTimestamp = rootReference.id.value
        if (conversationId != expectedConversationId) {
            return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.CONVERSATION_MISMATCH,
            )
        }
        if (!slackConversationId.matches(conversationId) || !slackTimestamp.matches(rootTimestamp)) {
            return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.INVALID_THREAD_REFERENCE,
            )
        }

        val conversationKindMatchesId = when {
            conversationId.startsWith("C") ->
                rootConversation.kind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
            conversationId.startsWith("D") -> rootConversation.kind == ConversationKind.DIRECT_MESSAGE
            conversationId.startsWith("G") -> rootConversation.kind == ConversationKind.GROUP_DIRECT_MESSAGE
            else -> false
        }
        if (!conversationKindMatchesId) {
            return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.INVALID_THREAD_REFERENCE,
            )
        }

        val viewRead = SlackThreadsViewDomReader.inspect(
            page = page,
            currentPageUrl = currentPageUrl,
            configuredWorkspaceUrl = configuredWorkspaceUrl,
            selectors = selectors,
        )
        val snapshot = viewRead.snapshot ?: return SlackThreadReplyComposerResolution(
            SlackThreadReplyComposerResolutionStatus.THREADS_VIEW_NOT_CONFIRMED,
        )

        // The general Threads snapshot collapses duplicate root rows for display. Writes
        // use the raw structural count from the same inspection and fail closed on duplicates.
        val rootObservationCount = viewRead.rootIdentityCounts
            .firstOrNull { it.conversationId == conversationId && it.rootMessageTs == rootTimestamp }
            ?.observationCount ?: 0
        when {
            rootObservationCount == 0 -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.ROOT_NOT_FOUND,
            )
            rootObservationCount > 1 -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.ROOT_AMBIGUOUS,
            )
        }

        val root = snapshot.entries.singleOrNull { entry ->
            entry.conversationId == conversationId && entry.rootMessageTs == rootTimestamp
        } ?: return SlackThreadReplyComposerResolution(
            SlackThreadReplyComposerResolutionStatus.ROOT_NOT_FOUND,
        )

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
        val composer = when (matchingComposers.size) {
            0 -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.COMPOSER_NOT_FOUND,
                root = root,
            )
            1 -> matchingComposers.single()
            else -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.COMPOSER_AMBIGUOUS,
                root = root,
            )
        }

        val editorCandidates = composer.locator(selectors.replyComposerEditorSelector)
        val visibleEditors = buildList {
            for (index in 0 until editorCandidates.count()) {
                val candidate = editorCandidates.nth(index)
                if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
            }
        }
        val editor = when (visibleEditors.size) {
            0 -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.EDITOR_NOT_FOUND,
                root = root,
                composer = composer,
            )
            1 -> visibleEditors.single()
            else -> return SlackThreadReplyComposerResolution(
                SlackThreadReplyComposerResolutionStatus.EDITOR_AMBIGUOUS,
                root = root,
                composer = composer,
            )
        }

        return SlackThreadReplyComposerResolution(
            status = SlackThreadReplyComposerResolutionStatus.RESOLVED,
            root = root,
            composer = composer,
            editor = editor,
        )
    }
}
