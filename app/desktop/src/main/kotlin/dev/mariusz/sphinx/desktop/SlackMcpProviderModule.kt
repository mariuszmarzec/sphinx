package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.connectors.slack.SlackUserIdFormat
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewSnapshot
import dev.mariusz.sphinx.application.EmojiReactionProposalService
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.application.MessagingApplicationApi
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.PersonalTodoListQuery
import dev.mariusz.sphinx.domain.PersonalTodoStatus
import dev.mariusz.sphinx.domain.PersonalTodoSort
import dev.mariusz.sphinx.domain.SlackSortDirection
import dev.mariusz.sphinx.domain.SlackUserGroupListQuery
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessageSearchQuery
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.PageDirection
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.ThreadReference
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.security.OutboundDecision
import dev.mariusz.sphinx.security.DenialReason
import dev.mariusz.sphinx.mcp.McpProviderDiagnostics
import dev.mariusz.sphinx.mcp.McpProviderModule
import dev.mariusz.sphinx.mcp.McpProviderState
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant

/**
 * Registers Slack MCP tools. Browser-backed refresh operations share the Playwright source/profile
 * lock with the watcher and may navigate only under the explicit read-state safety gate. Manual-send
 * preparation may use that read path to resolve a recipient. An allowlisted emoji-reaction MCP
 * request executes directly after exact-target, outbound-policy and positive READ-state checks;
 * non-allowlisted destinations remain denied and never gain a confirmation bypass. The currently
 * open Threads-view reader remains passive.
 */
