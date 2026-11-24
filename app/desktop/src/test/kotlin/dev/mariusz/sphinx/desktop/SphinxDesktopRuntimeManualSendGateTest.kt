package dev.mariusz.sphinx.desktop

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SphinxDesktopRuntimeManualSendGateTest {
    @Test
    fun `manual send capability requires explicit flag valid allowlist and complete captured selectors`() {
        val validRule = "^slack://T0CJ373PAR1/user/U0CJ98TCXPC\$"

        val missingSelectors = runtime(
            sendEnabled = true,
            allowlist = listOf(validRule),
            includeSendSelectors = false,
        )
        try {
            assertFalse(missingSelectors.runtime.sendMessagesSupported)
        } finally {
            missingSelectors.close()
        }

        val missingAllowlist = runtime(
            sendEnabled = true,
            allowlist = emptyList(),
            includeSendSelectors = true,
        )
        try {
            assertFalse(missingAllowlist.runtime.sendMessagesSupported)
        } finally {
            missingAllowlist.close()
        }

        val disabledByDefault = runtime(
            sendEnabled = false,
            allowlist = listOf(validRule),
            includeSendSelectors = true,
        )
        try {
            assertFalse(disabledByDefault.runtime.sendMessagesSupported)
        } finally {
            disabledByDefault.close()
        }

        val invalidAllowlist = runtime(
            sendEnabled = true,
            allowlist = listOf("["),
            includeSendSelectors = true,
        )
        try {
            assertFalse(invalidAllowlist.runtime.sendMessagesSupported)
        } finally {
            invalidAllowlist.close()
        }

        val explicitConfiguration = runtime(
            sendEnabled = true,
            allowlist = listOf(validRule),
            includeSendSelectors = true,
        )
        try {
            assertTrue(explicitConfiguration.runtime.sendMessagesSupported)
        } finally {
            explicitConfiguration.close()
        }
    }

    private fun runtime(
        sendEnabled: Boolean,
        allowlist: List<String>,
        includeSendSelectors: Boolean,
    ): SphinxDesktopRuntime {
        val appDirectory = Files.createTempDirectory("sphinx-manual-send-gate")
        val profileDirectory = appDirectory.resolve("slack-profile")
        val root = buildJsonObject {
            put("slack", buildJsonObject {
                put("workspaceName", "Sphinx Lab")
                put("workspaceUrl", "https://sphinx-lab.slack.com/client/T0CJ373PAR1")
                put("workspaceId", "T0CJ373PAR1")
                put("currentUserId", "U0CJD7XMS12")
                put("profileDirectory", profileDirectory.toString())
                put("sendMessagesEnabled", sendEnabled)
                put("headless", true)
                put("selectors", buildJsonObject {
                    put("conversationItems", "[data-qa='channel-sidebar-channel']")
                    put("conversationIdAttribute", "data-qa-channel-sidebar-channel-id")
                    put("conversationKindAttribute", "data-qa-channel-sidebar-channel-type")
                    put("conversationTitle", "[data-qa='view_header']")
                    put("messageContainers", "[data-qa='message_container']")
                    put("messageIdAttribute", "data-msg-ts")
                    put("messageConversationIdAttribute", "data-msg-channel-id")
                    put("messageText", "[data-qa='message_content']")
                    put("senderName", "[data-qa='message_sender_name']")
                    put("senderIdSelector", "[data-qa='message_sender_name']")
                    put("senderIdAttribute", "data-message-sender")
                    put("timestampSelector", "[data-ts]")
                    put("timestampAttribute", "data-ts")
                    put("mentionTargetSelector", "[data-member-id]")
                    put("mentionTargetAttribute", "data-member-id")
                    if (includeSendSelectors) {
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
                        put(
                            "directMessagePeerRowSelector",
                            "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']",
                        )
                        put("directMessagePeerMemberSelector", "[data-member-id]")
                        put("directMessagePeerMemberIdAttribute", "data-member-id")
                    }
                })
            })
            put("outbound", buildJsonObject {
                put("allowlistRegex", buildJsonArray {
                    allowlist.forEach { add(JsonPrimitive(it)) }
                })
            })
            put("mcp", buildJsonObject {
                put("enabled", false)
            })
        }
        Files.writeString(appDirectory.resolve("sphinx.json"), root.toString())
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
