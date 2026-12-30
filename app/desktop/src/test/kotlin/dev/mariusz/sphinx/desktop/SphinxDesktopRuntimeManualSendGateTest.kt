package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class SphinxDesktopRuntimeManualSendGateTest {
    @Test
    fun `send capability defaults on independently of outbound allowlist authorization`() {
        val validRule = "^slack://T0CJ373PAR1/user/U0CJ98TCXPC\\$"

        // The workspace file deliberately contains stale attempts to turn the feature off
        // and to replace repository-owned selectors. Neither may override the implementation
        // profile. Empty or malformed allowlists still deny every attempted outbound operation;
        // they do not make a supported connector capability disappear from MCP.
        listOf(
            listOf(validRule),
            emptyList(),
            listOf("["),
        ).forEach { allowlist ->
            val session = runtime(allowlist)
            try {
                assertTrue(
                    session.runtime.sendMessagesSupported,
                    "SEND_MESSAGES must be advertised from the repository-owned implementation profile; allowlist policy is enforced per operation.",
                )
            } finally {
                session.close()
            }
        }
    }

    private fun runtime(allowlist: List<String>): RuntimeSession {
        val appDirectory = Files.createTempDirectory("sphinx-manual-send-default")
        val profileDirectory = appDirectory.resolve("slack-profile")

        val appConfig = buildJsonObject {
            put("mcp", buildJsonObject { put("enabled", false) })
        }
        Files.writeString(appDirectory.resolve("sphinx.json"), appConfig.toString())

        // These legacy Slack fields are intentionally hostile/stale input. Runtime must
        // ignore them and load capability flags and selectors from the versioned repo profile.
        val workspaceConfig = buildJsonObject {
            put("schemaVersion", 1)
            put("workspace", buildJsonObject {
                put("provider", "slack")
                put("name", "Sphinx Lab")
                put("url", "https://sphinx-lab.slack.com/client/T0CJ373PAR1")
                put("id", "T0CJ373PAR1")
                put("currentUserId", "U0CJD7XMS12")
                put("browserProfileDirectory", profileDirectory.toString())
            })
            put("intake", buildJsonObject {
                put("includeDirectMessages", true)
                put("includeGroupDirectMessages", true)
                put("includeHereMentions", true)
            })
            put("security", buildJsonObject {
                put("outboundAllowlistRegex", buildJsonArray {
                    allowlist.forEach { add(JsonPrimitive(it)) }
                })
                put("slackNameAllowlist", buildJsonArray {})
            })
            put("slack", buildJsonObject {
                put("sendMessagesEnabled", false)
                put("threadRepliesEnabled", false)
                put("selectors", buildJsonObject {
                    put("sendComposerRootSelector", "BROKEN_WORKSPACE_OVERRIDE")
                })
            })
        }
        Files.writeString(appDirectory.resolve("workspace.json"), workspaceConfig.toString())
        return RuntimeSession(SphinxDesktopRuntime.create(appDirectory), appDirectory)
    }

    private data class RuntimeSession(
        val runtime: SphinxDesktopRuntime,
        private val appDirectory: Path,
    ) : AutoCloseable {
        override fun close() {
            try {
                runtime.close()
            } finally {
                appDirectory.toFile().deleteRecursively()
            }
        }
    }
}
