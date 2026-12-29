package dev.mariusz.sphinx.desktop

import dev.mariusz.sphinx.security.SlackNameDestinationKind
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class SphinxDesktopConfigLocationTest {
    @Test
    fun `linux config is stored under the user config directory`() {
        assertEquals(
            Path.of("/home/test/.config/sphinx/sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("LOCALAPPDATA" to "/windows/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = false,
            ),
        )
    }

    @Test
    fun `linux app data remains under local share when local app data is inherited`() {
        assertEquals(
            Path.of("/home/test/.local/share/sphinx"),
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("LOCALAPPDATA" to "/windows/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = false,
            ),
        )
    }

    @Test
    fun `windows app data remains under local app data`() {
        assertEquals(
            Path.of("/appdata/Sphinx"),
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("LOCALAPPDATA" to "/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = true,
            ),
        )
    }

    @Test
    fun `outbound Slack name allowlist parses user channel and group display-name kinds`() {
        val root = Json.parseToJsonElement(
            """
            {
              "outbound": {
                "slackNameAllowlist": [
                  {"workspaceId":"T123456","destinationKind":"USER","regex":"(?i)^marcu$"},
                  {"workspaceId":"T123456","destinationKind":"CHANNEL","regex":"^sphinx-.*$"},
                  {"workspaceId":"T123456","destinationKind":"GROUP_DIRECT_MESSAGE","regex":"(?i)^test group$"}
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject

        val config = SphinxDesktopRuntime.loadOutboundAllowlist(root)

        assertEquals(3, config.slackNameRules.size)
        assertEquals(SlackNameDestinationKind.USER, config.slackNameRules[0].destinationKind)
        assertEquals(SlackNameDestinationKind.CHANNEL, config.slackNameRules[1].destinationKind)
        assertEquals(SlackNameDestinationKind.GROUP_DIRECT_MESSAGE, config.slackNameRules[2].destinationKind)
    }

    @Test
    fun `windows config remains under local app data`() {
        assertEquals(
            Path.of("/appdata/Sphinx/sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("LOCALAPPDATA" to "/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = true,
            ),
        )
    }
}
