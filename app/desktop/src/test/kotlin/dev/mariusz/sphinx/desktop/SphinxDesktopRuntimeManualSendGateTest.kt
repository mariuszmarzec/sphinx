package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse

class SphinxDesktopRuntimeManualSendGateTest {
    @Test
    fun `manual send capability requires explicit flag valid allowlist and complete captured selectors`() {
        val validRule = "^slack://T0CJ373PAR1/user/U0CJ98TCXPC\\$"

        listOf(
            runtime(sendEnabled = true, allowlist = listOf(validRule), includeSendSelectors = true),
            runtime(sendEnabled = true, allowlist = emptyList(), includeSendSelectors = true),
            runtime(sendEnabled = false, allowlist = listOf(validRule), includeSendSelectors = true),
            runtime(sendEnabled = true, allowlist = listOf("["), includeSendSelectors = true),
        ).forEach { session ->
            try {
                assertFalse(
                    session.runtime.sendMessagesSupported,
                    "Only repository-owned implementation capabilities may enable manual sending.",
                )
            } finally {
                session.close()
            }
        }
    }

    private fun runtime(
        sendEnabled: Boolean,
        allowlist: List<String>,
        includeSendSelectors: Boolean,
    ): RuntimeSession {
        val appDirectory = Files.createTempDirectory("sphinx-manual-send-gate")
        val profileDirectory = appDirectory.resolve("slack-profile")

        val appConfig = buildJsonObject {
            put("mcp", buildJsonObject { put("enabled", false) })
        }
        Files.writeString(appDirectory.resolve("sphinx.json"), appConfig.toString())

        // These legacy Slack fields are intentionally present as hostile/stale input.
        // The runtime must ignore them and load selectors/capabilities from the repo.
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
                put("sendMessagesEnabled", sendEnabled)
                if (includeSendSelectors) {
                    put("selectors", buildJsonObject {
                        put("sendComposerRootSelector", "[role='group']")
                        put("sendComposerSelector", "[data-qa='message_input'][data-channel-id]")
                        put("sendComposerConversationIdAttribute", "data-channel-id")
                        put("sendComposerEditorSelector", "[role='textbox'][contenteditable='true']")
                        put("sendButtonSelector", "button[aria-label]")
                        put("sendButtonLabelAttribute", "aria-label")
                        put("sendButtonExactLabels", buildJsonArray {
                            add(JsonPrimitive("Send"))
                            add(JsonPrimitive("Send message"))
                            add(JsonPrimitive("Send now"))
                        })
                    })
                }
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