class SlackMcpProviderModule(
    private val connectorProvider: (() -> SlackMessagingConnector?)? = null,
    private val manualSendConfirmationServiceProvider: () -> ManualSendConfirmationService? = { null },
    private val emojiReactionProposalServiceProvider: () -> EmojiReactionProposalService? = { null },
    private val applicationApiProvider: (() -> SlackApplicationApi?)? = null,
) : McpProviderModule {
    override val providerId: String = "slack"

    /**
     * Resolve the startup-selected backend. The legacy connector provider is retained only
     * as a source-compatible constructor for existing Playwright tests and callers.
     */
    private fun applicationApi(): SlackApplicationApi? {
        applicationApiProvider?.invoke()?.let { return it }
        val connector = connectorProvider?.invoke() ?: return null
        return PlaywrightSlackApplicationApi(
            messaging = MessagingApplicationApi(
                connector = connector,
                workspace = connector.workspaceReference,
                currentUser = connector.operatorReference,
                reactionProposalService = emojiReactionProposalServiceProvider(),
            ),
            connector = connector,
        )
    }

    @Volatile
    private var started = false

    override suspend fun start() {
        checkNotNull(applicationApi()) { "Slack backend is not configured" }
        started = true
    }

    override suspend fun stop() {
        started = false
    }

    override fun diagnostics(): McpProviderDiagnostics = McpProviderDiagnostics(
        providerId = providerId,
        state = if (started && applicationApi() != null) McpProviderState.READY else McpProviderState.STOPPED,
    )

    override fun registerTools(server: Server) {
        check(started) { "Slack MCP provider is not started" }
        val applicationApi = checkNotNull(applicationApi()) { "Slack backend is not configured" }

        server.addTool(
            name = UNREAD_CONVERSATIONS_TOOL,
            title = "List Slack conversations with explicit unread state",
            description = "Passively inspect the already-visible Slack sidebar and return conversations whose explicitly configured read-state attribute is UNREAD. Also report how many conversations remain UNKNOWN. This never opens a channel or DM, clicks, scrolls, marks read, navigates, or advances the watcher cursor. It is always exposed and attempts a read-state scan. When explicit read-state selectors and exact values are absent or ambiguous, affected conversations are returned as UNKNOWN; generic badges, typography and color are never used.",
            inputSchema = globalThreadsViewSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callUnreadConversations(applicationApi, request) }

        server.addTool(
            name = LIST_PERSONAL_TODOS_TOOL,
            title = "List personal Slack to-dos and saved items",
            description = "List to-dos belonging only to the authenticated Slack user, including saved messages/files and manual tasks. API mode requires the user scope todos:read. The result is bounded and reports completeness plus an opaque continuation cursor. This is read-only and never opens conversations or changes a to-do. The tool remains in the common catalogue; Playwright returns UNSUPPORTED_CAPABILITY rather than falling back to the API.",
            inputSchema = personalTodoListSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callListPersonalTodos(applicationApi, request) }

        server.addTool(
            name = LIST_USER_GROUPS_TOOL,
            title = "List Slack user groups",
            description = "List user groups in the selected workspace. API mode requires the user scope usergroups:read. Optional flags include disabled groups, member IDs and counts. Slack usergroups.list does not expose cursor pagination. The tool remains in the common catalogue; Playwright returns UNSUPPORTED_CAPABILITY rather than falling back to the API.",
            inputSchema = userGroupListSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callListUserGroups(applicationApi, request) }

        server.addTool(
            name = LIST_USER_GROUP_MEMBERS_TOOL,
            title = "List members of a Slack user group",
            description = "Read the current member IDs for one exact Slack user group (usergroups:read in API mode). Member IDs are taken only from the official membership endpoint; none are inferred from message history. The operation never changes membership. Playwright returns UNSUPPORTED_CAPABILITY rather than falling back to API.",
            inputSchema = userGroupMembersSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callListUserGroupMembers(applicationApi, request) }

        server.addTool(
            name = RECENT_MESSAGES_TOOL,
            title = "Recent and explicitly unread Slack messages",
            description = "Read recent incoming DMs, group DMs, direct mentions and qualifying @here candidates for the configured operator. Message threadContext exposes COMPLETE, PARTIAL or UNKNOWN completeness and an optional opaque continuation cursor; visible Slack DOM replies remain UNKNOWN without positive terminal evidence. With unreadOnly=true, return any message whose conversation has an explicitly configured UNREAD state, even if it is not addressed to the operator. When exact read-state evidence is not configured or is ambiguous, conversations remain UNKNOWN and the filter never fabricates UNREAD state. This is a bounded watcher read over messages already present in the captured DOM windows; it does not scroll back to load older history. A PARTIAL diagnostic is emitted when maxConversationsPerCycle or maxMessagesPerConversation truncates the scan. A null nextCursor means no more messages in this captured scan/cache, not that Slack's full history is exhausted. It never opens unread conversations to fetch message bodies. A refresh may navigate between conversations, but navigation is fail-closed unless a conversation is positively READ and slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true; Slack's preference is best-effort. Set refresh=false to use cached data; it may be stale or unavailable.",
            inputSchema = recentMessagesSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callRecentMessages(applicationApi, request) }

        server.addTool(
            name = CONVERSATION_HISTORY_TOOL,
            title = "Conversation history",
            description = "Read a page of provider-neutral messages and available thread context for one exact Slack conversation. On the live Playwright source, refresh performs a bounded upward traversal of that conversation's message scroll container and collects messages across virtualized DOM windows; it does not advance the watcher cursor or send/edit content. Traversal stops at the detected conversation start, when scrolling makes no progress, or at a hard safety limit. If the provider cannot safely identify the scroll container or reach the start, the read fails or remains partial rather than claiming exhaustive coverage. The cursor paginates the returned snapshot only. searchExhaustive remains false and a missing message is not proof of absence from Slack, because UI traversal can be limited by provider rendering and history retention. READ_THREADS is always advertised. Keep includeThreadContext=true (the default); if reply selectors or DOM evidence are missing, Sphinx returns PARTIAL/UNKNOWN context instead of disabling thread reads or falling back to a top-level DM history request. Thread context contains only replies present in the captured DOM and exposes completeness as COMPLETE, PARTIAL or UNKNOWN plus an optional opaque continuation cursor; a root message can have additional replies that are not loaded. Refresh targets the requested conversation directly and does not depend on a successful workspace-wide watcher scan; any existing cache is used only to enrich thread, attachment and mention metadata. Conversation navigation and history scrolling are fail-closed unless the conversation is positively READ or covered by the configured read-only workspace attestation together with slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true; Slack's preference is best-effort. Cursor pages default to refresh=false and reuse the targeted history snapshot; set refresh=true explicitly to traverse Slack again. Without a cursor, refresh defaults to true. The targeted cursor cache is process-local and bounded; after a restart or eviction, Sphinx returns HISTORY_CURSOR_CACHE_EXPIRED and the first page must be read again. Cached data may be stale or unavailable.",
            inputSchema = conversationHistorySchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callConversationHistory(applicationApi, request) }

        server.addTool(
            name = MESSAGE_BY_PERMALINK_TOOL,
            title = "Read a Slack message by permalink",
            description = "Read the exact message identified by a Slack archive permalink, including any thread replies already present in the bounded provider snapshot; threadContext exposes COMPLETE, PARTIAL or UNKNOWN completeness and an optional opaque continuation cursor. The link must use the exact configured workspace-specific Slack hostname and archive path. Shared app.slack.com links are rejected because their path does not prove which workspace owns the message. The tool searches the current bounded provider snapshots after a read-safe refresh; it does not jump to the permalink, scroll older history or open an unread conversation. MESSAGE_NOT_FOUND means the message is not in the captured snapshot; it does not prove that the permalink is invalid or that the message is absent from Slack. Invalid, foreign and ambiguous links fail closed.",
            inputSchema = messageByPermalinkSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callMessageByPermalink(applicationApi, request) }

        server.addTool(
            name = THREAD_BY_PERMALINK_TOOL,
            title = "Read an observed Slack thread by permalink",
            description = "Resolve a workspace-scoped root or reply permalink to its exact thread root and return the replies already present in Sphinx's in-memory Slack snapshot cache. This operation is strictly cache-only: it does not refresh Playwright, navigate, open conversations, scroll, or change read/unread state. A reply permalink is accepted only when its exact thread_ts root and the requested reply are both captured in the same conversation. Missing or ambiguous root/reply identity fails closed. Thread context includes explicit COMPLETE/PARTIAL/UNKNOWN completeness; current Slack DOM observations remain UNKNOWN unless terminal evidence exists. A cache miss is not proof that the thread or message is absent from Slack.",
            inputSchema = threadByPermalinkSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callThreadByPermalink(applicationApi, request) }

        server.addTool(
            name = GLOBAL_THREADS_VIEW_TOOL,
            title = "Read Slack global Threads view",
            description = "Read only the currently visible window of Slack's global Threads root list, including thread roots and latest replies rendered for those entries. It does not scroll, open thread entries or fetch every reply; hasMore remains null unless reliable pagination evidence is available in the DOM. The operator must leave the root list visible in the dedicated browser; an individual selected thread detail pane without root entries returns THREAD_DETAIL_VIEW_ONLY. This tool is passive: it does not navigate, open entries, scroll, mark read or trigger Manul.",
            inputSchema = globalThreadsViewSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callGlobalThreadsView(applicationApi, request) }

        server.addTool(
            name = NAVIGATE_GLOBAL_THREADS_VIEW_TOOL,
            title = "Navigate to Slack global Threads view",
            description = "Explicitly navigate to the global Threads destination. Candidate labels are inspected only inside the app-shell tablist or workspace sidebar tree. A browser click may affect Slack read state, so navigation is blocked unless slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true is set after manually enabling the Slack preference; that preference is not a guarantee. Exact unique labels may be clicked; partial matches are not clicked.",
            inputSchema = globalThreadsViewSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callNavigateGlobalThreadsView(applicationApi, request) }

        val confirmationService = manualSendConfirmationServiceProvider()
                server.addTool(
                    name = SEND_MESSAGE_TOOL,
                    title = "Send a Slack message or request one-time Desktop approval",
                    description = "Send the exact message immediately when the resolved user, channel or group-DM destination matches outbound.allowlistRegex or the applicable outbound.slackNameAllowlist rule. Group DMs use canonical group conversation IDs only and require the exact active route, READ/selected gate and composer bound to that conversation; a configured participant-ID profile is an optional exact-membership check when the destination supplies participants. When a supported destination does not match but the allowlist is valid and non-empty, create a short-lived proposal in the Sphinx Desktop review panel; it is not sent until the operator explicitly confirms it. Empty or invalid allowlists always block sending. 1:1 DM sends are verified against the exact peer USER ID; a configured sidebar peer-ID selector is preferred, and if absent the sidebar name is only a candidate that must be confirmed against the active DM's introduction row or, when that evidence is unavailable, unique non-operator message-author ID. Ambiguous peer identity fails closed. Ordinary messages resolve the exact destination through Slack. For a thread reply, pass threadRootTimestamp, threadConversationId and threadConversationKind together. This supports CHANNEL (destinationId and threadConversationId are the same C... ID), USER (destinationId is the exact peer U... ID and threadConversationId is the exact D... conversation ID), and GROUP_DIRECT_MESSAGE (both IDs are the same exact G... conversation ID). Sphinx never falls back to a top-level message when thread metadata is missing or invalid. The Playwright sender verifies the exact active conversation, peer/member identity, positive READ state, root message and thread composer before one Send click; it also verifies the exact reply afterward. It does not silently replace a failed thread send with a normal DM.  Ambiguous click or verification outcomes are not retried. The same workspace-scoped allowlist and durable audit gates apply. For a USER send with a canonical destinationId that is not yet in the local directory, also pass recipientQuery with the exact Slack username/display name (for example the handle visible in global Search). Sphinx runs the global People search itself, opens the unique exact-name result when the autocomplete omits member IDs, reads the canonical ID from the resulting DM header and proceeds only when it equals destinationId; the operator never has to open the DM manually.",
                    inputSchema = prepareManualSendSchema(),
                    toolAnnotations = LIVE_SCAN_ANNOTATIONS,
                ) { request -> callSendMessage(applicationApi, confirmationService, request) }
                // Compatibility name for MCP clients that already namespace tools by server ID.
                server.addTool(
                    name = "send_message",
                    title = "Send a Slack message",
                    description = "Compatibility alias for sphinx_send_message. Supports exact channel, 1:1 DM and Group DM thread replies using threadRootTimestamp, threadConversationId and threadConversationKind together; a DM destination uses the peer USER ID separately from its D... thread conversation ID. Missing/invalid thread metadata is rejected and never sent as a top-level message. For a cold USER directory, pass recipientQuery with the exact Slack handle/display name alongside the canonical destinationId; Sphinx searches People, opens the result and verifies the DM header ID before sending. All identity, READ, allowlist, audit and exact post-send checks are shared.",
                    inputSchema = prepareManualSendSchema(),
                    toolAnnotations = LIVE_SCAN_ANNOTATIONS,
                ) { request -> callSendMessage(applicationApi, confirmationService, request) }
                // Some MCP clients/models emit the server.tool spelling instead of the
                // flattened server_tool name. Expose that exact spelling as a compatibility
                // alias so dispatch reaches the same guarded handler rather than failing before
                // the MCP server receives the call.
                server.addTool(
                    name = "sphinx.send_message",
                    title = "Send a Slack message",
                    description = "Compatibility alias for clients that call the Sphinx server tool as sphinx.send_message. Uses the exact same channel, 1:1 DM and Group DM thread contract as sphinx_send_message: threadRootTimestamp, threadConversationId and threadConversationKind must be supplied together. Missing/invalid thread metadata is rejected, never downgraded to a normal message. For a cold USER directory, recipientQuery may carry the exact Slack handle/display name while destinationId remains the canonical U... ID; Sphinx performs People search and DM peer verification itself.",
                    inputSchema = prepareManualSendSchema(),
                    toolAnnotations = LIVE_SCAN_ANNOTATIONS,
                ) { request -> callSendMessage(applicationApi, confirmationService, request) }
            server.addTool(
                name = PREPARE_MANUAL_SEND_TOOL,
                title = "Prepare a Slack message for operator review",
                description = "Prepare a short-lived proposal only for a recipient or conversation destination that does not match the configured outbound allowlist. Group-DM proposals retain the exact group conversation identity and do not infer a participant. The allowlist must be valid and non-empty. A destination already allowed by regex must use sphinx_send_message and is sent directly without Desktop confirmation. The proposal shows the exact recipient, message and (for a thread reply) root timestamp in the Sphinx Desktop panel; only the operator can confirm or cancel it. For a thread reply, pass threadRootTimestamp, threadConversationId and threadConversationKind together. CHANNEL, 1:1 DM USER (peer U... destination plus exact D... conversation ID) and GROUP_DIRECT_MESSAGE are supported. Missing or invalid thread metadata is rejected; it is never converted to a top-level message. The Playwright sender verifies the exact active conversation, peer/member identity, positive READ state and root before sending. Empty or invalid allowlists block both direct sends and approval proposals. The same exact-root, synchronized-composer, post-send-verification and no-blind-retry rules apply.",
                inputSchema = prepareManualSendSchema(),
                toolAnnotations = LIVE_SCAN_ANNOTATIONS,
            ) { request -> callPrepareManualSend(applicationApi, confirmationService, request) }
            // The server namespace already identifies Sphinx; expose concise names for clients
            // that translate MCP server/tool pairs into mcp__<server>__<tool>.
            server.addTool(
                name = "prepare_manual_send",
                title = "Prepare a Slack message for operator review",
                description = "Compatibility alias for sphinx_prepare_manual_send. Proposals support exact channel, 1:1 DM and Group DM threads with threadRootTimestamp, threadConversationId and threadConversationKind supplied together. The destination must be outside the configured allowlist; matching destinations use sphinx_send_message. A failed thread proposal is not converted into a top-level send.",
                inputSchema = prepareManualSendSchema(),
                toolAnnotations = LIVE_SCAN_ANNOTATIONS,
            ) { request -> callPrepareManualSend(applicationApi, confirmationService, request) }

        server.addTool(
            name = RESOLVE_DESTINATION_TOOL,
            title = "Resolve a Slack recipient, channel or group DM",
            description = "Resolve a workspace-scoped user, channel or group direct-message destination by exact provider ID or name to zero, one or multiple candidate destinations. Group DMs are distinct conversation destinations and are never mapped to one participant. Ambiguous matches are returned as candidates and are never selected automatically. USER lookups include messages from previously targeted conversation-history reads cached in this Sphinx process and, on refresh, use Slack's global People search through the configured Playwright profile. When the exact People suggestion omits its canonical member ID, Sphinx may open only one exact-name result (or the sole result for a canonical U.../W... query), then reads and verifies the peer ID from the resulting 1:1 DM header; the verified DM is left open for subsequent sends. Names never authorize a destination. This navigation may change the DM's read state; Sphinx checks the resulting conversation's READ evidence before returning a candidate or sending, while Slack's leave-unseen-messages-unread preference remains best-effort. Set refresh=false to use cached data without a new scan; it may be stale or unavailable.",
            inputSchema = resolveDestinationSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callResolveDestination(applicationApi, request) }
        server.addTool(
            name = SEARCH_MESSAGES_TOOL,
            title = "Search Slack messages",
            description = "Search messages through the selected Slack backend. In API mode this uses the official search.messages Web API with bounded page/count and filters for exact conversation ID, from/to user IDs, inclusive date terms and thread-only. Search may be subject to Slack token type, workspace access and granted search:read scope; unsupported access and provider failures are returned as typed errors, never empty result sets. Slack search may not cover inaccessible private conversations or all message retention. Permalinks are accepted only from verified Slack archive hosts and callers must retain exact workspace/conversation identity. The browser backend reports UNSUPPORTED_CAPABILITY rather than silently using another backend.",
            inputSchema = searchMessagesSchema(),
            toolAnnotations = READ_ONLY_ANNOTATIONS,
        ) { request -> callSearchMessages(applicationApi, request) }

        server.addTool(
            name = SEARCH_USERS_TOOL,
            title = "Search Slack users",
            description = "Search Slack users by exact user ID, display name, real name or username. Sphinx first indexes identities from message authors and mention IDs, plus exact one-to-one DM peer IDs from visible sidebar rows when the corresponding captured sidebar peer selectors are configured; entries persist across restarts. When the capture-backed people-search selector profile is configured, refresh searches Slack's global People UI through Playwright and merges canonical IDs into the directory. If Slack omits the member ID from a unique exact-name People suggestion (or a sole result for a canonical U.../W... query), Sphinx opens that result and reads the canonical ID from the resulting 1:1 DM header; the verified DM is left open for a subsequent send. Names are search/navigation hints only, never identity proof. Ambiguous results or an unverified DM peer are not returned. Without the selector profile, search is limited to previously observed users; the response reports liveSearchAvailable=false.",
            inputSchema = searchUsersSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callSearchUsers(applicationApi, request) }

        server.addTool(
            name = "resolve_destination",
            title = "Resolve a Slack recipient, channel or group DM",
            description = "Compatibility alias for sphinx_resolve_destination. Returns exact workspace-scoped user, channel or group-DM candidates; ambiguous matches are never selected automatically.",
            inputSchema = resolveDestinationSchema(),
            toolAnnotations = LIVE_SCAN_ANNOTATIONS,
        ) { request -> callResolveDestination(applicationApi, request) }

        server.addTool(
            name = MODIFY_EMOJI_REACTION_TOOL,
                    title = "Modify a Slack emoji reaction",
                    description = "Add or remove an emoji reaction on the exact message when its workspace-scoped conversation matches the outbound allowlist. To react to the latest message authored by the operator, choose the newest exact message/reply with operatorAuthored=true (or verify author.id equals the configured current user); do not limit selection to top-level messages. History results mark each message and each threadContext.replies item with operatorAuthored. For a reply inside threadContext.replies, use that reply's messageId as message.id and copy the parent message.thread object unchanged (rootMessageId and conversationId). For a standalone reply message, copy its own message.thread object unchanged. Sphinx opens that exact thread in the already-active conversation and confirms the exact reply ID is present before acting. A flattened threadRootMessageId is also accepted for compatibility. Never substitute the thread root or an older top-level message when a reply target cannot be confirmed. The MCP request executes the operation directly; Desktop confirmation is not required for allowlisted destinations. The connector rechecks the allowlist, exact active conversation/message identity and positive READ state immediately before the provider click. For a Slack 1:1 DM, authorization is against the verified peer USER ID (slack://{workspaceId}/user/{peerUserId}), not the D… DM conversation ID. Sphinx first uses the exact DM introduction-row peer selectors when configured; otherwise it may resolve the sole non-operator Slack user (U… or W…) sender from message containers explicitly bound to that exact D… conversation. If zero or multiple peer IDs are evidenced, fail closed. Never add a /dm/{conversationId} allowlist rule. Missing, foreign, ambiguous, unread, UNKNOWN or non-allowlisted targets fail closed. Use a unique requestId for idempotent replay; reusing it for different target data is rejected. The tool is always exposed so agents can attempt the capability; missing selectors or positive READ evidence produce an explicit runtime failure before any click.",
                    inputSchema = modifyEmojiReactionSchema(),
                    toolAnnotations = MODIFY_REACTION_ANNOTATIONS,
                ) { request -> callModifyEmojiReaction(applicationApi, request) }
                server.addTool(
                    name = "modify_emoji_reaction",
                    title = "Modify a Slack emoji reaction",
                    description = "Compatibility alias for sphinx_modify_emoji_reaction. Exact allowlisted targets are mutated directly without Desktop confirmation.",
                    inputSchema = modifyEmojiReactionSchema(),
                    toolAnnotations = MODIFY_REACTION_ANNOTATIONS,
                ) { request -> callModifyEmojiReaction(applicationApi, request) }
    }

    private suspend fun callListPersonalTodos(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val status = enumValueOrNull<PersonalTodoStatus>(args.string("status")?.uppercase() ?: "ALL")
            ?: return toolError("INVALID_TODO_STATUS")
        val sortBy = enumValueOrNull<PersonalTodoSort>(args.string("sortBy")?.uppercase() ?: "DATE_DUE")
            ?: return toolError("INVALID_TODO_SORT")
        val sortDirection = enumValueOrNull<SlackSortDirection>(args.string("sortDirection")?.uppercase() ?: "ASC")
            ?: return toolError("INVALID_TODO_SORT_DIRECTION")
        val pageSize = args.int("pageSize") ?: 50
        if (pageSize !in 1..50) return toolError("INVALID_PAGE_SIZE", "pageSize must be between 1 and 50.")
        val cursor = args.string("cursor")
        if (cursor != null && cursor.isBlank()) return toolError("INVALID_CURSOR")
        return when (val result = connector.listPersonalTodos(
            PersonalTodoListQuery(status, sortBy, sortDirection, pageSize, cursor),
        )) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("todos", JsonArray(result.value.todos.map { todo ->
                        buildJsonObject {
                            put("id", todo.id)
                            put("title", todo.title?.let(::JsonPrimitive) ?: JsonNull)
                            put("status", todo.status)
                            put("dateCreated", todo.dateCreated?.let(::JsonPrimitive) ?: JsonNull)
                            put("dateDue", todo.dateDue?.let(::JsonPrimitive) ?: JsonNull)
                            put("dateCompleted", todo.dateCompleted?.let(::JsonPrimitive) ?: JsonNull)
                            put("dateSnoozedUntil", todo.dateSnoozedUntil?.let(::JsonPrimitive) ?: JsonNull)
                            put("sourceType", todo.sourceType?.let(::JsonPrimitive) ?: JsonNull)
                            put("channelId", todo.channelId?.let(::JsonPrimitive) ?: JsonNull)
                            put("messageTimestamp", todo.messageTimestamp?.let(::JsonPrimitive) ?: JsonNull)
                            put("fileId", todo.fileId?.let(::JsonPrimitive) ?: JsonNull)
                            put("permalink", todo.permalink?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    }))
                    put("isComplete", result.value.isComplete)
                    put("nextCursor", result.value.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
                    put("pagesFetched", result.value.pagesFetched)
                    put("scope", "AUTHENTICATED_USER_ONLY")
                },
            )
            is ConnectorResult.Failure -> workspaceFeatureError(result.error)
        }
    }

    private suspend fun callListUserGroups(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        return when (val result = connector.listUserGroups(
            SlackUserGroupListQuery(
                includeDisabled = args.bool("includeDisabled") ?: false,
                includeUsers = args.bool("includeUsers") ?: false,
                includeCount = args.bool("includeCount") ?: true,
            ),
        )) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("userGroups", JsonArray(result.value.groups.map { group ->
                        buildJsonObject {
                            put("id", group.id)
                            put("teamId", group.teamId?.let(::JsonPrimitive) ?: JsonNull)
                            put("name", group.name)
                            put("description", group.description?.let(::JsonPrimitive) ?: JsonNull)
                            put("handle", group.handle?.let(::JsonPrimitive) ?: JsonNull)
                            put("isDisabled", group.isDisabled)
                            put("isExternal", group.isExternal?.let(::JsonPrimitive) ?: JsonNull)
                            put("userCount", group.userCount?.let(::JsonPrimitive) ?: JsonNull)
                            put("memberIds", group.memberIds?.let { ids -> JsonArray(ids.sorted().map(::JsonPrimitive)) } ?: JsonNull)
                            put("createdAt", group.createdAt?.let(::JsonPrimitive) ?: JsonNull)
                            put("updatedAt", group.updatedAt?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    }))
                    put("isComplete", result.value.isComplete)
                    put("nextCursor", result.value.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
                    put("pagesFetched", result.value.pagesFetched)
                },
            )
            is ConnectorResult.Failure -> workspaceFeatureError(result.error)
        }
    }

    private suspend fun callListUserGroupMembers(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val groupId = args.string("userGroupId")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_USER_GROUP_ID")
        return when (val result = connector.listUserGroupMembers(groupId)) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("userGroupId", groupId)
                    put("memberIds", JsonArray(result.value.map(::JsonPrimitive)))
                    put("memberCount", result.value.size)
                },
            )
            is ConnectorResult.Failure -> workspaceFeatureError(result.error)
        }
    }
    private suspend fun callUnreadConversations(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        if (!connector.supports(ConnectorCapability.READ_UNREAD_STATE)) {
            return toolError("UNSUPPORTED_CAPABILITY", ConnectorCapability.READ_UNREAD_STATE.name)
        }
        return when (val result = connector.readConversationReadStatesNow()) {
            is ConnectorResult.Success -> {
                val unread = result.value.filter { it.readState.name == "UNREAD" }
                val unknownCount = result.value.count { it.readState.name == "UNKNOWN" }
                val readCount = result.value.count { it.readState.name == "READ" }
                success(
                    buildJsonObject {
                        put("capturedAt", Instant.now().toString())
                        put("unreadConversations", JsonArray(unread.map { conversation ->
                            buildJsonObject {
                                put("conversationId", conversation.conversationId)
                                put("conversationName", conversation.conversationName?.let(::JsonPrimitive) ?: JsonNull)
                                put("conversationKind", conversation.conversationKind.name)
                                put("readState", conversation.readState.name)
                            }
                        }))
                        put("readConversationCount", readCount)
                        put("unknownConversationCount", unknownCount)
                        put("openedAnyConversation", false)
                        put("cursorPersisted", false)
                    },
                )
            }
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callRecentMessages(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val kind = args.string("conversationKind")?.let {
            enumValueOrNull<ConversationKind>(it) ?: return toolError("INVALID_CONVERSATION_KIND")
        }
        val since = args.string("since")?.let {
            runCatching { Instant.parse(it) }.getOrNull() ?: return toolError("INVALID_SINCE")
        }
        val limit = args.int("limit") ?: 20
        if (limit !in 1..100) return toolError("INVALID_LIMIT")
        val query = RecentMessagesQuery(
            workspace = connector.workspace,
            operatorUser = connector.currentUser,
            since = since,
            page = MessagePageRequest(
                limit = limit,
                cursor = args.string("cursor"),
            ),
            unreadOnly = args.bool("unreadOnly") ?: false,
            providerFilter = args.string("providerId")?.let(::ProviderId),
            conversationIdFilter = args.string("conversationId")?.let(::ConversationId),
            conversationKindFilter = kind,
            refresh = args.bool("refresh") ?: true,
        )
        return when (val result = connector.getRecentMessages(query)) {
            is ConnectorResult.Success -> pageResult(result.value, connector.currentUser.id.value)
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callConversationHistory(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val conversationId = args.string("conversationId")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_CONVERSATION_ID")
        val conversationKind = args.string("conversationKind")?.let {
            enumValueOrNull<ConversationKind>(it) ?: return toolError("INVALID_CONVERSATION_KIND")
        } ?: return toolError("MISSING_CONVERSATION_KIND")
        val limit = args.int("limit") ?: 50
        if (limit !in 1..100) return toolError("INVALID_LIMIT")
        val direction = args.string("direction")?.let {
            enumValueOrNull<PageDirection>(it) ?: return toolError("INVALID_DIRECTION")
        } ?: PageDirection.OLDER
        val oldest = args.string("oldest")?.let {
            runCatching { Instant.parse(it) }.getOrNull() ?: return toolError("INVALID_OLDEST")
        }
        val latest = args.string("latest")?.let {
            runCatching { Instant.parse(it) }.getOrNull() ?: return toolError("INVALID_LATEST")
        }
        if (oldest != null && latest != null && oldest.isAfter(latest)) {
            return toolError("INVALID_TIME_RANGE")
        }
        val conversation = ScopedConversationReference(
            workspace = connector.workspace,
            id = ConversationId(conversationId),
            kind = conversationKind,
            displayName = args.string("conversationName"),
        )
        val query = ConversationHistoryQuery(
            conversation = conversation,
            page = MessagePageRequest(limit, args.string("cursor")),
            direction = direction,
            refresh = args.bool("refresh") ?: (args.string("cursor") == null),
            // Retained for schema compatibility; thread context remains enabled.
            includeThreadContext = true,
            oldest = oldest,
            latest = latest,
        )
        return when (val result = connector.getConversationHistory(query)) {
            is ConnectorResult.Success -> conversationHistoryPageResult(result.value, connector.currentUser.id.value)
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callMessageByPermalink(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val permalink = args.string("permalink")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_PERMALINK")
        val refresh = args.bool("refresh") ?: true
        return when (val result = connector.readMessageByPermalink(permalink, refresh)) {
            is ConnectorResult.Success -> success(messageJson(result.value, connector.currentUser.id.value))
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callThreadByPermalink(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val permalink = args.string("permalink")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_PERMALINK")

        return when (val result = connector.readThreadByPermalink(permalink)) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("rootMessage", messageJson(result.value.rootMessage, connector.currentUser.id.value))
                    put(
                        "requestedMessage",
                        buildJsonObject {
                            put("id", result.value.requestedMessageId)
                            put("isRoot", result.value.requestedMessageIsRoot)
                        },
                    )
                    put(
                        "freshness",
                        buildJsonObject {
                            put("sourceState", result.value.freshness.sourceState)
                            put(
                                "lastSuccessfulScanAt",
                                result.value.freshness.lastSuccessfulScanAt?.toString()?.let(::JsonPrimitive)
                                    ?: JsonNull,
                            )
                            put(
                                "refreshedAt",
                                result.value.freshness.refreshedAt?.toString()?.let(::JsonPrimitive)
                                    ?: JsonNull,
                            )
                            put("stale", result.value.freshness.stale)
                        },
                    )
                },
            )
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callGlobalThreadsView(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        if (!connector.supports(ConnectorCapability.READ_GLOBAL_THREADS_VIEW)) {
            return toolError("UNSUPPORTED_CAPABILITY", ConnectorCapability.READ_GLOBAL_THREADS_VIEW.name)
        }
        val readResult = connector.inspectGlobalThreadsViewNow()
        val snapshot = readResult.snapshot
            ?: return toolError(
                "THREADS_VIEW_NOT_OPEN_OR_UNAVAILABLE",
                buildJsonObject {
                    put("reason", readResult.status.name)
                    readResult.viewMarkerCount?.let { put("viewMarkerCount", it) }
                    readResult.visibleViewMarkerCount?.let { put("visibleViewMarkerCount", it) }
                    readResult.visibleListCount?.let { put("visibleListCount", it) }
                    readResult.matchingListCount?.let { put("matchingListCount", it) }
                    readResult.visibleThreadRowCount?.let { put("visibleThreadRowCount", it) }
                    readResult.navigationViewMarkerCount?.let { put("navigationViewMarkerCount", it) }
                    readResult.activeNavigationViewMarkerCount?.let { put("activeNavigationViewMarkerCount", it) }
                    readResult.visibleContentViewMarkerCount?.let { put("visibleContentViewMarkerCount", it) }
                    readResult.configuredListItemCount?.let { put("configuredListItemCount", it) }
                    readResult.semanticListItemCount?.let { put("semanticListItemCount", it) }
                    readResult.archiveLinkCount?.let { put("archiveLinkCount", it) }
                    readResult.channelIdNodeCount?.let { put("channelIdNodeCount", it) }
                    readResult.validRootIdentityCount?.let { put("validRootIdentityCount", it) }
                    readResult.usedSemanticListItems?.let { put("usedSemanticListItems", it) }
                    readResult.rootIdentityDiagnostics?.let { diagnostics ->
                        put(
                            "rootIdentityDiagnostics",
                            buildJsonObject {
                                put("inspectedRows", diagnostics.inspectedRows)
                                put(
                                    "reasonCounts",
                                    buildJsonObject {
                                        diagnostics.reasonCounts.forEach { (reason, count) -> put(reason, count) }
                                    },
                                )
                            },
                        )
                    }
                    readResult.visibleDomShape?.let { shape ->
                        put(
                            "visibleDomShape",
                            buildJsonObject {
                                shape.markerTagName?.let { put("markerTagName", it) }
                                shape.markerRole?.let { put("markerRole", it) }
                                put("markerDescendantCount", shape.markerDescendantCount)
                                put(
                                    "visibleRoleCounts",
                                    buildJsonObject {
                                        shape.visibleRoleCounts.forEach { (role, count) -> put(role, count) }
                                    },
                                )
                                put(
                                    "visibleTagCounts",
                                    buildJsonObject {
                                        shape.visibleTagCounts.forEach { (tag, count) -> put(tag, count) }
                                    },
                                )
                                put("visibleDataQaValues", JsonArray(shape.visibleDataQaValues.map(::JsonPrimitive)))
                                put("visibleDataTestIdValues", JsonArray(shape.visibleDataTestIdValues.map(::JsonPrimitive)))
                                put("visibleArchiveLinkCount", shape.visibleArchiveLinkCount)
                                put("visibleChannelIdNodeCount", shape.visibleChannelIdNodeCount)
                                put("visibleVirtualListItemCount", shape.visibleVirtualListItemCount)
                                put(
                                    "markerVisibleRoleCounts",
                                    buildJsonObject {
                                        shape.markerVisibleRoleCounts.forEach { (role, count) -> put(role, count) }
                                    },
                                )
                                put(
                                    "markerVisibleTagCounts",
                                    buildJsonObject {
                                        shape.markerVisibleTagCounts.forEach { (tag, count) -> put(tag, count) }
                                    },
                                )
                                put("markerVisibleDataQaValues", JsonArray(shape.markerVisibleDataQaValues.map(::JsonPrimitive)))
                                put("markerVisibleDataTestIdValues", JsonArray(shape.markerVisibleDataTestIdValues.map(::JsonPrimitive)))
                                put("markerVisibleListCount", shape.markerVisibleListCount)
                                put("markerVisibleListItemCount", shape.markerVisibleListItemCount)
                                put("markerVisibleVirtualListItemCount", shape.markerVisibleVirtualListItemCount)
                                put("markerVisibleArchiveLinkCount", shape.markerVisibleArchiveLinkCount)
                                put("markerVisibleChannelIdNodeCount", shape.markerVisibleChannelIdNodeCount)
                            },
                        )
                    }
                }.toString(),
            )
        return success(globalThreadsViewJson(snapshot))
    }

    private suspend fun callNavigateGlobalThreadsView(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        if (!connector.supports(ConnectorCapability.NAVIGATE_GLOBAL_THREADS_VIEW)) {
            return toolError("UNSUPPORTED_CAPABILITY", ConnectorCapability.NAVIGATE_GLOBAL_THREADS_VIEW.name)
        }
        val result = connector.navigateGlobalThreadsViewNow()
            ?: return toolError("THREADS_NAVIGATION_UNAVAILABLE")
        return success(
            buildJsonObject {
                put("status", result.status.name)
                put("candidateCount", result.candidateCount)
                put("matchedSignals", JsonArray(result.matchedSignals.sorted().map(::JsonPrimitive)))
                put("routePath", result.routePath?.let(::JsonPrimitive) ?: JsonNull)
            },
        )
    }

    private fun globalThreadsViewJson(snapshot: SlackThreadsViewSnapshot) = buildJsonObject {
        put("capturedAt", snapshot.capturedAt.toString())
        put("navigationUnreadState", snapshot.navigationUnreadState.name)
        put("hasMore", snapshot.hasMore?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "entries",
            JsonArray(
                snapshot.distinctEntries().map { entry ->
                    buildJsonObject {
                        put("conversationId", entry.conversationId)
                        put("conversationName", entry.conversationName?.let(::JsonPrimitive) ?: JsonNull)
                        put("rootMessageTs", entry.rootMessageTs)
                        put("rootMessagePermalink", entry.rootMessagePermalink?.let(::JsonPrimitive) ?: JsonNull)
                        put("replyCount", entry.replyCount?.let(::JsonPrimitive) ?: JsonNull)
                        put("unreadState", entry.unreadState.name)
                        put(
                            "latestReply",
                            entry.latestReply?.let { reply ->
                                buildJsonObject {
                                    put("messageId", reply.messageId?.let(::JsonPrimitive) ?: JsonNull)
                                    put("senderId", reply.senderId?.let(::JsonPrimitive) ?: JsonNull)
                                    put("senderName", reply.senderName?.let(::JsonPrimitive) ?: JsonNull)
                                    put("sentAt", reply.sentAt?.let(::JsonPrimitive) ?: JsonNull)
                                    put("text", reply.text)
                                    put("permalink", reply.permalink?.let(::JsonPrimitive) ?: JsonNull)
                                    put("mentionedUserIds", JsonArray(reply.mentionedUserIds.map(::JsonPrimitive)))
                                    put("hasHereMention", reply.hasHereMention)
                                }
                            } ?: JsonNull,
                        )
                    }
                },
            ),
        )
    }

    private suspend fun callPrepareManualSend(
        connector: SlackApplicationApi,
        confirmationService: ManualSendConfirmationService?,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val commandResolution = resolveManualSendCommand(connector, args)
        val command = commandResolution.command ?: return commandResolution.error ?: toolError("INVALID_SEND_TARGET")
        val decision = connector.outboundDecision(command)
        if (decision is OutboundDecision.Allowed) {
            return toolError(
                "DESTINATION_ALREADY_ALLOWLISTED",
                "Use sphinx_send_message; matching allowlist rules send without Desktop confirmation.",
            )
        }
        if (!connector.canPrepareManualApproval(command)) {
            return toolError("OUTBOUND_DENIED", (decision as OutboundDecision.Denied).reason.code)
        }
        if (confirmationService == null) return toolError("MANUAL_SEND_CONFIRMATION_UNAVAILABLE")
        return prepareManualSendProposal(confirmationService, command)
    }

    private data class ManualSendCommandResolution(
        val command: SendMessageCommand? = null,
        val error: CallToolResult? = null,
    )

    /**
     * Thread targets carry the exact root conversation identity independently from the destination.
     * This matters for 1:1 DMs: destinationId is the peer USER ID, while threadConversationId is the
     * Slack D... conversation ID. Resolution never refreshes or navigates; the Playwright sender
     * verifies the active conversation, peer/member identity, READ state and exact root itself.
     */
    private suspend fun resolveManualSendCommand(
        connector: SlackApplicationApi,
        args: JsonObject?,
    ): ManualSendCommandResolution {
        val kind = args.string("destinationKind")?.let {
            enumValueOrNull<DestinationKind>(it) ?: return ManualSendCommandResolution(error = toolError("INVALID_DESTINATION_KIND"))
        } ?: return ManualSendCommandResolution(error = toolError("MISSING_DESTINATION_KIND"))
        val destinationId = args.string("destinationId")?.takeIf(String::isNotBlank)
            ?: return ManualSendCommandResolution(error = toolError("MISSING_DESTINATION_ID"))
        val recipientQuery = args.string("recipientQuery")?.trim()?.takeIf(String::isNotBlank)
        val body = args.string("body")?.takeIf(String::isNotBlank)
            ?: return ManualSendCommandResolution(error = toolError("MISSING_MESSAGE_BODY"))
        val requestId = args.string("requestId")?.takeIf(String::isNotBlank)
            ?: return ManualSendCommandResolution(error = toolError("MISSING_REQUEST_ID"))

        val threadSpecified = args?.containsKey("threadRootTimestamp") == true ||
            args?.containsKey("threadConversationKind") == true ||
            args?.containsKey("threadConversationId") == true
        if (threadSpecified) {
            val threadRootTimestamp = args.string("threadRootTimestamp")?.takeIf(String::isNotBlank)
            val threadConversationKindValue = args.string("threadConversationKind")?.takeIf(String::isNotBlank)
            val threadConversationId = args.string("threadConversationId")?.takeIf(String::isNotBlank)
            if (threadRootTimestamp == null ||
                threadConversationKindValue == null ||
                threadConversationId == null
            ) {
                return ManualSendCommandResolution(error = toolError(
                    "INVALID_THREAD_TARGET",
                    "Thread replies require threadRootTimestamp, threadConversationKind and threadConversationId together.",
                ))
            }
            if (!SLACK_THREAD_TIMESTAMP.matches(threadRootTimestamp)) {
                return ManualSendCommandResolution(error = toolError("INVALID_THREAD_TARGET"))
            }
            val conversationKind = enumValueOrNull<ConversationKind>(threadConversationKindValue)
                ?: return ManualSendCommandResolution(error = toolError("INVALID_THREAD_CONVERSATION_KIND"))
            val validTarget = when (kind) {
                DestinationKind.USER ->
                    SlackUserIdFormat.isValid(destinationId) &&
                        threadConversationId.matches(SLACK_DM_CONVERSATION_ID) &&
                        conversationKind == ConversationKind.DIRECT_MESSAGE
                DestinationKind.CHANNEL ->
                    destinationId.matches(SLACK_CHANNEL_ID) &&
                        threadConversationId == destinationId &&
                        conversationKind in setOf(ConversationKind.PUBLIC_CHANNEL, ConversationKind.PRIVATE_CHANNEL)
                DestinationKind.GROUP_DIRECT_MESSAGE ->
                    destinationId.matches(SLACK_GROUP_DM_ID) &&
                        threadConversationId == destinationId &&
                        conversationKind == ConversationKind.GROUP_DIRECT_MESSAGE
            }
            if (!validTarget) {
                return ManualSendCommandResolution(error = toolError(
                    "INVALID_THREAD_TARGET",
                    "The destination kind/ID must match the exact thread conversation: USER uses a peer U... ID with a D... conversation; CHANNEL uses the same C... ID; GROUP_DIRECT_MESSAGE uses the same G... ID.",
                ))
            }

            val workspace = connector.workspace
            val conversation = ScopedConversationReference(
                workspace = workspace,
                id = ConversationId(threadConversationId),
                kind = conversationKind,
                displayName = destinationId,
            )
            val destination = when (kind) {
                DestinationKind.USER -> MessagingDestination.User(
                    workspace = workspace,
                    userId = UserId(destinationId),
                    displayName = recipientQuery ?: destinationId,
                )
                DestinationKind.CHANNEL -> MessagingDestination.Channel(
                    workspace = workspace,
                    conversationId = ConversationId(destinationId),
                    displayName = destinationId,
                )
                DestinationKind.GROUP_DIRECT_MESSAGE -> MessagingDestination.GroupDirectMessage(
                    workspace = workspace,
                    conversationId = ConversationId(destinationId),
                    displayName = destinationId,
                )
            }
            return ManualSendCommandResolution(
                command = SendMessageCommand(
                    destination = destination,
                    body = body,
                    thread = ThreadReference(
                        rootMessage = MessageReference(
                            conversation = conversation,
                            id = MessageId(threadRootTimestamp),
                        ),
                    ),
                    requestId = requestId,
                ),
            )
        }

        val resolution = resolveExactSendDestination(
            connector = connector,
            kind = kind,
            destinationId = destinationId,
            recipientQuery = recipientQuery,
        )
        val destination = resolution.destination
            ?: return ManualSendCommandResolution(error = resolution.error ?: toolError("DESTINATION_NOT_FOUND"))
        return ManualSendCommandResolution(
            command = SendMessageCommand(destination = destination, body = body, requestId = requestId),
        )
    }

    private data class ExactDestinationResolution(
        val destination: MessagingDestination? = null,
        val error: CallToolResult? = null,
    )

    private suspend fun resolveExactSendDestination(
        connector: SlackApplicationApi,
        kind: DestinationKind,
        destinationId: String,
        recipientQuery: String? = null,
    ): ExactDestinationResolution {
        val lookupTerm = if (kind == DestinationKind.USER) recipientQuery ?: destinationId else destinationId
        val resolution = connector.resolveDestination(
            DestinationQuery(
                workspace = connector.workspace,
                kind = kind,
                searchTerm = lookupTerm,
                limit = 100,
                refresh = true,
            ),
        )
        val candidates = when (resolution) {
            is ConnectorResult.Success -> resolution.value.candidates
            is ConnectorResult.Failure -> return ExactDestinationResolution(error = connectorError(resolution.error))
        }
        val exact = candidates.filter { candidate ->
            when {
                candidate.workspace != connector.workspace -> false
                kind == DestinationKind.USER && candidate is MessagingDestination.User ->
                    candidate.userId.value == destinationId
                kind == DestinationKind.CHANNEL && candidate is MessagingDestination.Channel ->
                    candidate.conversationId.value == destinationId
                kind == DestinationKind.GROUP_DIRECT_MESSAGE &&
                    candidate is MessagingDestination.GroupDirectMessage ->
                    candidate.conversationId.value == destinationId
                else -> false
            }
        }
        return when (exact.size) {
            0 -> {
                // A canonical USER ID supplied by the operator is sufficient to begin
                // UI discovery. The Playwright sender must open a People result and prove
                // that the active 1:1 DM header has this exact peer ID before any send.
                // This avoids making a stale/local user directory a prerequisite for
                // messaging a known Slack identity.
                if (kind == DestinationKind.USER && SlackUserIdFormat.isValid(destinationId)) {
                    ExactDestinationResolution(
                        destination = MessagingDestination.User(
                            workspace = connector.workspace,
                            userId = UserId(destinationId),
                            displayName = recipientQuery,
                        ),
                    )
                } else {
                    ExactDestinationResolution(error = toolError("DESTINATION_NOT_FOUND"))
                }
            }
            1 -> ExactDestinationResolution(destination = exact.single())
            else -> ExactDestinationResolution(error = toolError("AMBIGUOUS_DESTINATION"))
        }
    }

    private suspend fun callSendMessage(
        connector: SlackApplicationApi,
        confirmationService: ManualSendConfirmationService?,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val commandResolution = resolveManualSendCommand(connector, args)
        val command = commandResolution.command ?: return commandResolution.error ?: toolError("INVALID_SEND_TARGET")
        return when (val decision = connector.outboundDecision(command)) {
            is OutboundDecision.Allowed -> when (val result = connector.sendMessage(command)) {
                is ConnectorResult.Success -> sentMessageResult(command, result.value)
                is ConnectorResult.Failure -> connectorError(result.error)
            }
            is OutboundDecision.Denied -> {
                if (decision.reason == DenialReason.NO_MATCH && connector.canPrepareManualApproval(command)) {
                    if (confirmationService == null) {
                        toolError("MANUAL_SEND_CONFIRMATION_UNAVAILABLE")
                    } else {
                        prepareManualSendProposal(confirmationService, command)
                    }
                } else {
                    toolError("OUTBOUND_DENIED", decision.reason.code)
                }
            }
        }
    }

    private suspend fun prepareManualSendProposal(
        confirmationService: ManualSendConfirmationService,
        command: SendMessageCommand,
    ): CallToolResult {
        val proposal = try {
            confirmationService.prepare(command)
        } catch (_: IllegalStateException) {
            return toolError("REQUEST_ID_CONFLICT")
        } catch (_: IllegalArgumentException) {
            return toolError("INVALID_PROPOSAL")
        }
        // Never return the opaque confirmation ID to MCP. It is a desktop-UI-only authority.
        return success(
            buildJsonObject {
                put("status", "PENDING_REVIEW")
                put("requestId", proposal.requestId)
                put("destinationLabel", proposal.destinationLabel)
                put("canonicalDestination", proposal.destinationAddress)
                put("body", proposal.body)
                put("preparedAt", proposal.preparedAt.toString())
                put("expiresAt", proposal.expiresAt.toString())
                proposal.threadRootMessageId?.let { put("threadRootTimestamp", it) }
            },
        )
    }

    private fun sentMessageResult(command: SendMessageCommand, sent: SentMessage): CallToolResult {
        val destination = command.destination
        val (kind, id) = when (destination) {
            is MessagingDestination.User -> "user" to destination.userId.value
            is MessagingDestination.Channel -> "channel" to destination.conversationId.value
            is MessagingDestination.GroupDirectMessage -> "group" to destination.conversationId.value
        }
        return success(
            buildJsonObject {
                put("status", "SENT")
                put("requestId", command.requestId)
                put("destinationLabel", destination.displayName ?: id)
                put("canonicalDestination", "${destination.workspace.provider.id.value}://${destination.workspace.id.value}/$kind/$id")
                put("messageId", sent.message.reference.id.value)
                command.thread?.rootMessage?.id?.value?.let { put("threadRootTimestamp", it) }
                sent.message.permalink?.let { put("permalink", it) }
            },
        )
    }

    private suspend fun callSearchUsers(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val term = args.string("query")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_QUERY")
        val limit = args.int("limit") ?: 20
        if (limit !in 1..100) return toolError("INVALID_LIMIT")
        val providerId = args.string("providerId")
        if (providerId != null && providerId != connector.providerId) {
            return toolError("PROVIDER_MISMATCH")
        }
        val refresh = args.bool("refresh") ?: true
        return when (
            val result = connector.resolveDestination(
                DestinationQuery(
                    workspace = connector.workspace,
                    kind = DestinationKind.USER,
                    searchTerm = term,
                    limit = limit,
                    refresh = refresh,
                ),
            )
        ) {
            is ConnectorResult.Success -> {
                val matches = connector.searchUserDirectory(term, limit)
                if (refresh && matches.isEmpty() && result.value.candidates.isEmpty() &&
                    !connector.supportsLiveUserSearch
                ) {
                    return toolError("USER_SEARCH_NOT_CONFIGURED")
                }
                val matchJson = if (matches.isNotEmpty()) {
                    matches.map { match ->
                        buildJsonObject {
                            put("userId", match.user.userId)
                            match.user.displayName?.let { put("displayName", it) }
                            match.user.realName?.let { put("realName", it) }
                            match.user.username?.let { put("username", it) }
                            put("matchType", match.matchType)
                            put("matchedFields", JsonArray(match.matchedFields.sortedBy { it.name }.map { JsonPrimitive(it.name) }))
                            match.user.isBot?.let { put("isBot", it) }
                            match.user.isDeleted?.let { put("isDeleted", it) }
                            match.user.isRestricted?.let { put("isRestricted", it) }
                        }
                    }
                } else {
                    // When no persistent directory store is installed, live People search
                    // still returns canonical destinations. Do not report matches=[] beside
                    // a non-empty candidate list: the candidate identity is the result.
                    result.value.candidates.filterIsInstance<MessagingDestination.User>().map { user ->
                        buildJsonObject {
                            put("userId", user.userId.value)
                            user.displayName?.let { put("displayName", it) }
                            user.username?.let { put("username", it) }
                            put("matchType", "RESOLVED_DESTINATION")
                            put("matchedFields", JsonArray(emptyList()))
                        }
                    }
                }
                success(
                    buildJsonObject {
                        put("query", term)
                        put("workspaceId", connector.workspace.id.value)
                        put("liveSearchAvailable", connector.supportsLiveUserSearch)
                        put("candidates", JsonArray(result.value.candidates.map(::destinationJson)))
                        put("matches", JsonArray(matchJson))
                    },
                )
            }
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callSearchMessages(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        if (!connector.supports(ConnectorCapability.SEARCH_MESSAGES)) {
            return toolError("UNSUPPORTED_CAPABILITY", ConnectorCapability.SEARCH_MESSAGES.name)
        }
        val text = args.string("query")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_QUERY")
        if (text.length > 1_000) return toolError("INVALID_QUERY_LENGTH")
        val conversationId = args.string("conversationId")?.let {
            if (!it.matches(Regex("^[CDG][A-Z0-9]{2,}$"))) return toolError("INVALID_CONVERSATION_ID")
            ConversationId(it)
        }
        val fromUserId = args.string("fromUserId")?.let {
            if (!it.matches(Regex("^U[A-Z0-9]{2,}$"))) return toolError("INVALID_FROM_USER_ID")
            UserId(it)
        }
        val toUserId = args.string("toUserId")?.let {
            if (!it.matches(Regex("^U[A-Z0-9]{2,}$"))) return toolError("INVALID_TO_USER_ID")
            UserId(it)
        }
        fun parseDate(name: String): java.time.LocalDate? {
            val value = args.string(name) ?: return null
            return runCatching { java.time.LocalDate.parse(value) }.getOrNull()
        }
        val after = parseDate("after") ?: if (args.string("after") != null) return toolError("INVALID_AFTER_DATE") else null
        val before = parseDate("before") ?: if (args.string("before") != null) return toolError("INVALID_BEFORE_DATE") else null
        val on = parseDate("on") ?: if (args.string("on") != null) return toolError("INVALID_ON_DATE") else null
        if (after != null && before != null && after.isAfter(before)) return toolError("INVALID_DATE_RANGE")
        val page = args.int("page") ?: 1
        if (page < 1) return toolError("INVALID_PAGE")
        val pageSize = args.int("pageSize") ?: 100
        if (pageSize !in 1..100) return toolError("INVALID_PAGE_SIZE")
        val query = MessageSearchQuery(
            text = text,
            conversationId = conversationId,
            fromUserId = fromUserId,
            toUserId = toUserId,
            after = after,
            before = before,
            on = on,
            threadOnly = args.bool("threadOnly") ?: false,
            page = page,
            pageSize = pageSize,
        )
        return when (val result = connector.searchMessages(query)) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("matches", JsonArray(result.value.matches.map { match ->
                        buildJsonObject {
                            put("workspaceId", match.conversation.workspace.id.value)
                            put("conversation", buildJsonObject {
                                put("id", match.conversation.id.value)
                                put("kind", match.conversation.kind.name)
                                put("name", match.conversation.displayName?.let(::JsonPrimitive) ?: JsonNull)
                            })
                            put("message", buildJsonObject {
                                put("id", match.message.id.value)
                                put("threadRootMessageId", match.threadRootMessageId?.value?.let(::JsonPrimitive) ?: JsonNull)
                            })
                            put("author", match.author?.let { author ->
                                buildJsonObject {
                                    put("id", author.id.value)
                                    put("displayName", author.displayName?.let(::JsonPrimitive) ?: JsonNull)
                                    put("username", match.username?.let(::JsonPrimitive) ?: JsonNull)
                                }
                            } ?: JsonNull)
                            put("sentAt", match.sentAt.toString())
                            put("text", match.body)
                            put("permalink", match.permalink?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    }))
                    put("pagination", buildJsonObject {
                        put("page", result.value.page)
                        put("pageSize", result.value.pageSize)
                        put("totalMatches", result.value.totalMatches?.let(::JsonPrimitive) ?: JsonNull)
                        put("totalPages", result.value.totalPages?.let(::JsonPrimitive) ?: JsonNull)
                        put("hasMore", result.value.hasMore)
                    })
                    put("requestId", result.value.requestId?.let(::JsonPrimitive) ?: JsonNull)
                    put("providerQuery", result.value.providerQuery?.let(::JsonPrimitive) ?: JsonNull)
                },
            )
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callResolveDestination(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments
        val workspaceError = checkWorkspace(connector, args)
        if (workspaceError != null) return workspaceError
        val kind = args.string("destinationKind")?.let {
            enumValueOrNull<DestinationKind>(it) ?: return toolError("INVALID_DESTINATION_KIND")
        } ?: return toolError("MISSING_DESTINATION_KIND")
        val term = args.string("query")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_QUERY")
        val limit = args.int("limit") ?: 20
        if (limit !in 1..100) return toolError("INVALID_LIMIT")
        val providerId = args.string("providerId")
        if (providerId != null && providerId != connector.providerId) {
            return success(buildJsonObject { put("candidates", JsonArray(emptyList())) })
        }
        return when (
            val result = connector.resolveDestination(
                DestinationQuery(
                    workspace = connector.workspace,
                    kind = kind,
                    searchTerm = term,
                    limit = limit,
                    refresh = args.bool("refresh") ?: true,
                ),
            )
        ) {
            is ConnectorResult.Success -> success(
                buildJsonObject {
                    put("candidates", JsonArray(result.value.candidates.map(::destinationJson)))
                },
            )
            is ConnectorResult.Failure -> connectorError(result.error)
        }
    }

    private suspend fun callModifyEmojiReaction(
        connector: SlackApplicationApi,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments ?: return toolError("MISSING_ARGUMENTS")
        val workspaceId = args.string("workspaceId")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_WORKSPACE_ID")
        if (workspaceId != connector.workspace.id.value) return toolError("WRONG_WORKSPACE")

        val message = args["message"] as? JsonObject
            ?: return toolError("MISSING_MESSAGE")
        val conversation = message["conversation"] as? JsonObject
            ?: return toolError("MISSING_CONVERSATION")
        val messageWorkspace = conversation["workspace"] as? JsonObject
            ?: return toolError("MISSING_MESSAGE_WORKSPACE")
        val messageProvider = messageWorkspace["provider"] as? JsonObject
            ?: return toolError("MISSING_MESSAGE_PROVIDER")
        val messageProviderId = messageProvider.string("id")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_MESSAGE_PROVIDER_ID")
        if (messageProviderId != connector.providerId) return toolError("UNSUPPORTED_PROVIDER")
        val messageWorkspaceId = messageWorkspace.string("id")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_MESSAGE_WORKSPACE_ID")
        if (messageWorkspaceId != workspaceId) return toolError("MESSAGE_WORKSPACE_MISMATCH")
        val conversationId = conversation.string("id")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_CONVERSATION_ID")
        val kind = conversation.string("kind")?.let {
            enumValueOrNull<ConversationKind>(it) ?: return toolError("INVALID_CONVERSATION_KIND")
        } ?: return toolError("MISSING_CONVERSATION_KIND")
        val messageId = message.string("id")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_MESSAGE_ID")
        val threadMetadata = when (val value = message["thread"]) {
            null, JsonNull -> null
            is JsonObject -> value
            else -> return toolError("INVALID_THREAD_METADATA")
        }
        val nestedThreadConversationId = threadMetadata?.string("conversationId")
        if (nestedThreadConversationId != null && nestedThreadConversationId != conversationId) {
            return toolError("THREAD_CONVERSATION_MISMATCH")
        }
        val nestedThreadRootMessageId = threadMetadata?.string("rootMessageId")
        val flatThreadRootMessageId = message.string("threadRootMessageId")
        if (nestedThreadRootMessageId != null && flatThreadRootMessageId != null &&
            nestedThreadRootMessageId != flatThreadRootMessageId
        ) {
            return toolError("THREAD_ROOT_IDENTITY_MISMATCH")
        }
        val threadRootValue = nestedThreadRootMessageId ?: flatThreadRootMessageId
        if (threadMetadata != null && threadRootValue == null) {
            return toolError("INVALID_THREAD_ROOT_MESSAGE_ID")
        }
        val threadRootMessageId = threadRootValue?.let { value ->
            if (!SLACK_THREAD_TIMESTAMP.matches(value) || value == messageId) {
                return toolError("INVALID_THREAD_ROOT_MESSAGE_ID")
            }
            MessageId(value)
        }
        val emoji = args.string("emoji")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_EMOJI")
        val action = args.string("action")?.let {
            enumValueOrNull<dev.mariusz.sphinx.domain.EmojiReactionAction>(it)
                ?: return toolError("INVALID_REACTION_ACTION")
        } ?: return toolError("MISSING_REACTION_ACTION")
        val requestId = args.string("requestId")?.takeIf(String::isNotBlank)
            ?: return toolError("MISSING_REQUEST_ID")

        val command = dev.mariusz.sphinx.domain.EmojiReactionCommand(
            message = dev.mariusz.sphinx.domain.MessageReference(
                conversation = ScopedConversationReference(
                    workspace = connector.workspace,
                    id = ConversationId(conversationId),
                    kind = kind,
                ),
                id = dev.mariusz.sphinx.domain.MessageId(messageId),
                threadRootMessageId = threadRootMessageId,
            ),
            emoji = emoji,
            action = action,
            requestId = requestId,
        )

        val proposal = try {
            connector.modifyReaction(command)
        } catch (error: IllegalStateException) {
            return if (error.message.orEmpty().contains("Request ID")) {
                toolError("REQUEST_ID_CONFLICT")
            } else {
                toolError("REACTION_PROPOSAL_PREPARE_FAILED")
            }
        }

        proposal.failureCode?.takeIf(String::isNotBlank)?.let { failureCode ->
            if (failureCode == "AUTHENTICATION_REQUIRED") return toolError(failureCode)
        }

        return when (proposal.status) {
            EmojiReactionProposalStatus.PENDING_REVIEW -> success(
                buildJsonObject {
                    put("status", proposal.status.name)
                    put("requestId", proposal.requestId)
                    put("workspaceId", workspaceId)
                    put("conversationId", conversationId)
                    put("conversationKind", kind.name)
                    put("messageId", messageId)
                    threadRootMessageId?.value?.let { put("threadRootMessageId", it) }
                    put("canonicalDestination", proposal.canonicalDestination)
                    put("emoji", emoji)
                    put("action", action.name)
                    put("preparedAt", proposal.preparedAt.toString())
                    put("expiresAt", proposal.expiresAt.toString())
                    put("requiresDesktopConfirmation", true)
                    put("providerMutationPerformed", false)
                },
            )
            EmojiReactionProposalStatus.DENIED -> connectorError(
                ConnectorError.OutboundDenied(
                    canonicalAddress = proposal.canonicalDestination,
                    reason = proposal.denialReason ?: "OUTBOUND_DENIED",
                    policyVersion = 0,
                ),
            )
            else -> success(
                buildJsonObject {
                    put("status", proposal.status.name)
                    put("requestId", proposal.requestId)
                    put("workspaceId", workspaceId)
                    put("conversationId", conversationId)
                    put("conversationKind", kind.name)
                    put("messageId", messageId)
                    threadRootMessageId?.value?.let { put("threadRootMessageId", it) }
                    put("emoji", emoji)
                    put("action", action.name)
                    put("canonicalDestination", proposal.canonicalDestination)
                    put("requiresDesktopConfirmation", false)
                    proposal.outcome?.let { outcome ->
                        val resultConversation = outcome.message.conversation
                        val resultWorkspace = connector.workspace
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "message",
                                    buildJsonObject {
                                        put(
                                            "conversation",
                                            buildJsonObject {
                                                put(
                                                    "workspace",
                                                    buildJsonObject {
                                                        put(
                                                            "provider",
                                                            buildJsonObject {
                                                                put("id", resultWorkspace.provider.id.value)
                                                                put("displayName", resultWorkspace.provider.displayName?.let(::JsonPrimitive) ?: JsonNull)
                                                            },
                                                        )
                                                        put("id", resultWorkspace.id.value)
                                                        put("displayName", resultWorkspace.displayName?.let(::JsonPrimitive) ?: JsonNull)
                                                    },
                                                )
                                                put("id", resultConversation.id.value)
                                                put("kind", resultConversation.kind.name)
                                                put("displayName", resultConversation.displayName?.let(::JsonPrimitive) ?: JsonNull)
                                                put("permalink", resultConversation.permalink?.let(::JsonPrimitive) ?: JsonNull)
                                            },
                                        )
                                        put("id", outcome.message.id.value)
                                        outcome.message.threadRootMessageId?.value?.let {
                                            put("threadRootMessageId", it)
                                        }
                                    },
                                )
                                put("emoji", outcome.emoji)
                                put("action", outcome.action.name)
                                put("changed", outcome.changed)
                                put("postActionState", outcome.postActionState)
                            },
                        )
                        // Keep the commonly consumed scalar fields at the top level
                        // for simple clients; the nested result is the full domain result.
                        put("changed", outcome.changed)
                        put("postActionState", outcome.postActionState)
                    }
                    proposal.failureCode?.let { put("failureCode", it) }
                    // This field describes the original proposal outcome, not a new
                    // provider call made by this MCP replay. Unknown CONSUMED outcomes
                    // remain null so clients must not infer that no mutation happened.
                    put(
                        "providerMutationPerformed",
                        when (proposal.status) {
                            EmojiReactionProposalStatus.CONSUMED ->
                                proposal.outcome?.changed?.let(::JsonPrimitive) ?: JsonNull
                            EmojiReactionProposalStatus.CONFIRMING -> JsonNull
                            else -> JsonPrimitive(false)
                        },
                    )
                    if (proposal.status == EmojiReactionProposalStatus.CONFIRMING) {
                        put("retryable", false)
                    }
                },
            )
        }
    }

    private fun checkWorkspace(connector: SlackApplicationApi, args: JsonObject?): CallToolResult? {
        val workspaceId = args.string("workspaceId")
        if (workspaceId != null && workspaceId != connector.workspace.id.value) {
            return toolError("WORKSPACE_MISMATCH")
        }
        val providerId = args.string("providerId")
        if (providerId != null && providerId != connector.providerId) {
            return toolError("PROVIDER_MISMATCH")
        }
        return null
    }

    /**
     * Expose the targeted UI traversal outcome without claiming that the UI provides
     * exhaustive server-side history. Cached/non-Playwright reads leave traversal fields null.
     */
    private fun conversationHistoryPageResult(page: MessagePage, operatorUserId: String): CallToolResult = success(
        buildJsonObject {
            put("messages", JsonArray(page.messages.map { messageJson(it, operatorUserId) }))
            put("nextCursor", page.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
            val traversal = page.metadata["historyTraversal"]
            put(
                "historyCoverage",
                if (traversal != null) "TARGETED_UI_TRAVERSAL" else "PROVIDER_HISTORY_SNAPSHOT",
            )
            put("searchExhaustive", false)
            put(
                "olderSlackHistoryLoaded",
                page.metadata["olderSlackHistoryLoaded"]?.toBooleanStrictOrNull()
                    ?.let(::JsonPrimitive) ?: JsonNull,
            )
            put(
                "reachedConversationStart",
                page.metadata["reachedConversationStart"]?.toBooleanStrictOrNull()
                    ?.let(::JsonPrimitive) ?: JsonNull,
            )
            put("historyTraversal", traversal?.let(::JsonPrimitive) ?: JsonNull)
            put(
                "historyScrollIterations",
                page.metadata["historyScrollIterations"]?.toIntOrNull()
                    ?.let(::JsonPrimitive) ?: JsonNull,
            )
            put("absenceConclusion", "NO_EXHAUSTIVE_ABSENCE_CLAIM")
            page.freshness?.let { freshness ->
                put(
                    "freshness",
                    buildJsonObject {
                        put("sourceState", freshness.sourceState)
                        put("lastSuccessfulScanAt", freshness.lastSuccessfulScanAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                        put("refreshedAt", freshness.refreshedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                        put("stale", freshness.stale)
                    },
                )
            }
        },
    )

    private fun pageResult(page: MessagePage, operatorUserId: String): CallToolResult = success(
        buildJsonObject {
            put("messages", JsonArray(page.messages.map { messageJson(it, operatorUserId) }))
            put("nextCursor", page.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
            page.freshness?.let { freshness ->
                put(
                    "freshness",
                    buildJsonObject {
                        put("sourceState", freshness.sourceState)
                        put("lastSuccessfulScanAt", freshness.lastSuccessfulScanAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                        put("refreshedAt", freshness.refreshedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                        put("stale", freshness.stale)
                    },
                )
            }
        },
    )

    private fun messageJson(
        message: dev.mariusz.sphinx.domain.NormalizedMessage,
        operatorUserId: String,
    ) = buildJsonObject {
        put(
            "provider",
            buildJsonObject {
                put("id", message.reference.conversation.workspace.provider.id.value)
                put("displayName", message.reference.conversation.workspace.provider.displayName ?: "Slack")
            },
        )
        put("workspaceId", message.reference.conversation.workspace.id.value)
        put(
            "conversation",
            buildJsonObject {
                put("id", message.reference.conversation.id.value)
                put("kind", message.reference.conversation.kind.name)
                put("name", message.reference.conversation.displayName?.let(::JsonPrimitive) ?: JsonNull)
                put("permalink", message.reference.conversation.permalink?.let(::JsonPrimitive) ?: JsonNull)
            },
        )
        put("messageId", message.reference.id.value)
        put("operatorAuthored", message.author.id.value == operatorUserId)
        put(
            "author",
            buildJsonObject {
                put("id", message.author.id.value)
                put("displayName", message.author.displayName?.let(::JsonPrimitive) ?: JsonNull)
                put("username", message.author.username?.let(::JsonPrimitive) ?: JsonNull)
            },
        )
        put("sentAt", message.sentAt.toString())
        put("body", message.body)
        put("permalink", message.permalink?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "thread",
            message.thread?.let {
                buildJsonObject {
                    put("rootMessageId", it.rootMessage.id.value)
                    put("conversationId", it.rootMessage.conversation.id.value)
                }
            } ?: JsonNull,
        )
        put(
            "mentions",
            JsonArray(
                message.mentions.map { mention ->
                    buildJsonObject {
                        put("kind", mention.kind.name)
                        put("userId", mention.user?.id?.value?.let(::JsonPrimitive) ?: JsonNull)
                        put("token", mention.rawToken?.let(::JsonPrimitive) ?: JsonNull)
                    }
                },
            ),
        )
        put(
            "attachments",
            JsonArray(
                message.attachments.map { attachment ->
                    buildJsonObject {
                        put("id", attachment.id?.value?.let(::JsonPrimitive) ?: JsonNull)
                        put("fileName", attachment.fileName?.let(::JsonPrimitive) ?: JsonNull)
                        put("mediaType", attachment.mediaType?.let(::JsonPrimitive) ?: JsonNull)
                        put("sizeBytes", attachment.sizeBytes?.let(::JsonPrimitive) ?: JsonNull)
                        put("permalink", attachment.permalink?.let(::JsonPrimitive) ?: JsonNull)
                    }
                },
            ),
        )
        put("readState", message.readState.name)
        put("conversationReadState", message.conversationReadState.name)
        put("reactions", JsonArray(message.reactions.map { reaction ->
            buildJsonObject {
                put("name", reaction.name)
                put("count", reaction.count)
                put("reactedByCurrentUser", reaction.reactedByCurrentUser?.let(::JsonPrimitive) ?: JsonNull)
                put("users", JsonArray(reaction.users.map { user ->
                    buildJsonObject {
                        put("id", user.id.value)
                        put("displayName", user.displayName?.let(::JsonPrimitive) ?: JsonNull)
                    }
                }))
            }
        }))
        put("operatorRelevance", message.operatorRelevance?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "threadContext",
            message.threadContext?.let { context ->
                buildJsonObject {
                    put("completeness", context.completeness.name)
                    put("nextCursor", context.nextCursor?.let(::JsonPrimitive) ?: JsonNull)
                    put(
                        "replies",
                        JsonArray(
                            context.replies.map { reply ->
                                buildJsonObject {
                                    put("messageId", reply.messageId?.value?.let(::JsonPrimitive) ?: JsonNull)
                                    put(
                                        "operatorAuthored",
                                        reply.author?.id?.value?.let { JsonPrimitive(it == operatorUserId) } ?: JsonNull,
                                    )
                                    put(
                                        "author",
                                        reply.author?.let { author ->
                                            buildJsonObject {
                                                put("id", author.id.value)
                                                put("displayName", author.displayName?.let(::JsonPrimitive) ?: JsonNull)
                                            }
                                        } ?: JsonNull,
                                    )
                                    put("sentAt", reply.sentAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                                    put("body", reply.body)
                                    put("permalink", reply.permalink?.let(::JsonPrimitive) ?: JsonNull)
                                    put("attachments", JsonArray(reply.attachments.map { attachment ->
                                        buildJsonObject {
                                            put("id", attachment.id?.value?.let(::JsonPrimitive) ?: JsonNull)
                                            put("fileName", attachment.fileName?.let(::JsonPrimitive) ?: JsonNull)
                                            put("mediaType", attachment.mediaType?.let(::JsonPrimitive) ?: JsonNull)
                                            put("sizeBytes", attachment.sizeBytes?.let(::JsonPrimitive) ?: JsonNull)
                                            put("permalink", attachment.permalink?.let(::JsonPrimitive) ?: JsonNull)
                                        }
                                    }))
                                    put("mutationStateAvailable", reply.mutationStateAvailable)
                                    put("mutation", buildJsonObject {
                                        put("editedAt", reply.mutation.editedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                                        put("deletedAt", reply.mutation.deletedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                                    })
                                    put("reactions", JsonArray(reply.reactions.map { reaction ->
                                        buildJsonObject {
                                            put("name", reaction.name)
                                            put("count", reaction.count)
                                            put("reactedByCurrentUser", reaction.reactedByCurrentUser?.let(::JsonPrimitive) ?: JsonNull)
                                            put("users", JsonArray(reaction.users.map { user -> JsonPrimitive(user.id.value) }))
                                        }
                                    }))
                                    put(
                                        "mentions",
                                        JsonArray(
                                            reply.mentions.map { mention ->
                                                buildJsonObject {
                                                    put("kind", mention.kind.name)
                                                    put("userId", mention.user?.id?.value?.let(::JsonPrimitive) ?: JsonNull)
                                                    put("token", mention.rawToken?.let(::JsonPrimitive) ?: JsonNull)
                                                }
                                            },
                                        ),
                                    )
                                }
                            },
                        ),
                    )
                }
            } ?: JsonNull,
        )
        put("mutationStateAvailable", message.mutationStateAvailable?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "mutation",
            buildJsonObject {
                put("editedAt", message.mutation.editedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                put("deletedAt", message.mutation.deletedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
            },
        )
        put("collectedAt", message.collectedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun destinationJson(destination: MessagingDestination) = buildJsonObject {
        put("providerId", destination.workspace.provider.id.value)
        put("workspaceId", destination.workspace.id.value)
        when (destination) {
            is MessagingDestination.User -> {
                put("kind", "USER")
                put("id", destination.userId.value)
            }
            is MessagingDestination.Channel -> {
                put("kind", "CHANNEL")
                put("id", destination.conversationId.value)
            }
            is MessagingDestination.GroupDirectMessage -> {
                put("kind", "GROUP_DIRECT_MESSAGE")
                put("id", destination.conversationId.value)
            }
        }
        put("displayName", destination.displayName?.let(::JsonPrimitive) ?: JsonNull)
        val kind = when (destination) {
            is MessagingDestination.User -> "user"
            is MessagingDestination.Channel -> "channel"
            is MessagingDestination.GroupDirectMessage -> "group"
        }
        val id = when (destination) {
            is MessagingDestination.User -> destination.userId.value
            is MessagingDestination.Channel -> destination.conversationId.value
            is MessagingDestination.GroupDirectMessage -> destination.conversationId.value
        }
        put("canonicalDestination", "${destination.workspace.provider.id.value}://${destination.workspace.id.value}/$kind/$id")
    }

    private fun workspaceFeatureError(error: ConnectorError): CallToolResult = when (error) {
        is ConnectorError.UnsupportedCapability -> toolError("UNSUPPORTED_CAPABILITY", error.capability.name)
        is ConnectorError.AuthenticationRequired -> toolError("AUTHENTICATION_REQUIRED", error.detail)
        is ConnectorError.ProviderUnavailable -> toolError("PROVIDER_UNAVAILABLE", error.detail)
        is ConnectorError.Failed -> toolError(error.code, error.detail)
        else -> connectorError(error)
    }

    private fun connectorError(error: ConnectorError): CallToolResult = when (error) {
        is ConnectorError.UnsupportedCapability -> toolError("UNSUPPORTED_CAPABILITY", error.capability.name)
        is ConnectorError.ProviderUnavailable -> toolError(error.detail ?: "PROVIDER_UNAVAILABLE")
        is ConnectorError.AuthenticationRequired -> toolError("AUTHENTICATION_REQUIRED")
        is ConnectorError.Failed -> toolError(error.code)
        is ConnectorError.OutboundDenied -> toolError("OUTBOUND_DENIED", error.reason)
        is ConnectorError.SlackReactionTargetNotConfirmed ->
            toolError("SLACK_REACTION_TARGET_NOT_CONFIRMED", error.reason)
        is ConnectorError.SlackReactionOutcomeUnknown ->
            toolError("SLACK_REACTION_OUTCOME_UNKNOWN", error.reason)
    }

    private fun success(json: JsonObject): CallToolResult = CallToolResult(
        content = listOf(TextContent(json.toString())),
        isError = false,
        structuredContent = json,
    )

    private fun toolError(code: String, detail: String? = null): CallToolResult {
        val json = buildJsonObject {
            put("error", code)
            detail?.let { put("detail", it) }
        }
        return CallToolResult(
            content = listOf(TextContent(json.toString())),
            isError = true,
            structuredContent = json,
        )
    }

    private fun recentMessagesSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Optional provider ID filter"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("since", stringSchema("Only messages at or after this ISO-8601 instant", "date-time"))
            put("limit", integerSchema("Page size from 1 to 100", 1, 100, 20))
            put("cursor", stringSchema("Opaque cursor returned by the previous page"))
            put("unreadOnly", booleanSchema("Return only messages in conversations with explicit UNREAD state. Never opens unread conversations; only returns messages already available in a passive scan/cache.", false))
            put("conversationId", stringSchema("Optional exact conversation ID filter"))
            put("conversationKind", enumSchema(ConversationKind.entries.map { it.name }, "Optional conversation kind filter"))
            put("refresh", booleanSchema("Refresh Slack through the browser before reading; defaults to true. This may navigate between conversations and affect read state; navigation is gated by positive READ evidence and slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true (Slack's preference is best-effort). Set false to use cached data without a new scan; it may be stale or unavailable.", true))
        },
    )

    private fun conversationHistorySchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("conversationId", stringSchema("Exact provider conversation ID"))
            put("conversationKind", enumSchema(ConversationKind.entries.map { it.name }, "Conversation kind"))
            put("conversationName", stringSchema("Optional display name for context"))
            put("limit", integerSchema("Page size from 1 to 100", 1, 100, 50))
            put("cursor", stringSchema("Opaque cursor returned by the previous page"))
            put("oldest", stringSchema("Inclusive lower timestamp bound as ISO-8601 instant", "date-time"))
            put("latest", stringSchema("Inclusive upper timestamp bound as ISO-8601 instant", "date-time"))
            put("direction", enumSchema(PageDirection.entries.map { it.name }, "OLDER or NEWER"))
            put("refresh", booleanSchema("Refresh Slack through the browser before reading; defaults to true. This may navigate between conversations and affect read state; navigation is gated by positive READ evidence and slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true (Slack's preference is best-effort). Set false to use cached data without a new scan; it may be stale or unavailable."))
            put("includeThreadContext", booleanSchema("Always enabled. A supplied false is ignored; unavailable DOM evidence remains UNKNOWN/PARTIAL rather than disabling thread context.", true))
        },
        required = listOf("conversationId", "conversationKind"),
    )

    private fun messageByPermalinkSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("permalink", stringSchema("Exact Slack message archive permalink from the configured workspace-specific hostname", "uri"))
            put("refresh", booleanSchema("Refresh Slack through the browser before reading; defaults to true. This may navigate between conversations and affect read state.", true))
        },
        required = listOf("permalink"),
    )

    private fun threadByPermalinkSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("permalink", stringSchema("Exact root or reply permalink on the configured workspace-specific Slack hostname", "uri"))
        },
        required = listOf("permalink"),
    )

    private fun personalTodoListSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("status", enumSchema(PersonalTodoStatus.entries.map { it.name }, "PENDING, COMPLETED, SNOOZED or ALL; defaults to ALL"))
            put("sortBy", enumSchema(PersonalTodoSort.entries.map { it.name }, "DATE_DUE or DATE_CREATED"))
            put("sortDirection", enumSchema(SlackSortDirection.entries.map { it.name }, "ASC or DESC"))
            put("pageSize", integerSchema("Slack todo page size, from 1 to 50", 1, 50, 50))
            put("cursor", stringSchema("Opaque cursor returned by the previous page; leave unchanged"))
        },
    )

    private fun userGroupListSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("includeDisabled", booleanSchema("Include disabled user groups", false))
            put("includeUsers", booleanSchema("Include complete member ID lists in each group", false))
            put("includeCount", booleanSchema("Include member count", true))
        },
    )

    private fun userGroupMembersSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("userGroupId", stringSchema("Exact Slack user-group ID, S..."))
        },
        required = listOf("userGroupId"),
    )
    private fun globalThreadsViewSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
        },
    )

    private fun prepareManualSendSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("destinationKind", enumSchema(DestinationKind.entries.map { it.name }, "USER, CHANNEL or GROUP_DIRECT_MESSAGE"))
            put("destinationId", stringSchema("Exact Slack user ID, channel ID or group-DM conversation ID. For USER, a canonical U... ID can be used even when the user directory has not indexed the person yet; Sphinx still verifies the exact DM peer before sending."))
            put("recipientQuery", stringSchema("Optional exact Slack username/display name used by global People search when destinationKind=USER and the local directory does not yet know the user. This is a search hint only; destinationId remains authoritative and the opened DM peer ID must match it."))
            put("body", stringSchema("Exact message text to be reviewed by the operator"))
            put("requestId", stringSchema("Caller-generated idempotency key; a key cannot be reused for different content or after cancellation/confirmation"))
            put("threadRootTimestamp", stringSchema("Exact Slack root-message timestamp for a thread reply; required together with threadConversationId and threadConversationKind"))
            put("threadConversationId", stringSchema("Exact Slack conversation ID containing the root: D... for a 1:1 DM, C... for a channel, G... for a Group DM. For USER destinations this differs from destinationId, which is the peer U... ID."))
            put("threadConversationKind", enumSchema(ConversationKind.entries.map { it.name }, "Exact kind of the conversation containing the thread root: DIRECT_MESSAGE, GROUP_DIRECT_MESSAGE, PUBLIC_CHANNEL or PRIVATE_CHANNEL; required together with threadRootTimestamp and threadConversationId"))
        },
        required = listOf("destinationKind", "destinationId", "body", "requestId"),
    )

    private fun searchMessagesSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("query", stringSchema("Slack search text; not blank and up to 1000 characters"))
            put("conversationId", stringSchema("Optional exact C..., D... or G... conversation ID"))
            put("fromUserId", stringSchema("Optional exact Slack user ID"))
            put("toUserId", stringSchema("Optional exact Slack user ID"))
            put("after", stringSchema("Optional inclusive lower date bound (YYYY-MM-DD)", "date"))
            put("before", stringSchema("Optional upper date bound (YYYY-MM-DD)", "date"))
            put("on", stringSchema("Optional exact date (YYYY-MM-DD)", "date"))
            put("threadOnly", booleanSchema("Only return messages in threads", false))
            put("page", integerSchema("One-based page number", 1, 1000000, 1))
            put("pageSize", integerSchema("Maximum page size", 1, 100, 100))
        },
        required = listOf("query"),
    )

    private fun searchUsersSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Exact configured Slack workspace ID"))
            put("query", stringSchema("Slack user ID, display name, real name or username"))
            put("limit", integerSchema("Maximum candidates to return from 1 to 100", 1, 100, 20))
            put("refresh", booleanSchema("Refresh the guarded Slack browser snapshot and, when the captured people-search selectors are configured, search the live Slack people UI through Playwright; defaults to true. Set false for local-index-only search."))
        },
        required = listOf("query"),
    )

    private fun resolveDestinationSchema() = ToolSchema(
        properties = buildJsonObject {
            put("providerId", stringSchema("Provider ID; currently slack"))
            put("workspaceId", stringSchema("Configured workspace ID"))
            put("destinationKind", enumSchema(DestinationKind.entries.map { it.name }, "USER, CHANNEL or GROUP_DIRECT_MESSAGE"))
            put("query", stringSchema("Exact provider ID or display-name search"))
            put("limit", integerSchema("Maximum candidates to return from 1 to 100", 1, 100, 20))
            put("refresh", booleanSchema("Refresh Slack through the browser before resolving; defaults to true. This may navigate between conversations and affect read state; navigation is gated by positive READ evidence and slack.leaveUnseenMessagesUnreadPreferenceConfirmed=true (Slack's preference is best-effort). Set false to use cached data without a new scan; it may be stale or unavailable."))
        },
        required = listOf("destinationKind", "query"),
    )

    private fun modifyEmojiReactionSchema() = ToolSchema(
        properties = buildJsonObject {
            put("workspaceId", stringSchema("Exact configured Slack workspace ID"))
            put(
                "message",
                buildJsonObject {
                    put("type", "object")
                    put("description", "Provider-neutral MessageReference for the exact target, scoped by workspaceId above")
                    put(
                        "properties",
                        buildJsonObject {
                            put(
                                "conversation",
                                buildJsonObject {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        buildJsonObject {
                                            put(
                                                "workspace",
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put(
                                                                "provider",
                                                                buildJsonObject {
                                                                    put("type", "object")
                                                                    put("properties", buildJsonObject {
                                                                        put("id", stringSchema("Provider ID; must be slack"))
                                                                    })
                                                                    put("required", JsonArray(listOf(JsonPrimitive("id"))))
                                                                },
                                                            )
                                                            put("id", stringSchema("Exact workspace ID; must equal workspaceId"))
                                                        },
                                                    )
                                                    put("required", JsonArray(listOf(JsonPrimitive("provider"), JsonPrimitive("id"))))
                                                },
                                            )
                                            put("id", stringSchema("Exact provider conversation ID; must already be open in Slack"))
                                            put("kind", enumSchema(ConversationKind.entries.map { it.name }, "Exact provider conversation kind"))
                                        },
                                    )
                                    put("required", JsonArray(listOf(JsonPrimitive("workspace"), JsonPrimitive("id"), JsonPrimitive("kind"))))
                                },
                            )
                            put("id", stringSchema("Exact provider message ID/timestamp of the target message; for a threadContext.replies item use that reply's messageId, never the root message ID"))
                            put(
                                "thread",
                                buildJsonObject {
                                    put("type", "object")
                                    put("description", "Copy the exact thread object from the conversation-history message. Required for replies; omit/null for top-level messages.")
                                    put("properties", buildJsonObject {
                                        put("rootMessageId", stringSchema("Exact root timestamp from message.thread.rootMessageId"))
                                        put("conversationId", stringSchema("Must equal message.conversation.id"))
                                    })
                                    put("required", JsonArray(listOf(JsonPrimitive("rootMessageId"), JsonPrimitive("conversationId"))))
                                },
                            )
                            put("threadRootMessageId", stringSchema("Compatibility field for the exact root timestamp; prefer passing message.thread from conversation history unchanged."))
                        },
                    )
                    put("required", JsonArray(listOf(JsonPrimitive("conversation"), JsonPrimitive("id"))))
                },
            )
            put("emoji", stringSchema("Exact emoji name/codepoint as represented by the configured reaction picker"))
            put("action", enumSchema(dev.mariusz.sphinx.domain.EmojiReactionAction.entries.map { it.name }, "ADD or REMOVE the operator's own reaction"))
            put("requestId", stringSchema("Caller-generated idempotency key scoped to the workspace"))
        },
        required = listOf("workspaceId", "message", "emoji", "action", "requestId"),
    )

    private fun stringSchema(description: String, format: String? = null) = buildJsonObject {
        put("type", "string")
        put("description", description)
        format?.let { put("format", it) }
    }

    private fun integerSchema(description: String, minimum: Int, maximum: Int, default: Int) = buildJsonObject {
        put("type", "integer")
        put("description", description)
        put("minimum", minimum)
        put("maximum", maximum)
        put("default", default)
    }

    private fun booleanSchema(description: String, default: Boolean? = null) = buildJsonObject {
        put("type", "boolean")
        put("description", description)
        default?.let { put("default", it) }
    }

    private fun enumSchema(values: List<String>, description: String) = buildJsonObject {
        put("type", "string")
        put("enum", JsonArray(values.map(::JsonPrimitive)))
        put("description", description)
    }

    private fun JsonObject?.string(name: String): String? =
        this?.get(name)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

    private fun JsonObject?.int(name: String): Int? =
        this?.get(name)?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

    private fun JsonObject?.bool(name: String): Boolean? =
        this?.get(name)?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }

    private inline fun <reified T : Enum<T>> enumValueOrNull(value: String): T? =
        enumValues<T>().firstOrNull { it.name == value }

    private companion object {
        const val RECENT_MESSAGES_TOOL = "sphinx_recent_messages"
        const val UNREAD_CONVERSATIONS_TOOL = "sphinx_unread_conversations"
        const val LIST_PERSONAL_TODOS_TOOL = "sphinx_list_todos"
        const val LIST_USER_GROUPS_TOOL = "sphinx_list_user_groups"
        const val LIST_USER_GROUP_MEMBERS_TOOL = "sphinx_list_user_group_members"
        const val CONVERSATION_HISTORY_TOOL = "sphinx_conversation_history"
        const val MESSAGE_BY_PERMALINK_TOOL = "sphinx_message_by_permalink"
        const val THREAD_BY_PERMALINK_TOOL = "sphinx_thread_by_permalink"
        const val RESOLVE_DESTINATION_TOOL = "sphinx_resolve_destination"
        const val SEARCH_USERS_TOOL = "sphinx_search_users"
        const val SEARCH_MESSAGES_TOOL = "sphinx_search_messages"
        val SLACK_DM_CONVERSATION_ID = Regex("^D[A-Z0-9]{4,30}$")
        val SLACK_CHANNEL_ID = Regex("^C[A-Z0-9]{4,30}$")
        val SLACK_GROUP_DM_ID = Regex("^G[A-Z0-9]{4,30}$")
        val SLACK_THREAD_TIMESTAMP = Regex("^\\d{10}\\.\\d{6}$")

        const val GLOBAL_THREADS_VIEW_TOOL = "sphinx_threads_view"
        const val NAVIGATE_GLOBAL_THREADS_VIEW_TOOL = "sphinx_navigate_threads_view"
        const val PREPARE_MANUAL_SEND_TOOL = "sphinx_prepare_manual_send"
        const val SEND_MESSAGE_TOOL = "sphinx_send_message"
        const val MODIFY_EMOJI_REACTION_TOOL = "sphinx_modify_emoji_reaction"

        val READ_ONLY_ANNOTATIONS = ToolAnnotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = true,
        )

        // This MCP operation only writes a local approval proposal. The actual
        // Slack mutation is separately gated by the Desktop Confirm action.
        val MODIFY_REACTION_ANNOTATIONS = ToolAnnotations(
            readOnlyHint = false,
            destructiveHint = true,
            idempotentHint = true,
            openWorldHint = true,
        )

        // These tools may navigate the active Slack browser during a refresh. Even though
        // navigation is gated, Slack's leave-unseen preference is only best-effort.
        val LIVE_SCAN_ANNOTATIONS = ToolAnnotations(
            readOnlyHint = false,
            destructiveHint = true,
            idempotentHint = false,
            openWorldHint = true,
        )
    }
}
