package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.connectors.slack.SlackAttachmentSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackMessageSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadState
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateReader
import dev.mariusz.sphinx.connectors.slack.SlackConversationReadStateSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackConversationHistoryObservation
import dev.mariusz.sphinx.connectors.slack.SlackConversationHistoryReader
import dev.mariusz.sphinx.connectors.slack.SlackMessagingConnector
import dev.mariusz.sphinx.connectors.slack.SlackSnapshotReader
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewReader
import dev.mariusz.sphinx.connectors.slack.SlackThreadsNavigationReader
import dev.mariusz.sphinx.connectors.slack.SlackThreadsNavigationResult
import dev.mariusz.sphinx.connectors.slack.SlackThreadsNavigationStatus
import dev.mariusz.sphinx.connectors.slack.SlackThreadsViewSnapshot
import dev.mariusz.sphinx.connectors.slack.SlackThreadListEntrySnapshot
import dev.mariusz.sphinx.connectors.slack.SlackUnreadState
import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.application.EmojiReactionProposalService
import dev.mariusz.sphinx.application.EmojiReactionProposalStatus
import dev.mariusz.sphinx.connectors.slack.SlackUiEmojiReactionSource
import dev.mariusz.sphinx.connectors.slack.SlackUiMessageSender
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConnectorCapability
import dev.mariusz.sphinx.domain.EmojiReactionAction
import dev.mariusz.sphinx.domain.EmojiReactionCommand
import dev.mariusz.sphinx.domain.EmojiReactionResult
import dev.mariusz.sphinx.domain.MessageId
import dev.mariusz.sphinx.domain.MessageReference
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.NormalizedMessage
import dev.mariusz.sphinx.domain.SentMessage
import dev.mariusz.sphinx.domain.SendMessageCommand
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteEmojiReactionProposalStore
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteOutboundAuditStore
import dev.mariusz.sphinx.infrastructure.sqlite.SqliteSlackUserDirectoryStore
import dev.mariusz.sphinx.connectors.slack.SlackUserDirectoryEntry
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuditRecord
import dev.mariusz.sphinx.security.OutboundAuditRecorder
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import dev.mariusz.sphinx.security.OutboundDenialNotifier
import dev.mariusz.sphinx.security.OutboundOperationType
import dev.mariusz.sphinx.security.OutboundOutcome
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.mcp.LocalMcpHost
import dev.mariusz.sphinx.mcp.McpHostConfig
import dev.mariusz.sphinx.mcp.ProviderNeutralMcpServerFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SlackMcpProviderModuleTest {
    @Test
    fun `exposes Slack MCP tools with safety annotations and prepares exact manual send proposals`() = runBlocking {
        var navigationStatus = SlackThreadsNavigationStatus.ALREADY_OPEN
        val auditDirectory = Files.createTempDirectory("sphinx-mcp-tools-test")
        val auditStore = SqliteOutboundAuditStore(auditDirectory.resolve("outbound-audit.db"))
        val userDirectoryStore = SqliteSlackUserDirectoryStore(auditDirectory.resolve("slack-users.db"))
        val userDirectoryObservedAt = Instant.parse("2026-11-19T10:00:00Z")
        userDirectoryStore.upsert(
            listOf(
                SlackUserDirectoryEntry(
                    workspaceId = "T-TEST",
                    userId = "U1234567",
                    displayName = "Alex",
                    realName = "Alex One",
                    username = "alex.one",
                    isBot = false,
                    isDeleted = false,
                    isRestricted = false,
                    firstSeenAt = userDirectoryObservedAt,
                    lastSeenAt = userDirectoryObservedAt,
                    updatedAt = userDirectoryObservedAt,
                ),
                SlackUserDirectoryEntry(
                    workspaceId = "T-TEST",
                    userId = "U-ALEX-2",
                    displayName = "Alex",
                    realName = "Alex Two",
                    username = "alex.two",
                    firstSeenAt = userDirectoryObservedAt,
                    lastSeenAt = userDirectoryObservedAt,
                    updatedAt = userDirectoryObservedAt,
                ),
            ),
        )
        val connector = SlackMessagingConnector(
            source = FakeReader(
                listOf(
                    message(
                        id = "200.1",
                        sender = "U1234567",
                        senderName = "Alex",
                        kind = ConversationKind.DIRECT_MESSAGE,
                        conversation = "D1234567",
                    ),
                    message(
                        id = "200.2",
                        sender = "U-ALEX-2",
                        senderName = "Alex",
                        kind = ConversationKind.GROUP_DIRECT_MESSAGE,
                        conversation = "G1234567",
                    ),
                    message(
                        id = "1794935736.924989",
                        mentions = setOf("U-OPERATOR"),
                        conversation = "C1234567",
                    ).copy(
                        threadRootTs = "1794935736.924989",
                        threadMessages = listOf(
                            dev.mariusz.sphinx.connectors.slack.SlackThreadMessageSnapshot(
                                messageId = "1794935737.000001",
                                senderId = "U-REPLY",
                                senderName = "Thread Reply",
                                sentAt = "2026-11-19T10:02:00Z",
                                text = "First reply available from permalink lookup",
                                permalink = "https://sphinx-lab.slack.com/archives/C1234567/p1794935737000001",
                            ),
                            dev.mariusz.sphinx.connectors.slack.SlackThreadMessageSnapshot(
                                messageId = "1794935737.000002",
                                senderId = "U-OPERATOR",
                                senderName = "Operator",
                                sentAt = "2026-11-19T10:03:00Z",
                                text = "Second reply available from permalink lookup",
                                permalink = "https://sphinx-lab.slack.com/archives/C1234567/p1794935737000002",
                            ),
                        ),
                    ),
                ),
                threadsView = SlackThreadsViewSnapshot(
                    capturedAt = Instant.parse("2026-11-19T10:05:00Z"),
                    navigationUnreadState = SlackUnreadState.UNKNOWN,
                    entries = listOf(
                        SlackThreadListEntrySnapshot(
                            conversationId = "C-THREAD",
                            conversationName = "#general",
                            rootMessageTs = "100.1",
                            latestReply = dev.mariusz.sphinx.connectors.slack.SlackThreadMessageSnapshot(
                                messageId = "100.2",
                                senderId = "U-REPLY",
                                senderName = "Reply Author",
                                sentAt = "2026-11-19T10:04:00Z",
                                text = "latest reply",
                                permalink = "https://app.slack.com/archives/C-THREAD/p1002",
                            ),
                            unreadState = SlackUnreadState.UNREAD,
                        ),
                    ),
                ),
                navigationStatus = { navigationStatus },
                supportsManualSend = true,
                targetedHistoryEnabled = true,
                targetedHistoryReachedStart = true,
                targetedHistoryScrollIterations = 3,
            ),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            threadContextSupported = true,
            sendMessagesEnabled = true,
            outboundAuditRecorder = auditStore,
            outboundDenialNotifier = auditStore,
            outboundPolicy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(rules = listOf("^slack://T-TEST/user/U-ALLOWED$")),
            ),
            userDirectoryStore = userDirectoryStore,
        )
        val manualSendService = ManualSendConfirmationService(sender = connector)
        val module = SlackMcpProviderModule(
            connectorProvider = { connector },
            manualSendConfirmationServiceProvider = { manualSendService },
        )
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals("READY", diagnostics.providers.single().state.name)
            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
            )
            try {
                // A present-but-empty tools capability object is valid MCP metadata:
                // the concrete tool catalogue is discovered separately with tools/list.
                val serverCapabilities = requireNotNull(client.serverCapabilities)
                assertNotNull(serverCapabilities.tools)
                assertEquals(false, serverCapabilities.tools?.listChanged)
                val serverInstructions = client.serverInstructions.orEmpty()
                assertTrue(serverInstructions.contains("tools/list"))
                assertTrue(serverInstructions.contains("capabilities.tools"))
                val tools = client.listTools().tools
                assertEquals(
                    setOf(
                        "sphinx_providers_health",
                        "sphinx_recent_messages",
                        "sphinx_unread_conversations",
                        "sphinx_list_todos",
                        "sphinx_list_user_groups",
                        "sphinx_list_user_group_members",
                        "sphinx_conversation_history",
                        "sphinx_message_by_permalink",
                        "sphinx_thread_by_permalink",
                        "sphinx_resolve_destination",
                        "sphinx_search_users",
                        "sphinx_search_messages",
                        "sphinx_threads_view",
                        "sphinx_navigate_threads_view",
                        "sphinx_prepare_manual_send",
                        "sphinx_send_message",
                        "sphinx_modify_emoji_reaction",
                        "modify_emoji_reaction",
                        "resolve_destination",
                        "prepare_manual_send",
                        "send_message",
                        "sphinx.send_message",
                    ),
                    tools.map { it.name }.toSet(),
                )
                val liveScanToolNames = setOf(
                    "sphinx_recent_messages",
                    "sphinx_conversation_history",
                    "sphinx_message_by_permalink",
                    "sphinx_resolve_destination",
                    "sphinx_search_users",
                    "resolve_destination",
                )
                tools.filter { it.name in liveScanToolNames }.forEach { tool ->
                    assertEquals(false, tool.annotations?.readOnlyHint, tool.name)
                    assertEquals(true, tool.annotations?.destructiveHint, tool.name)
                    assertEquals(false, tool.annotations?.idempotentHint, tool.name)
                }
                val unreadConversationsTool = tools.single { it.name == "sphinx_unread_conversations" }
                assertEquals(true, unreadConversationsTool.annotations?.readOnlyHint)
                assertEquals(false, unreadConversationsTool.annotations?.destructiveHint)
                assertEquals(true, unreadConversationsTool.annotations?.idempotentHint)

                listOf("sphinx_list_todos", "sphinx_list_user_groups", "sphinx_list_user_group_members").forEach { name ->
                    val tool = tools.single { it.name == name }
                    assertEquals(true, tool.annotations?.readOnlyHint, name)
                    assertEquals(false, tool.annotations?.destructiveHint, name)
                    assertEquals(true, tool.annotations?.idempotentHint, name)
                }

                val passiveThreadsTool = tools.single { it.name == "sphinx_threads_view" }
                assertEquals(true, passiveThreadsTool.annotations?.readOnlyHint)
                assertEquals(false, passiveThreadsTool.annotations?.destructiveHint)
                assertEquals(true, passiveThreadsTool.annotations?.idempotentHint)

                val searchTool = tools.single { it.name == "sphinx_search_messages" }
                assertEquals(true, searchTool.annotations?.readOnlyHint)
                assertEquals(false, searchTool.annotations?.destructiveHint)
                assertEquals(true, searchTool.annotations?.idempotentHint)
                assertTrue(searchTool.description.orEmpty().contains("search.messages"))
                assertTrue(searchTool.description.orEmpty().contains("search:read"))
                assertTrue(searchTool.inputSchema.properties?.keys.orEmpty().containsAll(
                    setOf("query", "conversationId", "fromUserId", "toUserId", "after", "before", "on", "threadOnly", "page", "pageSize"),
                ))
                assertEquals("date", searchTool.inputSchema.properties?.get("after")?.jsonObject?.get("format")?.jsonPrimitive?.content)
                val historyTool = tools.single { it.name == "sphinx_conversation_history" }
                assertTrue(historyTool.description.orEmpty().contains("bounded upward traversal"))
                assertTrue(historyTool.description.orEmpty().contains("virtualized DOM windows"))
                assertTrue(historyTool.description.orEmpty().contains("searchExhaustive remains false"))
                assertTrue(historyTool.description.orEmpty().contains("additional replies that are not loaded"))
                val prepareDescription = tools.single { it.name == "sphinx_prepare_manual_send" }.description.orEmpty()
                assertTrue(tools.single { it.name == "prepare_manual_send" }.description.orEmpty().contains("Compatibility alias"))
                assertTrue(tools.single { it.name == "resolve_destination" }.description.orEmpty().contains("Compatibility alias"))
                assertTrue(tools.single { it.name == "send_message" }.description.orEmpty().contains("Compatibility alias"))
                assertTrue(prepareDescription.contains("threadRootTimestamp"))
                assertTrue(prepareDescription.contains("threadConversationKind"))
                assertTrue(prepareDescription.contains("threadConversationId"))
                assertTrue(prepareDescription.contains("1:1 DM"))
                assertTrue(prepareDescription.contains("GROUP_DIRECT_MESSAGE"))
                val recentTool = tools.single { it.name == "sphinx_recent_messages" }
                assertTrue(recentTool.description.orEmpty().contains("bounded watcher read"))
                val permalinkTool = tools.single { it.name == "sphinx_message_by_permalink" }
                assertTrue(permalinkTool.description.orEmpty().contains("does not jump to the permalink, scroll older history"))
                assertTrue(permalinkTool.description.orEmpty().contains("UNKNOWN completeness"))
                val threadPermalinkTool = tools.single { it.name == "sphinx_thread_by_permalink" }
                assertEquals(true, threadPermalinkTool.annotations?.readOnlyHint)
                assertEquals(false, threadPermalinkTool.annotations?.destructiveHint)
                assertEquals(true, threadPermalinkTool.annotations?.idempotentHint)
                assertTrue(threadPermalinkTool.description.orEmpty().contains("strictly cache-only"))
                assertTrue(threadPermalinkTool.description.orEmpty().contains("does not refresh Playwright"))
                val threadsDescription = tools.single { it.name == "sphinx_threads_view" }.description.orEmpty()
                assertTrue(threadsDescription.contains("currently visible window"))
                assertTrue(threadsDescription.contains("hasMore remains null"))

                val navigationTool = tools.single { it.name == "sphinx_navigate_threads_view" }
                assertEquals(false, navigationTool.annotations?.readOnlyHint)
                assertEquals(true, navigationTool.annotations?.destructiveHint)
                assertEquals(false, navigationTool.annotations?.idempotentHint)

                // Preparing a proposal also refreshes Slack's browser-backed destination
                // list, so its tool metadata must disclose the same possible UI-state risk.
                val prepareTool = tools.single { it.name == "sphinx_prepare_manual_send" }
                assertEquals(false, prepareTool.annotations?.readOnlyHint)
                assertEquals(true, prepareTool.annotations?.destructiveHint)
                assertEquals(false, prepareTool.annotations?.idempotentHint)

                // Lock the advertised JSON-Schema contract, not just tool names.
                fun assertSchema(
                    toolName: String,
                    properties: Set<String>,
                    required: Set<String> = emptySet(),
                ) {
                    val schema = tools.single { it.name == toolName }.inputSchema
                    assertEquals(properties, schema.properties?.keys.orEmpty(), "$toolName properties")
                    assertEquals(required, schema.required.orEmpty().toSet(), "$toolName required")
                }
                assertSchema(
                    "sphinx_recent_messages",
                    setOf(
                        "providerId", "workspaceId", "since", "limit", "cursor",
                        "unreadOnly", "conversationId", "conversationKind", "refresh",
                    ),
                )
                assertSchema(
                    "sphinx_unread_conversations",
                    setOf("providerId", "workspaceId"),
                )
                assertSchema("sphinx_list_todos", setOf("providerId", "workspaceId", "status", "sortBy", "sortDirection", "pageSize", "cursor"))
                assertSchema("sphinx_list_user_groups", setOf("providerId", "workspaceId", "includeDisabled", "includeUsers", "includeCount"))
                assertSchema("sphinx_list_user_group_members", setOf("providerId", "workspaceId", "userGroupId"), setOf("userGroupId"))
                assertSchema(
                    "sphinx_conversation_history",
                    setOf(
                        "providerId", "workspaceId", "conversationId", "conversationKind",
                        "conversationName", "limit", "cursor", "oldest", "latest", "direction", "refresh",
                        "includeThreadContext",
                    ),
                    setOf("conversationId", "conversationKind"),
                )
                assertSchema(
                    "sphinx_message_by_permalink",
                    setOf("providerId", "workspaceId", "permalink", "refresh"),
                    setOf("permalink"),
                )
                assertSchema(
                    "sphinx_thread_by_permalink",
                    setOf("providerId", "workspaceId", "permalink"),
                    setOf("permalink"),
                )
                assertSchema(
                    "sphinx_resolve_destination",
                    setOf("providerId", "workspaceId", "destinationKind", "query", "limit", "refresh"),
                    setOf("destinationKind", "query"),
                )
                assertSchema(
                    "sphinx_search_users",
                    setOf("providerId", "workspaceId", "query", "limit", "refresh"),
                    setOf("query"),
                )
                assertSchema(
                    "sphinx_threads_view",
                    setOf("providerId", "workspaceId"),
                )
                assertSchema(
                    "sphinx_navigate_threads_view",
                    setOf("providerId", "workspaceId"),
                )
                assertSchema(
                    "sphinx_prepare_manual_send",
                    setOf(
                        "providerId", "workspaceId", "destinationKind", "destinationId", "recipientQuery", "body", "requestId",
                        "threadRootTimestamp", "threadConversationKind", "threadConversationId",
                    ),
                    setOf("destinationKind", "destinationId", "body", "requestId"),
                )

                val recentSchema = tools.single { it.name == "sphinx_recent_messages" }.inputSchema
                val recentLimitSchema = recentSchema.properties?.get("limit")?.jsonObject
                assertEquals("integer", recentLimitSchema?.get("type")?.jsonPrimitive?.content)
                assertEquals(1, recentLimitSchema?.get("minimum")?.jsonPrimitive?.intOrNull)
                assertEquals(100, recentLimitSchema?.get("maximum")?.jsonPrimitive?.intOrNull)
                assertEquals(20, recentLimitSchema?.get("default")?.jsonPrimitive?.intOrNull)
                assertEquals(
                    "date-time",
                    recentSchema.properties?.get("since")?.jsonObject?.get("format")?.jsonPrimitive?.content,
                )
                val permalinkSchema = tools.single { it.name == "sphinx_message_by_permalink" }.inputSchema
                assertEquals(
                    "uri",
                    permalinkSchema.properties?.get("permalink")?.jsonObject?.get("format")?.jsonPrimitive?.content,
                )
                val historySchema = tools.single { it.name == "sphinx_conversation_history" }.inputSchema
                assertTrue(historySchema.properties?.keys.orEmpty().containsAll(setOf("oldest", "latest")))
                assertEquals("date-time", historySchema.properties?.get("oldest")?.jsonObject?.get("format")?.jsonPrimitive?.content)
                assertEquals("date-time", historySchema.properties?.get("latest")?.jsonObject?.get("format")?.jsonPrimitive?.content)
                val includeThreadContextSchema = historySchema.properties?.get("includeThreadContext")?.jsonObject
                assertEquals(true, includeThreadContextSchema?.get("default")?.jsonPrimitive?.content?.toBoolean())
                assertTrue(includeThreadContextSchema?.get("description")?.jsonPrimitive?.content.orEmpty().contains("Always enabled"))
                assertEquals(
                    setOf("OLDER", "NEWER"),
                    historySchema.properties?.get("direction")?.jsonObject
                        ?.get("enum")?.jsonArray?.map { it.jsonPrimitive.content }?.toSet(),
                )
                val prepareSchema = tools.single { it.name == "sphinx_prepare_manual_send" }.inputSchema
                assertEquals(
                    setOf("USER", "CHANNEL", "GROUP_DIRECT_MESSAGE"),
                    prepareSchema.properties?.get("destinationKind")?.jsonObject
                        ?.get("enum")?.jsonArray?.map { it.jsonPrimitive.content }?.toSet(),
                )

                // Invalid input is rejected before any browser-backed connector call.
                fun errorCode(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): String {
                    assertTrue(result.isError == true)
                    return Json.parseToJsonElement(
                        assertIs<TextContent>(result.content.single()).text,
                    ).jsonObject.getValue("error").jsonPrimitive.content
                }

                assertEquals(
                    "UNSUPPORTED_CAPABILITY",
                    errorCode(client.callTool(name = "sphinx_list_todos", arguments = mapOf("workspaceId" to "T-TEST"))),
                )
                assertEquals(
                    "UNSUPPORTED_CAPABILITY",
                    errorCode(client.callTool(name = "sphinx_list_user_groups", arguments = mapOf("workspaceId" to "T-TEST"))),
                )
                assertEquals(
                    "UNSUPPORTED_CAPABILITY",
                    errorCode(client.callTool(name = "sphinx_list_user_group_members", arguments = mapOf("workspaceId" to "T-TEST", "userGroupId" to "S123456"))),
                )

                assertEquals(
                    "INVALID_TODO_STATUS",
                    errorCode(client.callTool(name = "sphinx_list_todos", arguments = mapOf("workspaceId" to "T-TEST", "status" to "ARCHIVED"))),
                )
                assertEquals(
                    "INVALID_PAGE_SIZE",
                    errorCode(client.callTool(name = "sphinx_list_todos", arguments = mapOf("workspaceId" to "T-TEST", "pageSize" to 51))),
                )
                assertEquals(
                    "INVALID_CURSOR",
                    errorCode(client.callTool(name = "sphinx_list_todos", arguments = mapOf("workspaceId" to "T-TEST", "cursor" to " "))),
                )
                assertEquals(
                    "WORKSPACE_MISMATCH",
                    errorCode(
                        client.callTool(
                            name = "sphinx_threads_view",
                            arguments = mapOf("workspaceId" to "T-OTHER"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_CONVERSATION_KIND",
                    errorCode(
                        client.callTool(
                            name = "sphinx_recent_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "conversationKind" to "NOT_A_KIND"),
                        ),
                    ),
                )

                assertEquals(
                    "INVALID_OLDEST",
                    errorCode(
                        client.callTool(
                            name = "sphinx_conversation_history",
                            arguments = mapOf(
                                "workspaceId" to "T-TEST",
                                "conversationId" to "C-TEST",
                                "conversationKind" to "PUBLIC_CHANNEL",
                                "oldest" to "not-a-timestamp",
                            ),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_TIME_RANGE",
                    errorCode(
                        client.callTool(
                            name = "sphinx_conversation_history",
                            arguments = mapOf(
                                "workspaceId" to "T-TEST",
                                "conversationId" to "C-TEST",
                                "conversationKind" to "PUBLIC_CHANNEL",
                                "oldest" to "2025-02-01T00:00:00Z",
                                "latest" to "2025-01-01T00:00:00Z",
                            ),
                        ),
                    ),
                )

                assertEquals(
                    "INVALID_AFTER_DATE",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "query" to "deploy", "after" to "yesterday"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_CONVERSATION_ID",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "query" to "deploy", "conversationId" to "not-a-conversation"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_PAGE_SIZE",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "query" to "deploy", "pageSize" to 101),
                        ),
                    ),
                )

                assertEquals(
                    "INVALID_SINCE",
                    errorCode(
                        client.callTool(
                            name = "sphinx_recent_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "since" to "not-an-instant"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_LIMIT",
                    errorCode(
                        client.callTool(
                            name = "sphinx_recent_messages",
                            arguments = mapOf("workspaceId" to "T-TEST", "limit" to 101),
                        ),
                    ),
                )
                assertEquals(
                    "MISSING_CONVERSATION_ID",
                    errorCode(
                        client.callTool(
                            name = "sphinx_conversation_history",
                            arguments = mapOf("workspaceId" to "T-TEST"),
                        ),
                    ),
                )
                assertEquals(
                    "MISSING_PERMALINK",
                    errorCode(
                        client.callTool(
                            name = "sphinx_message_by_permalink",
                            arguments = mapOf("workspaceId" to "T-TEST"),
                        ),
                    ),
                )
                assertEquals(
                    "MISSING_PERMALINK",
                    errorCode(
                        client.callTool(
                            name = "sphinx_thread_by_permalink",
                            arguments = mapOf("workspaceId" to "T-TEST"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_DESTINATION_KIND",
                    errorCode(
                        client.callTool(
                            name = "sphinx_resolve_destination",
                            arguments = mapOf("workspaceId" to "T-TEST", "destinationKind" to "UNKNOWN", "query" to "Alex"),
                        ),
                    ),
                )
                assertEquals(
                    "MISSING_QUERY",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_users",
                            arguments = mapOf("workspaceId" to "T-TEST"),
                        ),
                    ),
                )
                assertEquals(
                    "INVALID_LIMIT",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_users",
                            arguments = mapOf("workspaceId" to "T-TEST", "query" to "Alex", "limit" to 101),
                        ),
                    ),
                )
                assertEquals(
                    "PROVIDER_MISMATCH",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_users",
                            arguments = mapOf("providerId" to "teams", "workspaceId" to "T-TEST", "query" to "Alex"),
                        ),
                    ),
                )
                assertEquals(
                    "WORKSPACE_MISMATCH",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_users",
                            arguments = mapOf("workspaceId" to "T-OTHER", "query" to "Alex"),
                        ),
                    ),
                )

                // Exercise the real public MCP tool, not only tools/list or the internal resolver.
                // History explicitly labels operator-authored root messages and thread replies,
                // so the caller can select the newest own reply without guessing from display names.
                val historyResult = client.callTool(
                    name = "sphinx_conversation_history",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "conversationId" to "C1234567",
                        "conversationKind" to "PUBLIC_CHANNEL",
                        "refresh" to true,
                    ),
                )
                assertFalse(historyResult.isError == true)
                val operatorAuthorshipMessage = Json.parseToJsonElement(
                    assertIs<TextContent>(historyResult.content.single()).text,
                ).jsonObject.getValue("messages").jsonArray
                    .single { it.jsonObject.getValue("messageId").jsonPrimitive.content == "1794935736.924989" }
                    .jsonObject
                assertEquals(false, operatorAuthorshipMessage.getValue("operatorAuthored").jsonPrimitive.content.toBoolean())
                val ownReply = operatorAuthorshipMessage.getValue("threadContext").jsonObject
                    .getValue("replies").jsonArray
                    .single { it.jsonObject.getValue("messageId").jsonPrimitive.content == "1794935737.000002" }
                    .jsonObject
                assertEquals(true, ownReply.getValue("operatorAuthored").jsonPrimitive.content.toBoolean())

                val byDisplayName = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "aLeX", "limit" to 10),
                )
                assertFalse(byDisplayName.isError == true)
                val displayJson = Json.parseToJsonElement(
                    assertIs<TextContent>(byDisplayName.content.single()).text,
                ).jsonObject
                assertEquals("aLeX", displayJson.getValue("query").jsonPrimitive.content)
                assertEquals("T-TEST", displayJson.getValue("workspaceId").jsonPrimitive.content)
                val displayCandidates = displayJson.getValue("candidates").jsonArray.map { it.jsonObject }
                assertEquals(setOf("U1234567", "U-ALEX-2"), displayCandidates.map {
                    it.getValue("id").jsonPrimitive.content
                }.toSet(), "Ambiguous display names must return every candidate.")
                assertTrue(displayCandidates.all { it.getValue("kind").jsonPrimitive.content == "USER" })
                val displayMatches = displayJson.getValue("matches").jsonArray.map { it.jsonObject }
                assertEquals(setOf("U1234567", "U-ALEX-2"), displayMatches.map {
                    it.getValue("userId").jsonPrimitive.content
                }.toSet())
                assertTrue(displayMatches.all {
                    it.getValue("matchedFields").jsonArray.any { field ->
                        field.jsonPrimitive.content == "DISPLAY_NAME"
                    }
                })

                val byExactUserId = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "U1234567"),
                )
                val exactJson = Json.parseToJsonElement(
                    assertIs<TextContent>(byExactUserId.content.single()).text,
                ).jsonObject
                val exactMatch = exactJson.getValue("matches").jsonArray.single().jsonObject
                assertEquals("U1234567", exactMatch.getValue("userId").jsonPrimitive.content)
                assertEquals("EXACT_ID", exactMatch.getValue("matchType").jsonPrimitive.content)
                assertTrue(exactMatch.getValue("matchedFields").jsonArray.any {
                    it.jsonPrimitive.content == "USER_ID"
                })
                assertEquals(false.toString(), exactMatch.getValue("isBot").jsonPrimitive.content)
                assertEquals(false.toString(), exactMatch.getValue("isDeleted").jsonPrimitive.content)
                assertEquals(false.toString(), exactMatch.getValue("isRestricted").jsonPrimitive.content)

                val byRealName = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "Alex One"),
                )
                val realNameJson = Json.parseToJsonElement(
                    assertIs<TextContent>(byRealName.content.single()).text,
                ).jsonObject
                assertEquals(
                    "U1234567",
                    realNameJson.getValue("candidates").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content,
                )
                assertTrue(realNameJson.getValue("matches").jsonArray.single().jsonObject
                    .getValue("matchedFields").jsonArray.any { it.jsonPrimitive.content == "REAL_NAME" })

                val byUsername = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "alex.two"),
                )
                val usernameJson = Json.parseToJsonElement(
                    assertIs<TextContent>(byUsername.content.single()).text,
                ).jsonObject
                assertEquals(
                    "U-ALEX-2",
                    usernameJson.getValue("candidates").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content,
                )
                assertTrue(usernameJson.getValue("matches").jsonArray.single().jsonObject
                    .getValue("matchedFields").jsonArray.any { it.jsonPrimitive.content == "USERNAME" })

                val prefixSearch = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "Ale"),
                )
                val prefixJson = Json.parseToJsonElement(
                    assertIs<TextContent>(prefixSearch.content.single()).text,
                ).jsonObject
                assertTrue(prefixJson.getValue("matches").jsonArray.all {
                    it.jsonObject.getValue("matchType").jsonPrimitive.content == "PREFIX"
                })

                val substringSearch = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "lex"),
                )
                val substringJson = Json.parseToJsonElement(
                    assertIs<TextContent>(substringSearch.content.single()).text,
                ).jsonObject
                assertTrue(substringJson.getValue("matches").jsonArray.all {
                    it.jsonObject.getValue("matchType").jsonPrimitive.content == "SUBSTRING"
                })

                assertEquals(
                    "USER_SEARCH_NOT_CONFIGURED",
                    errorCode(
                        client.callTool(
                            name = "sphinx_search_users",
                            arguments = mapOf("workspaceId" to "T-TEST", "query" to "__no_such_sphinx_user__"),
                        ),
                    ),
                    "A missing live people-search selector profile must not be reported as a successful empty search.",
                )
                val noUsers = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "query" to "__no_such_sphinx_user__",
                        "refresh" to false,
                    ),
                )
                val noUsersJson = Json.parseToJsonElement(
                    assertIs<TextContent>(noUsers.content.single()).text,
                ).jsonObject
                assertTrue(noUsersJson.getValue("candidates").jsonArray.isEmpty())
                assertTrue(noUsersJson.getValue("matches").jsonArray.isEmpty())

                val groupDmAsUser = client.callTool(
                    name = "sphinx_search_users",
                    arguments = mapOf("workspaceId" to "T-TEST", "query" to "G1234567", "refresh" to false),
                )
                val groupDmAsUserJson = Json.parseToJsonElement(
                    assertIs<TextContent>(groupDmAsUser.content.single()).text,
                ).jsonObject
                assertTrue(groupDmAsUserJson.getValue("candidates").jsonArray.isEmpty())

                assertEquals(
                    "MISSING_MESSAGE_BODY",
                    errorCode(
                        client.callTool(
                            name = "sphinx_prepare_manual_send",
                            arguments = mapOf(
                                "workspaceId" to "T-TEST",
                                "destinationKind" to "USER",
                                "destinationId" to "U1234567",
                                "body" to " ",
                                "requestId" to "invalid-proposal",
                            ),
                        ),
                    ),
                )
                assertEquals(
                    "WORKSPACE_MISMATCH",
                    errorCode(
                        client.callTool(
                            name = "sphinx_navigate_threads_view",
                            arguments = mapOf("workspaceId" to "T-OTHER"),
                        ),
                    ),
                )

                val recent = client.callTool(
                    name = "sphinx_recent_messages",
                    arguments = mapOf("workspaceId" to "T-TEST", "limit" to 10),
                )
                assertFalse(recent.isError == true)
                val recentJson = Json.parseToJsonElement(assertIs<TextContent>(recent.content.single()).text).jsonObject
                assertEquals(3, recentJson.getValue("messages").jsonArray.size)
                assertNotNull(recentJson.getValue("freshness"))

                val history = client.callTool(
                    name = "sphinx_conversation_history",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "conversationId" to "C1234567",
                        "conversationKind" to "PUBLIC_CHANNEL",
                        "limit" to 10,
                        "includeThreadContext" to false,
                    ),
                )
                assertFalse(history.isError == true)
                val historyJson = Json.parseToJsonElement(assertIs<TextContent>(history.content.single()).text).jsonObject
                assertEquals(1, historyJson.getValue("messages").jsonArray.size)
                val historyMessage = historyJson.getValue("messages").jsonArray.single().jsonObject
                assertEquals(
                    2,
                    historyMessage.getValue("threadContext").jsonObject.getValue("replies").jsonArray.size,
                )
                assertEquals(
                    "UNKNOWN",
                    historyMessage.getValue("threadContext").jsonObject.getValue("completeness").jsonPrimitive.content,
                )
                assertEquals(
                    JsonNull,
                    historyMessage.getValue("threadContext").jsonObject.getValue("nextCursor"),
                )
                assertEquals(JsonNull, historyMessage.getValue("mutationStateAvailable"))

                val dmHistory = client.callTool(
                    name = "sphinx_conversation_history",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "conversationId" to "D1234567",
                        "conversationKind" to "DIRECT_MESSAGE",
                        "limit" to 10,
                    ),
                )
                assertFalse(dmHistory.isError == true)
                val dmHistoryJson = Json.parseToJsonElement(
                    assertIs<TextContent>(dmHistory.content.single()).text,
                ).jsonObject
                val dmMessages = dmHistoryJson.getValue("messages").jsonArray
                assertEquals(1, dmMessages.size)
                assertEquals(
                    "200.1",
                    dmMessages.single().jsonObject.getValue("messageId").jsonPrimitive.content,
                )
                assertEquals(
                    "Message 200.1",
                    dmMessages.single().jsonObject.getValue("body").jsonPrimitive.content,
                )
                assertEquals(
                    "TARGETED_UI_TRAVERSAL",
                    dmHistoryJson.getValue("historyCoverage").jsonPrimitive.content,
                )
                assertEquals(false, dmHistoryJson.getValue("searchExhaustive").jsonPrimitive.content.toBoolean())
                assertEquals(true, dmHistoryJson.getValue("olderSlackHistoryLoaded").jsonPrimitive.content.toBoolean())
                assertEquals(true, dmHistoryJson.getValue("reachedConversationStart").jsonPrimitive.content.toBoolean())
                assertEquals(
                    "REACHED_CONVERSATION_START",
                    dmHistoryJson.getValue("historyTraversal").jsonPrimitive.content,
                )
                assertEquals(3, dmHistoryJson.getValue("historyScrollIterations").jsonPrimitive.content.toInt())
                assertEquals(
                    "NO_EXHAUSTIVE_ABSENCE_CLAIM",
                    dmHistoryJson.getValue("absenceConclusion").jsonPrimitive.content,
                )

                val permalinkRead = client.callTool(
                    name = "sphinx_message_by_permalink",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "permalink" to "https://sphinx-lab.slack.com/archives/C1234567/p1794935736924989",
                    ),
                )
                assertFalse(permalinkRead.isError == true)
                val permalinkJson = Json.parseToJsonElement(
                    assertIs<TextContent>(permalinkRead.content.single()).text,
                ).jsonObject
                assertEquals("1794935736.924989", permalinkJson.getValue("messageId").jsonPrimitive.content)
                assertEquals("Message 1794935736.924989", permalinkJson.getValue("body").jsonPrimitive.content)
                assertEquals("UNKNOWN", permalinkJson.getValue("conversationReadState").jsonPrimitive.content)
                val permalinkThreadContext = permalinkJson.getValue("threadContext").jsonObject
                assertEquals(
                    "UNKNOWN",
                    permalinkThreadContext.getValue("completeness").jsonPrimitive.content,
                )
                assertEquals(JsonNull, permalinkThreadContext.getValue("nextCursor"))
                val replyContext = permalinkThreadContext.getValue("replies").jsonArray
                assertEquals(2, replyContext.size)
                assertEquals(
                    listOf(
                        "First reply available from permalink lookup",
                        "Second reply available from permalink lookup",
                    ),
                    replyContext.map { it.jsonObject.getValue("body").jsonPrimitive.content },
                )

                val threadByPermalink = client.callTool(
                    name = "sphinx_thread_by_permalink",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "permalink" to "https://sphinx-lab.slack.com/archives/C1234567/p1794935737000001" +
                            "?thread_ts=1794935736.924989&cid=C1234567",
                    ),
                )
                assertFalse(threadByPermalink.isError == true)
                val threadByPermalinkJson = Json.parseToJsonElement(
                    assertIs<TextContent>(threadByPermalink.content.single()).text,
                ).jsonObject
                val rootMessage = threadByPermalinkJson.getValue("rootMessage").jsonObject
                assertEquals("1794935736.924989", rootMessage.getValue("messageId").jsonPrimitive.content)
                val requested = threadByPermalinkJson.getValue("requestedMessage").jsonObject
                assertEquals("1794935737.000001", requested.getValue("id").jsonPrimitive.content)
                assertEquals(false, requested.getValue("isRoot").jsonPrimitive.content.toBoolean())
                assertEquals(
                    "UNKNOWN",
                    rootMessage.getValue("threadContext").jsonObject
                        .getValue("completeness").jsonPrimitive.content,
                )
                assertEquals(
                    2,
                    rootMessage.getValue("threadContext").jsonObject.getValue("replies").jsonArray.size,
                )
                assertEquals(
                    false,
                    threadByPermalinkJson.getValue("freshness").jsonObject
                        .getValue("stale").jsonPrimitive.content.toBoolean(),
                )

                val invalidWorkspacePermalink = client.callTool(
                    name = "sphinx_message_by_permalink",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "permalink" to "https://another-workspace.slack.com/archives/C1234567/p1794935736924989",
                    ),
                )
                assertTrue(invalidWorkspacePermalink.isError == true)
                assertEquals(
                    "INVALID_OR_UNSUPPORTED_PERMALINK",
                    Json.parseToJsonElement(
                        assertIs<TextContent>(invalidWorkspacePermalink.content.single()).text,
                    ).jsonObject.getValue("error").jsonPrimitive.content,
                )

                val missingMessagePermalink = client.callTool(
                    name = "sphinx_message_by_permalink",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "permalink" to "https://sphinx-lab.slack.com/archives/C1234567/p1794935736924999",
                    ),
                )
                assertTrue(missingMessagePermalink.isError == true)
                assertEquals(
                    "MESSAGE_NOT_FOUND",
                    Json.parseToJsonElement(
                        assertIs<TextContent>(missingMessagePermalink.content.single()).text,
                    ).jsonObject.getValue("error").jsonPrimitive.content,
                )

                val resolution = client.callTool(
                    name = "sphinx_resolve_destination",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "query" to "Alex",
                    ),
                )
                assertFalse(resolution.isError == true)
                val resolutionJson = Json.parseToJsonElement(assertIs<TextContent>(resolution.content.single()).text).jsonObject
                assertEquals(2, resolutionJson.getValue("candidates").jsonArray.size)

                val prepare = client.callTool(
                    name = "sphinx_prepare_manual_send",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U1234567",
                        "body" to "Exact message body — do not rewrite.",
                        "requestId" to "manual-send-request-1",
                    ),
                )
                assertFalse(prepare.isError == true)
                val prepareJson = Json.parseToJsonElement(
                    assertIs<TextContent>(prepare.content.single()).text,
                ).jsonObject
                assertEquals("PENDING_REVIEW", prepareJson.getValue("status").jsonPrimitive.content)
                assertEquals(
                    "slack://T-TEST/user/U1234567",
                    prepareJson.getValue("canonicalDestination").jsonPrimitive.content,
                )
                assertEquals(
                    "Exact message body — do not rewrite.",
                    prepareJson.getValue("body").jsonPrimitive.content,
                )
                assertFalse("confirmationId" in prepareJson, "MCP must not receive the UI-only confirmation token")
                assertEquals(1, manualSendService.pendingProposals().size)

                val prepareRetry = client.callTool(
                    name = "sphinx_prepare_manual_send",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U1234567",
                        "body" to "Exact message body — do not rewrite.",
                        "requestId" to "manual-send-request-1",
                    ),
                )
                assertFalse(prepareRetry.isError == true)
                assertEquals(1, manualSendService.pendingProposals().size)

                val navigation = client.callTool(
                    name = "sphinx_navigate_threads_view",
                    arguments = mapOf("workspaceId" to "T-TEST"),
                )
                assertFalse(navigation.isError == true)
                val navigationJson = Json.parseToJsonElement(
                    assertIs<TextContent>(navigation.content.single()).text,
                ).jsonObject
                assertEquals("ALREADY_OPEN", navigationJson.getValue("status").jsonPrimitive.content)

                navigationStatus = SlackThreadsNavigationStatus.BLOCKED_BY_READ_POLICY
                val blockedNavigation = client.callTool(
                    name = "sphinx_navigate_threads_view",
                    arguments = mapOf("workspaceId" to "T-TEST"),
                )
                assertFalse(blockedNavigation.isError == true)
                val blockedNavigationJson = Json.parseToJsonElement(
                    assertIs<TextContent>(blockedNavigation.content.single()).text,
                ).jsonObject
                assertEquals(
                    "BLOCKED_BY_READ_POLICY",
                    blockedNavigationJson.getValue("status").jsonPrimitive.content,
                )

                val threads = client.callTool(
                    name = "sphinx_threads_view",
                    arguments = mapOf("workspaceId" to "T-TEST"),
                )
                assertFalse(threads.isError == true)
                val threadsJson = Json.parseToJsonElement(assertIs<TextContent>(threads.content.single()).text).jsonObject
                assertEquals("UNKNOWN", threadsJson.getValue("navigationUnreadState").jsonPrimitive.content)
                val threadEntry = threadsJson.getValue("entries").jsonArray.single().jsonObject
                assertEquals("C-THREAD", threadEntry.getValue("conversationId").jsonPrimitive.content)
                assertEquals("UNREAD", threadEntry.getValue("unreadState").jsonPrimitive.content)
                assertEquals("latest reply", threadEntry.getValue("latestReply").jsonObject.getValue("text").jsonPrimitive.content)

                val unreadConversations = client.callTool(
                    name = "sphinx_unread_conversations",
                    arguments = mapOf("workspaceId" to "T-TEST"),
                )
                assertTrue(unreadConversations.isError == true)
                val unreadConversationsJson = Json.parseToJsonElement(
                    assertIs<TextContent>(unreadConversations.content.single()).text,
                ).jsonObject
                assertEquals("UNSUPPORTED_CAPABILITY", unreadConversationsJson.getValue("error").jsonPrimitive.content)

                val unread = client.callTool(
                    name = "sphinx_recent_messages",
                    arguments = mapOf("workspaceId" to "T-TEST", "unreadOnly" to true),
                )
                assertTrue(unread.isError == true)
                val unreadJson = Json.parseToJsonElement(assertIs<TextContent>(unread.content.single()).text).jsonObject
                assertEquals("UNSUPPORTED_CAPABILITY", unreadJson.getValue("error").jsonPrimitive.content)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
            auditStore.close()
            userDirectoryStore.close()
            Files.deleteIfExists(auditDirectory.resolve("outbound-audit.db"))
            Files.deleteIfExists(auditDirectory.resolve("slack-users.db"))
            Files.deleteIfExists(auditDirectory)
        }
    }


    @Test
    fun `reaction MCP tool executes allowlisted targets directly and rechecks allowlist at click boundary`() = runBlocking {
        val directory = Files.createTempDirectory("sphinx-mcp-reactions")
        val auditRecords = mutableListOf<OutboundAuditRecord>()
        val denialNotifications = mutableListOf<OutboundAuditRecord>()
        var providerInvocations = 0
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(listOf("slack://T-TEST/channel/C-TEST")),
        )
        val auditRecorder = OutboundAuditRecorder { record -> auditRecords += record }
        val denialNotifier = OutboundDenialNotifier { record -> denialNotifications += record }
        val reader = FakeReader(
            snapshots = emptyList(),
            explicitReadStateSupported = true,
            supportsEmojiReactions = true,
            reactionHandler = { command, authorize ->
                if (command.action == dev.mariusz.sphinx.domain.EmojiReactionAction.REMOVE) {
                    // Simulate a policy change after MCP preflight but before the provider click.
                    policy.reload(OutboundAllowlistConfig.missing())
                }
                val denial = authorize()
                if (denial != null) {
                    ConnectorResult.Failure(denial)
                } else {
                    providerInvocations += 1
                    ConnectorResult.Success(
                        EmojiReactionResult(
                            message = command.message,
                            emoji = command.emoji,
                            action = command.action,
                            changed = true,
                            postActionState = if (command.action == dev.mariusz.sphinx.domain.EmojiReactionAction.ADD) {
                                "added"
                            } else {
                                "removed"
                            },
                        ),
                    )
                }
            },
        )
        val connector = SlackMessagingConnector(
            source = reader,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            outboundPolicy = policy,
            outboundAuditRecorder = auditRecorder,
            outboundDenialNotifier = denialNotifier,
        )
        val proposalService = EmojiReactionProposalService(
            store = SqliteEmojiReactionProposalStore(directory.resolve("emoji-reactions.db")),
            policy = policy,
            auditRecorder = auditRecorder,
            denialNotifier = denialNotifier,
            connector = connector,
            clock = Clock.systemUTC(),
        )
        val module = SlackMcpProviderModule(
            connectorProvider = { connector },
            emojiReactionProposalServiceProvider = { proposalService },
        )
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals("READY", diagnostics.providers.single().state.name)
            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
            )
            try {
                val tools = client.listTools().tools
                val reactionTool = tools.single { it.name == "sphinx_modify_emoji_reaction" }
                assertEquals(false, reactionTool.annotations?.readOnlyHint)
                assertEquals(true, reactionTool.annotations?.destructiveHint)
                assertEquals(true, reactionTool.annotations?.idempotentHint)
                assertEquals(true, reactionTool.annotations?.openWorldHint)
                // The MCP SDK may omit descriptions from listTools metadata. Verify the
                // actual allowlisted operation below instead of coupling behavior to prose.
                assertFalse(tools.any { it.name == "sphinx_confirm_emoji_reaction" })
                val reactionMessageSchema = reactionTool.inputSchema.properties?.get("message")?.jsonObject
                assertTrue(
                    reactionMessageSchema?.get("properties")?.jsonObject?.containsKey("thread") == true,
                    "Reaction MCP schema must expose exact thread-root identity for reply targets",
                )

                val arguments = mapOf(
                    "workspaceId" to "T-TEST",
                    "message" to mapOf(
                        "conversation" to mapOf(
                            "workspace" to mapOf(
                                "provider" to mapOf("id" to "slack"),
                                "id" to "T-TEST",
                            ),
                            "id" to "C-TEST",
                            "kind" to "PUBLIC_CHANNEL",
                        ),
                        "id" to "1794935736.924989",
                        "thread" to mapOf(
                            "rootMessageId" to "1794935682.674949",
                            "conversationId" to "C-TEST",
                        ),
                    ),
                    "emoji" to "thumbsup",
                    "action" to "ADD",
                    "requestId" to "reaction-mcp-request-1",
                )
                val mismatchedWorkspace = arguments + (
                    "message" to mapOf(
                        "conversation" to mapOf(
                            "workspace" to mapOf(
                                "provider" to mapOf("id" to "slack"),
                                "id" to "T-OTHER",
                            ),
                            "id" to "C-TEST",
                            "kind" to "PUBLIC_CHANNEL",
                        ),
                        "id" to "1794935736.924989",
                    )
                )
                val rejectedWorkspace = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = mismatchedWorkspace,
                )
                assertTrue(rejectedWorkspace.isError == true)
                val workspaceError = Json.parseToJsonElement(
                    assertIs<TextContent>(rejectedWorkspace.content.single()).text,
                ).jsonObject
                assertEquals("MESSAGE_WORKSPACE_MISMATCH", workspaceError.getValue("error").jsonPrimitive.content)
                assertEquals(0, providerInvocations)
                assertTrue(auditRecords.isEmpty(), "Mismatched nested MessageReference identity must fail before proposal audit")
                assertTrue(proposalService.proposalsForOperator().isEmpty())

                val executed = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = arguments,
                )
                assertFalse(executed.isError == true)
                val executedJson = Json.parseToJsonElement(
                    assertIs<TextContent>(executed.content.single()).text,
                ).jsonObject
                assertEquals("CONSUMED", executedJson.getValue("status").jsonPrimitive.content)
                assertEquals("T-TEST", executedJson.getValue("workspaceId").jsonPrimitive.content)
                assertEquals("C-TEST", executedJson.getValue("conversationId").jsonPrimitive.content)
                assertEquals("1794935736.924989", executedJson.getValue("messageId").jsonPrimitive.content)
                assertEquals("1794935682.674949", executedJson.getValue("threadRootMessageId").jsonPrimitive.content)
                assertEquals(false, executedJson.getValue("requiresDesktopConfirmation").jsonPrimitive.content.toBoolean())
                assertEquals(true, executedJson.getValue("providerMutationPerformed").jsonPrimitive.content.toBoolean())
                assertEquals(true, executedJson.getValue("changed").jsonPrimitive.content.toBoolean())
                assertTrue(auditRecords.any { it.outcome == OutboundOutcome.ALLOWED && it.operationType == OutboundOperationType.EMOJI_REACTION_ADD })
                assertEquals(1, providerInvocations)
                assertTrue(proposalService.proposalsForOperator().isEmpty(), "Allowlisted reaction must not enter the Desktop review queue")
                val auditsAfterFirstExecution = auditRecords.size

                val replay = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = arguments,
                )
                assertFalse(replay.isError == true)
                assertEquals(auditsAfterFirstExecution, auditRecords.size, "An identical requestId replay must not create new audit records")
                assertTrue(proposalService.proposalsForOperator().isEmpty())
                assertEquals(1, providerInvocations)

                val conflict = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = arguments + (
                        "message" to mapOf(
                            "conversation" to mapOf(
                                "workspace" to mapOf("provider" to mapOf("id" to "slack"), "id" to "T-TEST"),
                                "id" to "C-TEST",
                                "kind" to "PUBLIC_CHANNEL",
                            ),
                            "id" to "1794935736.924989",
                            "thread" to mapOf(
                                "rootMessageId" to "1794935682.674950",
                                "conversationId" to "C-TEST",
                            ),
                        )
                    ),
                )
                assertTrue(conflict.isError == true)
                val conflictJson = Json.parseToJsonElement(
                    assertIs<TextContent>(conflict.content.single()).text,
                ).jsonObject
                assertEquals("REQUEST_ID_CONFLICT", conflictJson.getValue("error").jsonPrimitive.content)
                assertEquals(auditsAfterFirstExecution, auditRecords.size)
                assertEquals(1, providerInvocations)

                // A later MCP replay returns the stored terminal result and cannot click again.
                val terminalReplay = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = arguments,
                )
                assertFalse(terminalReplay.isError == true)
                val terminalJson = Json.parseToJsonElement(
                    assertIs<TextContent>(terminalReplay.content.single()).text,
                ).jsonObject
                assertEquals("CONSUMED", terminalJson.getValue("status").jsonPrimitive.content)
                assertEquals(true, terminalJson.getValue("changed").jsonPrimitive.content.toBoolean())
                assertEquals("added", terminalJson.getValue("postActionState").jsonPrimitive.content)
                val resultObject = terminalJson.getValue("result").jsonObject
                assertEquals("thumbsup", resultObject.getValue("emoji").jsonPrimitive.content)
                assertEquals("ADD", resultObject.getValue("action").jsonPrimitive.content)
                assertEquals(true, resultObject.getValue("changed").jsonPrimitive.content.toBoolean())
                assertEquals("added", resultObject.getValue("postActionState").jsonPrimitive.content)
                val resultMessage = resultObject.getValue("message").jsonObject
                assertEquals("1794935736.924989", resultMessage.getValue("id").jsonPrimitive.content)
                assertEquals("1794935682.674949", resultMessage.getValue("threadRootMessageId").jsonPrimitive.content)
                val resultConversation = resultMessage.getValue("conversation").jsonObject
                assertEquals("C-TEST", resultConversation.getValue("id").jsonPrimitive.content)
                assertEquals("PUBLIC_CHANNEL", resultConversation.getValue("kind").jsonPrimitive.content)
                val resultWorkspace = resultConversation.getValue("workspace").jsonObject
                assertEquals("T-TEST", resultWorkspace.getValue("id").jsonPrimitive.content)
                assertEquals("Sphinx Test", resultWorkspace.getValue("displayName").jsonPrimitive.content)
                assertEquals("slack", resultWorkspace.getValue("provider").jsonObject.getValue("id").jsonPrimitive.content)
                assertEquals("Slack", resultWorkspace.getValue("provider").jsonObject.getValue("displayName").jsonPrimitive.content)
                assertEquals(JsonNull, resultConversation.getValue("displayName"))
                assertEquals(JsonNull, resultConversation.getValue("permalink"))
                assertEquals(true, terminalJson.getValue("providerMutationPerformed").jsonPrimitive.content.toBoolean())
                assertEquals(false, terminalJson.getValue("requiresDesktopConfirmation").jsonPrimitive.content.toBoolean())
                assertEquals(1, providerInvocations, "Terminal MCP replay must return the saved result without invoking the provider again")

                // The second request starts while allowlisted. The fake provider reloads the
                // policy immediately before the final authorization callback; that boundary must deny it.
                val deniedArguments = arguments + mapOf(
                    "requestId" to "reaction-mcp-denied-request",
                    "message" to mapOf(
                        "conversation" to mapOf(
                            "workspace" to mapOf("provider" to mapOf("id" to "slack"), "id" to "T-TEST"),
                            "id" to "C-TEST",
                            "kind" to "PUBLIC_CHANNEL",
                        ),
                        "id" to "1794935736.924991",
                    ),
                    "action" to "REMOVE",
                )
                val deniedResult = client.callTool(
                    name = "sphinx_modify_emoji_reaction",
                    arguments = deniedArguments,
                )
                assertTrue(deniedResult.isError == true)
                val deniedJson = Json.parseToJsonElement(
                    assertIs<TextContent>(deniedResult.content.single()).text,
                ).jsonObject
                assertEquals("OUTBOUND_DENIED", deniedJson.getValue("error").jsonPrimitive.content)
                assertEquals(1, providerInvocations, "A policy reload immediately before the provider click must block the mutation")
                assertTrue(auditRecords.any {
                    it.outcome == OutboundOutcome.DENIED &&
                        it.operationType == OutboundOperationType.EMOJI_REACTION_REMOVE
                })
                assertEquals(1, denialNotifications.size)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
            proposalService.close()
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `allowlisted Slack sends bypass Desktop review and unmatched destinations create proposals`() = runBlocking {
        val source = FakeReader(
            snapshots = listOf(
                message(
                    id = "300.1",
                    sender = "U1234567",
                    senderName = "Alex One",
                    kind = ConversationKind.DIRECT_MESSAGE,
                    conversation = "D1234567",
                ),
                message(
                    id = "300.2",
                    sender = "U-ALEX-2",
                    senderName = "Alex Two",
                    kind = ConversationKind.DIRECT_MESSAGE,
                    conversation = "D-ALEX-2",
                ),
            ),
            supportsManualSend = true,
            messageSendHandler = { command -> ConnectorResult.Success(sentMessage(command)) },
        )
        val auditRecords = mutableListOf<OutboundAuditRecord>()
        val policy = OutboundAuthorizationPolicy(
            OutboundAllowlistConfig(rules = listOf(
                "^slack://T-TEST/user/U1234567$",
                "^slack://T-TEST/user/UCOLD123$",
            )),
        )
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = true,
            outboundPolicy = policy,
            outboundAuditRecorder = OutboundAuditRecorder { auditRecords += it },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )
        val manualSendService = ManualSendConfirmationService(
            sender = connector,
            operatorApprovedSender = connector::sendAfterOperatorApproval,
        )
        val module = SlackMcpProviderModule(
            connectorProvider = { connector },
            manualSendConfirmationServiceProvider = { manualSendService },
        )
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            val client = httpClient.mcpStreamableHttp(url = requireNotNull(diagnostics.endpointUrl))
            try {
                val tools = client.listTools().tools
                assertTrue(tools.any { it.name == "sphinx_send_message" })
                assertTrue(tools.any { it.name == "sphinx_prepare_manual_send" })
                assertTrue(tools.any { it.name == "sphinx.send_message" })
                // Reproduce clients that emit the server.tool name instead of the
                // flattened server_tool alias. This must reach the real public MCP handler.
                val allowedPrepare = client.callTool(
                    name = "sphinx_prepare_manual_send",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U1234567",
                        "body" to "Allowed without review",
                        "requestId" to "allowlisted-direct-send",
                    ),
                )
                assertTrue(allowedPrepare.isError == true)
                val allowedPrepareJson = Json.parseToJsonElement(
                    assertIs<TextContent>(allowedPrepare.content.single()).text,
                ).jsonObject
                assertEquals(
                    "DESTINATION_ALREADY_ALLOWLISTED",
                    allowedPrepareJson.getValue("error").jsonPrimitive.content,
                )
                assertTrue(source.sentCommands.isEmpty(), "Preparation must never send the message")
                assertTrue(manualSendService.pendingProposals().isEmpty(), "An allowlisted destination must not create a proposal")

                val sent = client.callTool(
                    name = "sphinx.send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U1234567",
                        "recipientQuery" to "mmawsff02",
                        "body" to "Allowed without review",
                        "requestId" to "allowlisted-direct-send",
                    ),
                )
                assertFalse(sent.isError == true)
                val sentJson = Json.parseToJsonElement(assertIs<TextContent>(sent.content.single()).text).jsonObject
                assertEquals("SENT", sentJson.getValue("status").jsonPrimitive.content)
                assertEquals(1, source.sentCommands.size)
                assertEquals(
                    "mmawsff02",
                    (source.sentCommands.single().destination as MessagingDestination.User).displayName,
                )
                assertTrue(manualSendService.pendingProposals().isEmpty())

                // The exact canonical USER ID is absent from both observed messages and
                // the local directory. A recipientQuery lets Sphinx discover the person
                // itself instead of failing DESTINATION_NOT_FOUND before the UI sender.
                val coldDirectorySend = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "UCOLD123",
                        "recipientQuery" to "mmawsff02",
                        "body" to "Send after autonomous People discovery",
                        "requestId" to "allowlisted-cold-user-send",
                    ),
                )
                assertFalse(coldDirectorySend.isError == true)
                val coldDirectoryJson = Json.parseToJsonElement(
                    assertIs<TextContent>(coldDirectorySend.content.single()).text,
                ).jsonObject
                assertEquals("SENT", coldDirectoryJson.getValue("status").jsonPrimitive.content)
                assertEquals(2, source.sentCommands.size)
                val coldDestination = source.sentCommands.last().destination as MessagingDestination.User
                assertEquals("UCOLD123", coldDestination.userId.value)
                assertEquals("mmawsff02", coldDestination.displayName)
                assertTrue(manualSendService.pendingProposals().isEmpty())
                assertEquals(
                    listOf(OutboundOutcome.ALLOWED, OutboundOutcome.SENT, OutboundOutcome.ALLOWED, OutboundOutcome.SENT),
                    auditRecords.map { it.outcome },
                )

                val unmatched = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U-ALEX-2",
                        "body" to "This needs operator review",
                        "requestId" to "unmatched-approval-send",
                    ),
                )
                assertFalse(unmatched.isError == true)
                val unmatchedJson = Json.parseToJsonElement(
                    assertIs<TextContent>(unmatched.content.single()).text,
                ).jsonObject
                assertEquals("PENDING_REVIEW", unmatchedJson.getValue("status").jsonPrimitive.content)
                assertEquals(2, source.sentCommands.size, "Unmatched destination must not invoke Slack before Desktop confirmation")
                assertEquals(1, manualSendService.pendingProposals().size)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `reports explicit unread conversations and filters unread messages through MCP`() = runBlocking {
        val unreadMessageId = "1794935736.924989"
        val reader = FakeReader(
            snapshots = listOf(
                message(
                    id = unreadMessageId,
                    conversation = "C-TEST",
                ).copy(conversationReadState = SlackConversationReadState.UNREAD),
            ),
            conversationStates = listOf(
                SlackConversationReadStateSnapshot(
                    conversationId = "C-TEST",
                    conversationName = "#general",
                    conversationKind = ConversationKind.PUBLIC_CHANNEL,
                    readState = SlackConversationReadState.UNREAD,
                ),
                SlackConversationReadStateSnapshot(
                    conversationId = "D-UNKNOWN",
                    conversationName = "Alex",
                    conversationKind = ConversationKind.DIRECT_MESSAGE,
                    readState = SlackConversationReadState.UNKNOWN,
                ),
            ),
            explicitReadStateSupported = true,
        )
        val connector = SlackMessagingConnector(
            source = reader,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            outboundAuditRecorder = OutboundAuditRecorder { },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )
        val module = SlackMcpProviderModule(connectorProvider = { connector })
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            assertEquals("READY", diagnostics.providers.single().state.name)
            val client = httpClient.mcpStreamableHttp(
                url = requireNotNull(diagnostics.endpointUrl),
            )
            try {
                val tools = client.listTools().tools
                assertTrue(tools.any { it.name == "sphinx_unread_conversations" })
                assertTrue(tools.any { it.name == "sphinx_message_by_permalink" })
                assertTrue(tools.any { it.name == "sphinx_send_message" })
                assertTrue(tools.any { it.name == "sphinx_modify_emoji_reaction" })

                val unreadConversations = client.callTool(
                    name = "sphinx_unread_conversations",
                    arguments = mapOf("workspaceId" to "T-TEST"),
                )
                assertFalse(unreadConversations.isError == true)
                val unreadJson = Json.parseToJsonElement(
                    assertIs<TextContent>(unreadConversations.content.single()).text,
                ).jsonObject
                val unreadRows = unreadJson.getValue("unreadConversations").jsonArray
                assertEquals(1, unreadRows.size)
                assertEquals("C-TEST", unreadRows.single().jsonObject.getValue("conversationId").jsonPrimitive.content)
                assertEquals("UNREAD", unreadRows.single().jsonObject.getValue("readState").jsonPrimitive.content)
                assertEquals(1, unreadJson.getValue("unknownConversationCount").jsonPrimitive.content.toInt())
                assertEquals(false, unreadJson.getValue("openedAnyConversation").jsonPrimitive.content.toBoolean())
                assertEquals(false, unreadJson.getValue("cursorPersisted").jsonPrimitive.content.toBoolean())

                val unreadMessages = client.callTool(
                    name = "sphinx_recent_messages",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "unreadOnly" to true,
                        "refresh" to true,
                    ),
                )
                assertFalse(unreadMessages.isError == true)
                val unreadMessagesJson = Json.parseToJsonElement(
                    assertIs<TextContent>(unreadMessages.content.single()).text,
                ).jsonObject
                val rows = unreadMessagesJson.getValue("messages").jsonArray
                assertEquals(1, rows.size)
                val row = rows.single().jsonObject
                assertEquals(unreadMessageId, row.getValue("messageId").jsonPrimitive.content)
                assertEquals("UNREAD", row.getValue("conversationReadState").jsonPrimitive.content)
            } finally {
                (client.transport as StreamableHttpClientTransport).terminateSession()
                client.close()
            }
        } finally {
            httpClient.close()
            host.close()
        }
    }

    @Test
    fun `provider remains degraded when Slack connector is not configured`() = runBlocking {
        val module = SlackMcpProviderModule(connectorProvider = { null })
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        registry.start()
        assertEquals("FAILED", registry.diagnostics().single().state.name)
        assertEquals(setOf("sphinx_providers_health"), registry.create().tools.keys)
        registry.stop()
    }

    @Test
    fun `thread send passes an exact ThreadReference without refreshing Slack destinations`() = runBlocking {
        val auditRecords = mutableListOf<OutboundAuditRecord>()
        val reader = FakeReader(
            snapshots = emptyList(),
            supportsThreadSend = true,
            messageSendHandler = { command ->
                ConnectorResult.Success(sentMessage(command))
            },
        )
        val connector = SlackMessagingConnector(
            source = reader,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            sendMessagesEnabled = true,
            outboundPolicy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(
                    rules = listOf(
                        "^slack://T-TEST/channel/C1234567$",
                        "^slack://T-TEST/user/U1234567$",
                        "^slack://T-TEST/user/W1234567$",
                        "^slack://T-TEST/group/G1234567$",
                    ),
                ),
            ),
            outboundAuditRecorder = OutboundAuditRecorder { auditRecords += it },
            outboundDenialNotifier = OutboundDenialNotifier { },
        )
        val manualSendService = ManualSendConfirmationService(sender = connector)
        val module = SlackMcpProviderModule(
            connectorProvider = { connector },
            manualSendConfirmationServiceProvider = { manualSendService },
        )
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(module))
        val host = LocalMcpHost(
            config = McpHostConfig(port = 0),
            providerLifecycle = registry,
            serverFactory = registry::create,
        )
        val httpClient = HttpClient(CIO)

        try {
            val diagnostics = host.start()
            val client = httpClient.mcpStreamableHttp(url = requireNotNull(diagnostics.endpointUrl))
            try {
                val tool = client.listTools().tools.single { it.name == "sphinx_send_message" }
                assertEquals(
                    setOf(
                        "providerId", "workspaceId", "destinationKind", "destinationId", "recipientQuery",
                        "body", "requestId", "threadRootTimestamp", "threadConversationKind", "threadConversationId",
                    ),
                    tool.inputSchema.properties?.keys.orEmpty(),
                )

                val incomplete = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "CHANNEL",
                        "destinationId" to "C1234567",
                        "body" to "Exact thread reply",
                        "requestId" to "thread-reply-invalid",
                        "threadRootTimestamp" to "1794935682.674949",
                    ),
                )
                assertTrue(incomplete.isError == true)
                assertEquals(
                    "INVALID_THREAD_TARGET",
                    Json.parseToJsonElement(assertIs<TextContent>(incomplete.content.single()).text)
                        .jsonObject.getValue("error").jsonPrimitive.content,
                )
                assertEquals(0, reader.snapshotReadCount)
                assertTrue(reader.sentCommands.isEmpty())

                val sent = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "CHANNEL",
                        "destinationId" to "C1234567",
                        "body" to "Exact thread reply",
                        "requestId" to "thread-reply-request-1",
                        "threadRootTimestamp" to "1794935682.674949",
                        "threadConversationId" to "C1234567",
                        "threadConversationKind" to "PUBLIC_CHANNEL",
                    ),
                )
                assertFalse(sent.isError == true)
                val sentJson = Json.parseToJsonElement(
                    assertIs<TextContent>(sent.content.single()).text,
                ).jsonObject
                assertEquals("SENT", sentJson.getValue("status").jsonPrimitive.content)
                val command = reader.sentCommands.single()
                assertEquals("C1234567", (command.destination as dev.mariusz.sphinx.domain.MessagingDestination.Channel).conversationId.value)
                assertEquals("1794935682.674949", command.thread?.rootMessage?.id?.value)
                assertEquals("C1234567", command.thread?.rootMessage?.conversation?.id?.value)
                assertEquals(0, reader.snapshotReadCount, "Thread sends must not refresh/navigate the active Slack workspace.")
                assertEquals(2, auditRecords.size)
                assertTrue(auditRecords.all { it.threadRootMessageId == "1794935682.674949" })
                assertEquals(OutboundOutcome.ALLOWED, auditRecords.first().outcome)
                assertEquals(OutboundOutcome.SENT, auditRecords.last().outcome)

                val dmReply = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "U1234567",
                        "body" to "Reply in the exact 1:1 DM thread",
                        "requestId" to "thread-reply-dm-request-1",
                        "threadRootTimestamp" to "1794935682.674949",
                        "threadConversationId" to "D1234567",
                        "threadConversationKind" to "DIRECT_MESSAGE",
                    ),
                )
                assertFalse(dmReply.isError == true)
                val dmCommand = reader.sentCommands.last()
                assertEquals(
                    "U1234567",
                    (dmCommand.destination as dev.mariusz.sphinx.domain.MessagingDestination.User).userId.value,
                )
                assertEquals("D1234567", dmCommand.thread?.rootMessage?.conversation?.id?.value)
                assertEquals(ConversationKind.DIRECT_MESSAGE, dmCommand.thread?.rootMessage?.conversation?.kind)

                val enterpriseGridDmReply = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "USER",
                        "destinationId" to "W1234567",
                        "body" to "Reply in an Enterprise Grid 1:1 DM thread",
                        "requestId" to "thread-reply-enterprise-grid-dm-request-1",
                        "threadRootTimestamp" to "1794935682.674949",
                        "threadConversationId" to "D2345678",
                        "threadConversationKind" to "DIRECT_MESSAGE",
                    ),
                )
                assertFalse(enterpriseGridDmReply.isError == true)
                val enterpriseGridDmCommand = reader.sentCommands.last()
                assertEquals(
                    "W1234567",
                    (enterpriseGridDmCommand.destination as dev.mariusz.sphinx.domain.MessagingDestination.User)
                        .userId.value,
                )
                assertEquals("D2345678", enterpriseGridDmCommand.thread?.rootMessage?.conversation?.id?.value)

                val groupReply = client.callTool(
                    name = "sphinx_send_message",
                    arguments = mapOf(
                        "workspaceId" to "T-TEST",
                        "destinationKind" to "GROUP_DIRECT_MESSAGE",
                        "destinationId" to "G1234567",
                        "body" to "Reply in the exact group DM thread",
                        "requestId" to "thread-reply-group-request-1",
                        "threadRootTimestamp" to "1794935682.674949",
                        "threadConversationId" to "G1234567",
                        "threadConversationKind" to "GROUP_DIRECT_MESSAGE",
                    ),
                )
                assertFalse(groupReply.isError == true)
                val groupCommand = reader.sentCommands.last()
                assertEquals(
                    "G1234567",
                    (groupCommand.destination as dev.mariusz.sphinx.domain.MessagingDestination.GroupDirectMessage)
                        .conversationId.value,
                )
                assertEquals("G1234567", groupCommand.thread?.rootMessage?.conversation?.id?.value)
                assertEquals(
                    ConversationKind.GROUP_DIRECT_MESSAGE,
                    groupCommand.thread?.rootMessage?.conversation?.kind,
                )
                assertEquals(4, reader.sentCommands.size)
                assertEquals(0, reader.snapshotReadCount, "Thread sends must not refresh/navigate Slack destinations.")
                assertEquals(8, auditRecords.size)
                assertTrue(auditRecords.all { it.threadRootMessageId == "1794935682.674949" })
            } finally {
                client.close()
            }
        } finally {
            httpClient.close()
            registry.stop()
        }
    }

    private class FakeReader(
        private val snapshots: List<SlackMessageSnapshot>,
        private val threadsView: SlackThreadsViewSnapshot? = null,
        private val navigationStatus: () -> SlackThreadsNavigationStatus = {
            SlackThreadsNavigationStatus.ALREADY_OPEN
        },
        private val conversationStates: List<SlackConversationReadStateSnapshot> = emptyList(),
        private val explicitReadStateSupported: Boolean = false,
        override val supportsEmojiReactions: Boolean = false,
        override val supportsManualSend: Boolean = false,
        override val supportsThreadSend: Boolean = false,
        private val messageSendHandler: suspend (SendMessageCommand) -> ConnectorResult<SentMessage> = {
            ConnectorResult.Failure(ConnectorError.UnsupportedCapability(ConnectorCapability.SEND_MESSAGES))
        },
        private val reactionHandler: suspend (
            EmojiReactionCommand,
            suspend () -> ConnectorError?,
        ) -> ConnectorResult<EmojiReactionResult> = { command, _ ->
            ConnectorResult.Failure(
                ConnectorError.UnsupportedCapability(dev.mariusz.sphinx.domain.ConnectorCapability.MODIFY_EMOJI_REACTIONS),
            )
        },
        private val targetedHistoryEnabled: Boolean = false,
        private val targetedHistoryReachedStart: Boolean = false,
        private val targetedHistoryScrollIterations: Int = 0,
    ) : SlackSnapshotReader, SlackConversationHistoryReader, SlackConversationReadStateReader, SlackThreadsViewReader, SlackThreadsNavigationReader, SlackUiEmojiReactionSource, SlackUiMessageSender {

        override val supportsConversationReadState: Boolean
            get() = explicitReadStateSupported

        val sentCommands = mutableListOf<SendMessageCommand>()
        var snapshotReadCount: Int = 0
            private set

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> {
            snapshotReadCount += 1
            return snapshots
        }
        override val supportsTargetedConversationHistory: Boolean
            get() = targetedHistoryEnabled

        override suspend fun readConversationHistoryNow(
            conversationId: String,
            traceId: String,
        ): SlackConversationHistoryObservation? = if (!targetedHistoryEnabled) {
            null
        } else {
            SlackConversationHistoryObservation(
                snapshots = snapshots.filter { it.conversationId == conversationId },
                reachedConversationStart = targetedHistoryReachedStart,
                scrollIterations = targetedHistoryScrollIterations,
            )
        }

        override suspend fun readConversationReadStatesNow(): List<SlackConversationReadStateSnapshot> =
            conversationStates
        override suspend fun readThreadsViewNow(): SlackThreadsViewSnapshot? = threadsView
        override suspend fun navigateToThreadsViewNow(): SlackThreadsNavigationResult =
            SlackThreadsNavigationResult(navigationStatus())
        override suspend fun modifyReactionFromActiveConversation(
            command: EmojiReactionCommand,
            authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        ): ConnectorResult<EmojiReactionResult> =
            reactionHandler(command, authorizeImmediatelyBeforeClick)

        override suspend fun sendFromActiveConversation(
            command: SendMessageCommand,
            authorizeImmediatelyBeforeClick: suspend () -> ConnectorError?,
        ): ConnectorResult<SentMessage> {
            sentCommands += command
            authorizeImmediatelyBeforeClick()?.let { return ConnectorResult.Failure(it) }
            return messageSendHandler(command)
        }
    }

    private fun sentMessage(command: SendMessageCommand): SentMessage {
        val destination = command.destination
        val conversationId = when (destination) {
            is dev.mariusz.sphinx.domain.MessagingDestination.User -> "D-${destination.userId.value}"
            is dev.mariusz.sphinx.domain.MessagingDestination.Channel -> destination.conversationId.value
            is dev.mariusz.sphinx.domain.MessagingDestination.GroupDirectMessage -> destination.conversationId.value
        }
        val kind = when (destination) {
            is dev.mariusz.sphinx.domain.MessagingDestination.User -> ConversationKind.DIRECT_MESSAGE
            is dev.mariusz.sphinx.domain.MessagingDestination.Channel -> ConversationKind.PUBLIC_CHANNEL
            is dev.mariusz.sphinx.domain.MessagingDestination.GroupDirectMessage -> ConversationKind.GROUP_DIRECT_MESSAGE
        }
        val workspace = WorkspaceReference(
            ProviderReference(ProviderId("slack"), "Slack"),
            WorkspaceId("T-TEST"),
            "Sphinx Test",
        )
        return SentMessage(
            NormalizedMessage(
                reference = MessageReference(
                    ScopedConversationReference(
                        workspace = workspace,
                        id = ConversationId(conversationId),
                        kind = kind,
                    ),
                    MessageId("400.1"),
                ),
                author = UserReference(workspace, UserId("U-OPERATOR"), "Operator"),
                sentAt = Instant.parse("2026-11-19T10:06:00Z"),
                body = command.body,
            ),
        )
    }

    private fun message(
        id: String,
        sender: String = "U-SENDER",
        senderName: String = "Sender",
        kind: ConversationKind = ConversationKind.PUBLIC_CHANNEL,
        mentions: Set<String> = emptySet(),
        conversation: String = "C-TEST",
    ) = SlackMessageSnapshot(
        workspaceName = "Sphinx Test",
        workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
        conversationId = conversation,
        conversationName = "general",
        conversationKind = kind,
        messageTs = id,
        senderId = sender,
        senderDisplayName = senderName,
        senderUsername = null,
        text = "Message $id",
        sentAt = Instant.parse("2026-11-19T10:00:00Z"),
        collectedAt = Instant.parse("2026-11-19T10:01:00Z"),
        permalink = "https://app.slack.com/client/T-TEST/$conversation/p$id",
        threadRootTs = null,
        threadContextText = null,
        threadMessages = emptyList(),
        mentionedUserIds = mentions,
        hasHereMention = false,
        attachments = listOf(SlackAttachmentSnapshot("brief.pdf", "https://files.slack.com/brief.pdf")),
    )
}
