package dev.mariusz.sphinx.desktop

import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SlackLiveE2EDefaultsTest {
    @Test
    fun `defaults workspace scenarios and exact user search from config`() {
        withConfig(
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx Test",
                "id": "T0123456789",
                "url": "https://app.slack.com/client/T0123456789",
                "currentUserId": "U0123456789"
              }
            }
            """.trimIndent(),
        ) { config ->
            val defaults = SlackLiveE2EDefaults.fromConfig(config, emptyMap())

            assertEquals("T0123456789", defaults.workspaceId)
            assertEquals("resolve-user,recent,threads-view,read-state", defaults.options["scenario"])
            assertEquals("U0123456789", defaults.options["user-query"])
            assertEquals("U0123456789", defaults.options["expect-user-id"])
        }
    }

    @Test
    fun `omits user search when config has no current user`() {
        withConfig(
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx Test",
                "id": "T0123456789",
                "url": "https://app.slack.com/client/T0123456789"
              }
            }
            """.trimIndent(),
        ) { config ->
            val defaults = SlackLiveE2EDefaults.fromConfig(config, emptyMap())

            assertEquals("T0123456789", defaults.workspaceId)
            assertEquals("recent,threads-view,read-state", defaults.options["scenario"])
            assertNull(defaults.options["user-query"])
            assertNull(defaults.options["expect-user-id"])
        }
    }

    @Test
    fun `preserves explicit workspace scenario and user query overrides`() {
        withConfig(
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx Test",
                "id": "T0123456789",
                "url": "https://app.slack.com/client/T0123456789",
                "currentUserId": "U0123456789"
              }
            }
            """.trimIndent(),
        ) { config ->
            val defaults = SlackLiveE2EDefaults.fromConfig(
                config,
                mapOf(
                    "workspace-id" to "T9876543210",
                    "scenario" to "recent",
                    "user-query" to "MarcuTester",
                ),
            )

            assertEquals("T9876543210", defaults.workspaceId)
            assertEquals("recent", defaults.options["scenario"])
            assertEquals("MarcuTester", defaults.options["user-query"])
            assertNull(defaults.options["expect-user-id"])
        }
    }

    @Test
    fun `includes explicitly requested user lookup without a configured current user`() {
        withConfig(
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx Test",
                "id": "T0123456789",
                "url": "https://app.slack.com/client/T0123456789"
              }
            }
            """.trimIndent(),
        ) { config ->
            val defaults = SlackLiveE2EDefaults.fromConfig(config, mapOf("user-query" to "MarcuTester"))

            assertEquals("resolve-user,recent,threads-view,read-state", defaults.options["scenario"])
            assertEquals("MarcuTester", defaults.options["user-query"])
            assertNull(defaults.options["expect-user-id"])
        }
    }

    private fun withConfig(content: String, block: (java.nio.file.Path) -> Unit) {
        val path = Files.createTempFile("sphinx-live-e2e-defaults", ".json")
        try {
            Files.writeString(path, content)
            block(path)
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
