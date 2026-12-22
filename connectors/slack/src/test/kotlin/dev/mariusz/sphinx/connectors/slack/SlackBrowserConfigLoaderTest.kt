package dev.mariusz.sphinx.connectors.slack

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SlackBrowserConfigLoaderTest {
    @Test
    fun `sidebar metadata selectors default to the captured Slack attributes`() {
        val selectors = loadSettings(null).browser.selectors
        assertEquals("data-qa-channel-sidebar-is-starred", selectors.conversationStarredAttribute)
        assertEquals("data-qa-channel-sidebar-channel-section-id", selectors.conversationSectionIdAttribute)
    }

    @Test
    fun `group DM selector profile remains disabled until explicitly captured`() {
        assertEquals(null, loadSettings(null).browser.selectors.groupDirectMessages)
    }

    @Test
    fun `complete group DM selector profile loads with an optional exact heading selector`() {
        val selectors = loadSettings(
            pollInterval = null,
            groupDirectMessageProperties = """
                {
                  "memberListSelector": "[data-qa='member-list']",
                  "memberCountAttribute": "data-member-count",
                  "memberSelector": "[data-member-id]",
                  "memberIdAttribute": "data-member-id",
                  "conversationTitleSelector": "[data-qa='group-title']",
                  "composerRootSelector": "[data-qa='group-composer']",
                  "composerSelector": "[data-channel-id]",
                  "composerConversationIdAttribute": "data-channel-id",
                  "composerEditorSelector": "[contenteditable='true']",
                  "sendButtonSelector": "button[aria-label]",
                  "sendButtonLabelAttribute": "aria-label",
                  "sendButtonExactLabels": ["Send"]
                }
            """.trimIndent(),
        ).browser.selectors.groupDirectMessages

        assertTrue(selectors?.isConfigured == true)
        assertEquals("[data-qa='group-title']", selectors?.conversationTitleSelector)
    }

    @Test
    fun `partial group DM selector profile fails closed at config load`() {
        val error = assertFailsWith<IllegalArgumentException> {
            loadSettings(
                pollInterval = null,
                groupDirectMessageProperties = """
                    { "memberListSelector": "[data-qa='member-list']" }
                """.trimIndent(),
            )
        }
        assertTrue(error.message.orEmpty().contains("complete set"))
    }
    @Test
    fun `missing poll interval defaults to sixty seconds`() {
        assertEquals(60_000L, loadSettings(null).browser.pollIntervalMillis)
    }

    @Test
    fun `poll interval loader accepts both inclusive bounds`() {
        assertEquals(5_000L, loadSettings("5000").browser.pollIntervalMillis)
        assertEquals(3_600_000L, loadSettings("3600000").browser.pollIntervalMillis)
    }

    @Test
    fun `poll interval loader rejects out of range and malformed values`() {
        listOf("4999", "3600001", "\"not-a-number\"").forEach { configured ->
            val error = assertFailsWith<IllegalArgumentException> { loadSettings(configured) }
            assertTrue(error.message.orEmpty().contains("pollIntervalMillis"))
        }
    }

    @Test
    fun `macOS background launch is disabled by default`() {
        assertEquals(false, loadSettings(null).browser.macOsBackgroundLaunch)
    }

    @Test
    fun `macOS background launch is enabled only by explicit configuration`() {
        assertEquals(
            true,
            loadSettings(null, macOsBackgroundLaunch = true).browser.macOsBackgroundLaunch,
        )
    }

    @Test
    fun `macOS background launch cannot be combined with headless mode`() {
        val browser = loadSettings(null, macOsBackgroundLaunch = true).browser
        assertFailsWith<IllegalArgumentException> { browser.copy(headless = true) }
    }

    @Test
    fun `thread replies are disabled by default and require explicit opt in`() {
        val disabled = PlaywrightSlackMessageSource(loadSettings(null, includeSendSelectors = true).browser)
        assertEquals(false, disabled.supportsThreadSend)

        val enabledSettings = loadSettings(
            pollInterval = null,
            includeSendSelectors = true,
            threadRepliesEnabled = true,
        )
        val enabled = PlaywrightSlackMessageSource(enabledSettings.browser)
        assertEquals(true, enabled.supportsThreadSend)
    }

    @Test
    fun `thread reply opt in is independent from ordinary channel and DM sender selectors`() {
        val source = PlaywrightSlackMessageSource(
            loadSettings(pollInterval = null, threadRepliesEnabled = true).browser,
        )
        assertEquals(false, source.supportsManualSend)
        assertEquals(true, source.supportsThreadSend)
    }

    @Test
    fun `conversation navigation safety confirmation defaults to false`() {
        assertEquals(false, loadSettings(null).browser.leaveUnseenMessagesUnreadPreferenceConfirmed)
    }

    @Test
    fun `send selector profile is optional and therefore disabled by default`() {
        assertEquals(null, loadSettings(null).browser.selectors.sendComposerRootSelector)
        assertTrue(loadSettings(null).browser.selectors.sendButtonExactLabels.isEmpty())
    }

    @Test
    fun `send and direct message peer selectors are loaded from captured profile values`() {
        val selectors = loadSettings(null, includeSendSelectors = true).browser.selectors

        assertEquals("[role='group']", selectors.sendComposerRootSelector)
        assertEquals("[data-qa='message_input'][data-channel-id]", selectors.sendComposerSelector)
        assertEquals("data-channel-id", selectors.sendComposerConversationIdAttribute)
        assertEquals("[role='textbox'][contenteditable='true']", selectors.sendComposerEditorSelector)
        assertEquals("button[aria-label]", selectors.sendButtonSelector)
        assertEquals(listOf("Send", "Send message", "Send now"), selectors.sendButtonExactLabels)
        assertEquals(
            "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']",
            selectors.directMessagePeerRowSelector,
        )
    }

    @Test
    fun `partial send selector configuration is rejected rather than guessed`() {
        val selectors = loadSettings(null).browser.selectors.copy(
            sendComposerRootSelector = "[role='group']",
        )
        assertFailsWith<IllegalArgumentException> { selectors.validate() }
    }

    @Test
    fun `unobserved destructive labels cannot be configured as the send control`() {
        val selectors = loadSettings(null, includeSendSelectors = true).browser.selectors.copy(
            sendButtonExactLabels = listOf("Delete"),
        )

        assertFailsWith<IllegalArgumentException> { selectors.validate() }
    }

    @Test
    fun `attachment ID selector is loaded from the Slack DOM profile`() {
        val settings = loadSettings(null)
        assertEquals("[data-file-id]", settings.browser.selectors.attachmentSelector)
        assertEquals("data-file-id", settings.browser.selectors.attachmentIdAttribute)
    }

    @Test
    fun `captured member username selectors are loaded explicitly for name allowlist checks`() {
        val settings = loadSettings(
            pollInterval = null,
            includeSendSelectors = true,
            nameSelectorProperties = """,
                  "senderUsernameSelector": "[data-qa='message_sender_name'] [data-qa='member_handle']",
                  "directMessagePeerUsernameSelector": "[data-qa='member_handle']"
            """.trimIndent(),
        )

        assertEquals(
            "[data-qa='message_sender_name'] [data-qa='member_handle']",
            settings.browser.selectors.senderUsernameSelector,
        )
        assertEquals(
            "[data-qa='member_handle']",
            settings.browser.selectors.directMessagePeerUsernameSelector,
        )
        settings.browser.selectors.validate()
    }

    @Test
    fun `reaction selector profile is absent and disabled by default`() {
        assertEquals(null, loadSettings(null).browser.selectors.reactions)
    }

    @Test
    fun `complete reaction selector profile is loaded without guessed defaults`() {
        val settings = loadSettings(
            null,
            reactionProperties = """{
                "containerSelector": "[data-reactions]",
                "reactionButtonSelector": "button[data-emoji]",
                "reactionEmojiAttribute": "data-emoji",
                "operatorReactedIndicatorSelector": "[data-own-reaction]",
                "addReactionButtonSelector": "button[data-add-reaction]",
                "pickerRootSelector": "[data-emoji-picker]",
                "pickerEmojiSelector": "button[data-picker-emoji]",
                "pickerEmojiAttribute": "data-picker-emoji",
                "pickerMessageIdAttribute": "data-message-id",
                "pickerConversationIdAttribute": "data-conversation-id"
            }""".trimIndent(),
        )
        val selectors = requireNotNull(settings.browser.selectors.reactions)
        assertEquals("[data-reactions]", selectors.containerSelector)
        assertEquals("button[data-emoji]", selectors.reactionButtonSelector)
        assertEquals("data-emoji", selectors.reactionEmojiAttribute)
        assertEquals("button[data-add-reaction]", selectors.addReactionButtonSelector)
        assertEquals("button[data-picker-emoji]", selectors.pickerEmojiSelector)
        assertEquals("data-message-id", selectors.pickerMessageIdAttribute)
        assertEquals("data-conversation-id", selectors.pickerConversationIdAttribute)
        settings.browser.selectors.validate()
    }

    @Test
    fun `reaction selector loader restores nested emoji operator state and causal picker ownership`() {
        val settings = loadSettings(
            null,
            reactionProperties = """{
                "containerSelector": "[data-qa='message_container'] [role='group']",
                "reactionButtonSelector": "button[aria-pressed]",
                "reactionEmojiAttribute": "data-stringify-emoji",
                "reactionEmojiElementSelector": "[data-qa='emoji']",
                "operatorReactedAttribute": "aria-pressed",
                "operatorReactedValue": "true",
                "operatorNotReactedValue": "false",
                "addReactionButtonSelector": "[data-qa='add_reaction_button']",
                "pickerRootSelector": "[data-qa='emoji-picker']",
                "pickerEmojiSelector": "button[role='gridcell'][data-qa='emoji_list_item'][data-name]",
                "pickerEmojiAttribute": "data-name",
                "pickerOwnershipMode": "CAUSAL_SINGLETON"
            }""".trimIndent(),
        )
        val selectors = requireNotNull(settings.browser.selectors.reactions)

        assertEquals("[data-qa='message_container'] [role='group']", selectors.containerSelector)
        assertEquals("button[aria-pressed]", selectors.reactionButtonSelector)
        assertEquals("data-stringify-emoji", selectors.reactionEmojiAttribute)
        assertEquals("[data-qa='emoji']", selectors.reactionEmojiElementSelector)
        assertEquals("aria-pressed", selectors.operatorReactedAttribute)
        assertEquals("true", selectors.operatorReactedValue)
        assertEquals("false", selectors.operatorNotReactedValue)
        assertEquals("[data-qa='add_reaction_button']", selectors.addReactionButtonSelector)
        assertEquals("[data-qa='emoji-picker']", selectors.pickerRootSelector)
        assertEquals("button[role='gridcell'][data-qa='emoji_list_item'][data-name]", selectors.pickerEmojiSelector)
        assertEquals("data-name", selectors.pickerEmojiAttribute)
        assertEquals(SlackReactionPickerOwnershipMode.CAUSAL_SINGLETON, selectors.pickerOwnershipMode)
        assertEquals(null, selectors.pickerMessageIdAttribute)
        assertEquals(null, selectors.pickerConversationIdAttribute)
        selectors.validate()

        // Reaction support also requires the exact message-to-conversation identity selector.
        val reactionReadyBrowser = settings.browser.copy(
            selectors = settings.browser.selectors.copy(messageConversationIdAttribute = "data-message-channel-id"),
        )
        assertTrue(PlaywrightSlackMessageSource(reactionReadyBrowser).supportsEmojiReactions)
    }

    @Test
    fun `unknown reaction picker ownership mode is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            loadSettings(
                null,
                reactionProperties = """{
                    "containerSelector": "[data-reactions]",
                    "reactionButtonSelector": "button[data-emoji]",
                    "reactionEmojiAttribute": "data-emoji",
                    "operatorReactedIndicatorSelector": "[data-own-reaction]",
                    "addReactionButtonSelector": "button[data-add-reaction]",
                    "pickerRootSelector": "[data-emoji-picker]",
                    "pickerEmojiSelector": "button[data-picker-emoji]",
                    "pickerEmojiAttribute": "data-picker-emoji",
                    "pickerOwnershipMode": "CAUSAL_GUESS"
                }""".trimIndent(),
            )
        }
        assertTrue(error.message.orEmpty().contains("pickerOwnershipMode"))
    }

    @Test
    fun `partial reaction selector profile is rejected instead of guessed`() {
        assertFailsWith<IllegalArgumentException> {
            loadSettings(
                null,
                reactionProperties = """{"containerSelector":"[data-reactions]"}""",
            )
        }
    }

    private fun loadSettings(
        pollInterval: String?,
        includeSendSelectors: Boolean = false,
        nameSelectorProperties: String = "",
        reactionProperties: String? = null,
        macOsBackgroundLaunch: Boolean = false,
        threadRepliesEnabled: Boolean = false,
        groupDirectMessageProperties: String? = null,
    ): LoadedSlackSettings {
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-config-test")
        val pollProperty = pollInterval?.let { "\"pollIntervalMillis\": $it," }.orEmpty()
        val macOsBackgroundLaunchProperty = if (macOsBackgroundLaunch) "\"macOsBackgroundLaunch\": true," else ""
        val threadRepliesEnabledProperty = if (threadRepliesEnabled) "\"threadRepliesEnabled\": true," else ""
        val sendSelectorProperties = if (includeSendSelectors) {
            ",\n" + """
                  "sendComposerRootSelector": "[role='group']",
                  "sendComposerSelector": "[data-qa='message_input'][data-channel-id]",
                  "sendComposerConversationIdAttribute": "data-channel-id",
                  "sendComposerEditorSelector": "[role='textbox'][contenteditable='true']",
                  "sendButtonSelector": "button[aria-label]",
                  "sendButtonLabelAttribute": "aria-label",
                  "sendButtonExactLabels": ["Send", "Send message", "Send now"],
                  "directMessagePeerRowSelector": "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']",
                  "directMessagePeerMemberSelector": "[data-member-id]",
                  "directMessagePeerMemberIdAttribute": "data-member-id"
            """.trimIndent()
        } else ""
        val groupDirectMessageSelectorProperties = groupDirectMessageProperties?.let { """,
                  "groupDirectMessages": $it
            """ } ?: ""
        val reactionSelectorProperties = reactionProperties?.let { """,
                  "reactions": $it
            """ } ?: ""
        val config = """
            {
              "slack": {
                "workspaceName": "Sphinx Test",
                "workspaceUrl": "https://mock.invalid/client/T-TEST",
                "currentUserId": "U-TEST",
                $pollProperty
                $macOsBackgroundLaunchProperty
                $threadRepliesEnabledProperty
                "selectors": {
                  "conversationItems": "a",
                  "conversationIdAttribute": "data-id",
                  "conversationKindAttribute": "data-kind",
                  "conversationTitle": "h1",
                  "conversationReadStateAttribute": "data-read-state",
                  "conversationReadValue": "read",
                  "conversationUnreadValue": "unread",
                  "messageContainers": "article",
                  "messageIdAttribute": "data-message-id",
                  "messageText": ".text",
                  "senderName": ".name",
                  "senderIdSelector": ".sender",
                  "senderIdAttribute": "data-user-id",
                  "timestampSelector": "time",
                  "timestampAttribute": "datetime",
                  "mentionTargetSelector": "[data-mention]",
                  "mentionTargetAttribute": "data-user-id",
                  "attachmentSelector": "[data-file-id]",
                  "attachmentIdAttribute": "data-file-id"$sendSelectorProperties$nameSelectorProperties$groupDirectMessageSelectorProperties$reactionSelectorProperties
                }
              }
            }
        """.trimIndent()
        val configFile = temporaryDirectory.resolve("sphinx.json")
        Files.writeString(configFile, config)
        return SlackBrowserConfigLoader.load(configFile, temporaryDirectory.resolve("profile"))
    }
}
