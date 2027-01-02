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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFailsWith

class SlackBackendSelectionTest {
    @Test
    fun `standard startup selects Playwright and api argument selects Web API`() {
        assertEquals(SlackBackendMode.PLAYWRIGHT, SlackBackendMode.fromArguments(emptyArray()))
        assertEquals(SlackBackendMode.PLAYWRIGHT, SlackBackendMode.fromArguments(arrayOf("run")))
        assertEquals(SlackBackendMode.API, SlackBackendMode.fromArguments(arrayOf("api")))
        assertEquals(SlackBackendMode.API, SlackBackendMode.fromArguments(arrayOf("api", "login")))
        assertEquals(SlackBackendMode.API, SlackBackendMode.fromArguments(arrayOf("api", "accounts")))
        assertEquals(SlackBackendMode.API, SlackBackendMode.fromArguments(arrayOf("api", "logout", "T0123456789:U0123456789")))
    }

    @Test
    fun `config and data directory overrides isolate independent instances and preserve defaults`() {
        val root = Path.of(System.getProperty("java.io.tmpdir")).resolve("sphinx-side-by-side-test")
        val home = root.resolve("home")
        val playwrightConfig = root.resolve("playwright/config")
        val playwrightData = root.resolve("playwright/data")
        val apiConfig = root.resolve("api/config")
        val apiData = root.resolve("api/data")

        assertEquals(
            playwrightConfig.resolve("sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("SPHINX_CONFIG_DIR" to playwrightConfig.toString()),
                userHome = home,
                isWindows = false,
            ),
        )
        assertEquals(
            playwrightConfig.resolve("workspace.json"),
            SphinxDesktopRuntime.defaultWorkspaceConfigFile(
                environment = mapOf("SPHINX_CONFIG_DIR" to playwrightConfig.toString()),
                userHome = home,
                isWindows = false,
            ),
        )
        assertEquals(
            playwrightData,
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("SPHINX_DATA_DIR" to playwrightData.toString()),
                userHome = home,
                isWindows = false,
            ),
        )
        assertEquals(
            apiConfig.resolve("sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("SPHINX_CONFIG_DIR" to apiConfig.toString()),
                userHome = home,
                isWindows = true,
            ),
        )
        assertEquals(
            apiData,
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("SPHINX_DATA_DIR" to apiData.toString()),
                userHome = home,
                isWindows = true,
            ),
        )

        assertEquals(home.resolve(".config/sphinx/sphinx.json"), SphinxDesktopRuntime.defaultConfigFile(emptyMap(), home, false))
        assertEquals(home.resolve(".local/share/sphinx"), SphinxDesktopRuntime.defaultAppDataDirectory(emptyMap(), home, false))
        assertFailsWith<IllegalArgumentException> {
            SphinxDesktopRuntime.defaultConfigFile(mapOf("SPHINX_CONFIG_DIR" to "relative/config"), home, false)
        }
        assertFailsWith<IllegalArgumentException> {
            SphinxDesktopRuntime.defaultAppDataDirectory(mapOf("SPHINX_DATA_DIR" to "relative/data"), home, false)
        }
    }
    @Test
    fun `API runtime starts the shared MCP host without creating a Playwright profile`() = runBlocking {
        val appDirectory = Files.createTempDirectory("sphinx-api-backend-runtime")
        val browserProfile = appDirectory.resolve("must-not-be-created")
        Files.writeString(
            appDirectory.resolve("sphinx.json"),
            """{"mcp":{"port":0,"providers":["slack"]}}""",
        )
        Files.writeString(
            appDirectory.resolve("workspace.json"),
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx API Mock",
                "id": "T-TEST",
                "url": "https://app.slack.com/client/T-TEST",
                "currentUserId": "U-OPERATOR",
                "browserProfileDirectory": "$browserProfile"
              },
              "intake": {
                "includeDirectMessages": true,
                "includeGroupDirectMessages": true,
                "includeHereMentions": true
              },
              "security": {
                "outboundAllowlistRegex": [],
                "slackNameAllowlist": []
              }
            }
            """.trimIndent(),
        )

        val runtime = SphinxDesktopRuntime.create(appDirectory, SlackBackendMode.API)
        try {
            assertIs<SlackApiAuthenticationRequired>(runtime.applicationApi)
            assertFalse(Files.exists(browserProfile), "API mode must not create a browser profile")

            runtime.start()
            withTimeout(10_000) {
                while (runtime.mcpHost?.diagnostics()?.state?.name != "RUNNING") {
                    delay(20)
                }
            }

            val provider = assertNotNull(runtime.mcpHost).diagnostics().providers.single()
            assertEquals("READY", provider.state.name)
            assertFalse(Files.exists(browserProfile), "Starting API mode must not launch Playwright")
        } finally {
            runtime.close()
        }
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
