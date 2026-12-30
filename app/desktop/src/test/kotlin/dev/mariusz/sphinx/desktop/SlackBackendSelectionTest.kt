package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.application.ManualSendConfirmationService
import dev.mariusz.sphinx.application.MessageSender
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.RecentMessagesQuery
import dev.mariusz.sphinx.domain.UserId
import dev.mariusz.sphinx.domain.UserReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
import dev.mariusz.sphinx.mcp.ProviderNeutralMcpServerFactory
import dev.mariusz.sphinx.security.OutboundAllowlistConfig
import dev.mariusz.sphinx.security.OutboundAuthorizationPolicy
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SlackBackendSelectionTest {
    @Test
    fun `standard startup selects Playwright and api argument selects Web API`() {
        assertEquals(SlackBackendMode.PLAYWRIGHT, SlackBackendMode.fromArguments(emptyArray()))
        assertEquals(SlackBackendMode.PLAYWRIGHT, SlackBackendMode.fromArguments(arrayOf("run")))
        assertEquals(SlackBackendMode.API, SlackBackendMode.fromArguments(arrayOf("api")))
    }

    @Test
    fun `API backend exposes the shared MCP tool catalogue and fails closed before authentication`() = runBlocking {
        val workspace = WorkspaceReference(
            provider = ProviderReference(ProviderId("slack"), "Slack"),
            id = WorkspaceId("T-TEST"),
            displayName = "Sphinx Mock",
        )
        val currentUser = UserReference(workspace, UserId("U-OPERATOR"))
        val api = SlackApiAuthenticationRequired(
            workspace = workspace,
            currentUser = currentUser,
            outboundPolicy = OutboundAuthorizationPolicy(
                OutboundAllowlistConfig(rules = listOf("^slack://T-TEST/user/U-ALLOWED$")),
            ),
        )
        val manualSend = ManualSendConfirmationService(
            sender = MessageSender { command -> api.sendMessage(command) },
        )
        val provider = SlackMcpProviderModule(
            applicationApiProvider = { api },
            manualSendConfirmationServiceProvider = { manualSend },
        )
        val registry = ProviderNeutralMcpServerFactory(providerModules = listOf(provider))

        try {
            registry.start()
            val toolNames = registry.create().tools.keys
            assertEquals(
                setOf(
                    "sphinx_providers_health",
                    "sphinx_recent_messages",
                    "sphinx_unread_conversations",
                    "sphinx_conversation_history",
                    "sphinx_message_by_permalink",
                    "sphinx_thread_by_permalink",
                    "sphinx_resolve_destination",
                    "sphinx_search_users",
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
                toolNames,
            )

            val result = api.getRecentMessages(RecentMessagesQuery(workspace = workspace))
            val failure = assertIs<ConnectorResult.Failure>(result)
            assertIs<ConnectorError.AuthenticationRequired>(failure.error)
            assertTrue(api.descriptor.capabilities.supported.isEmpty())
        } finally {
            registry.stop()
        }
    }
}
