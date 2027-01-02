package dev.mariusz.sphinx.connectors.slack

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun `production Slack implementation ships captured DM peer identity selectors`() {
        val directory = Files.createTempDirectory("sphinx-repository-slack-profile")
        val workspaceFile = directory.resolve("workspace.json")
        Files.writeString(
            workspaceFile,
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
        )

        val settings = SlackBrowserConfigLoader.load(
            workspaceFile,
            directory.resolve("profile"),
        )
        val selectors = settings.browser.selectors

        assertEquals(
            "[data-qa='virtual-list-item'][data-item-key='0000000000.000001']",
            selectors.directMessagePeerRowSelector,
        )
        assertEquals("[data-member-id]", selectors.directMessagePeerMemberSelector)
        assertEquals("data-member-id", selectors.directMessagePeerMemberIdAttribute)

        // This test loads the bundled repository-owned implementation profile (not the
        // synthetic legacy config produced by loadSettings below).
        val peopleSearch = requireNotNull(selectors.userSearch)
        assertEquals("[data-qa='top_nav_search']", peopleSearch.searchTriggerSelector)
        assertEquals("[data-qa='texty_input']", peopleSearch.searchInputSelector)
        assertEquals(
            "#c-search_autocomplete__suggestion_list [data-qa='member_name']",
            peopleSearch.userResultItemsSelector,
        )
        assertEquals("data-member-id", peopleSearch.userIdAttribute)
        assertEquals(
            "button[aria-label*='Add a direct message'], button[aria-label*='Add direct message'], [data-qa='add_dm_button']",
            peopleSearch.newMessageButtonSelector,
        )
        assertEquals("[data-qa='message_recipient_input']", peopleSearch.newMessageRecipientInputSelector)
        assertEquals("[data-qa='member_name']", peopleSearch.newMessageRecipientResultItemsSelector)
        assertEquals("data-member-id", peopleSearch.newMessageRecipientUserIdAttribute)
        assertTrue(PlaywrightSlackMessageSource(settings.browser).supportsUserDirectorySearch)
        selectors.validate()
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
    fun `initial conversation URL is loaded for the configured Slack workspace`() {
        val settings = loadSettings(
            pollInterval = null,
            workspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
            workspaceId = "T0CJ373PAR1",
            initialConversationUrl = "https://app.slack.com/client/T0CJ373PAR1/C0CK3QVB8AC",
        )

        assertEquals(
            "https://app.slack.com/client/T0CJ373PAR1/C0CK3QVB8AC",
            settings.browser.initialConversationUrl,
        )
    }

    @Test
    fun `initial conversation URL for another workspace is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            loadSettings(
                pollInterval = null,
                workspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
                workspaceId = "T0CJ373PAR1",
                initialConversationUrl = "https://app.slack.com/client/T0CCP373PAR1/C0CK3QVB8AC",
            )
        }
    }

    @Test
    fun `positive READ selector loads without an optional UNREAD value`() {
        val selectors = loadSettings(null, includeUnreadStateValue = false).browser.selectors

        assertEquals("data-read-state", selectors.conversationReadStateAttribute)
        assertEquals("read", selectors.conversationReadValue)
        assertEquals(null, selectors.conversationUnreadValue)
        selectors.validate()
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
    fun `thread replies stay advertised even when selector profile or legacy gate is incomplete`() {
        val enabled = PlaywrightSlackMessageSource(loadSettings(null).browser)
        assertTrue(enabled.supportsThreadSend)

        val explicitlyDisabled = PlaywrightSlackMessageSource(
            loadSettings(pollInterval = null, threadRepliesEnabled = false).browser,
        )
        assertTrue(explicitlyDisabled.supportsThreadSend)
    }

    @Test
    fun `send and thread capabilities are advertised independently from captured selector completeness`() {
        val source = PlaywrightSlackMessageSource(loadSettings(pollInterval = null).browser)
        assertEquals(true, source.supportsManualSend)
        assertEquals(true, source.supportsThreadSend)
    }

    @Test
    fun `thread reading is enabled by default even when thread DOM selectors are absent`() {
        val settings = loadSettings(null)

        assertTrue(settings.readThreadsEnabled)
        assertEquals(null, settings.browser.selectors.threadMessageContainers)
    }

    @Test
    fun `all Slack intake and thread-read flags stay enabled even when config says false`() {
        val settings = loadSettings(
            pollInterval = null,
            intakeEnabled = false,
            readThreadsEnabled = false,
            threadRepliesEnabled = false,
        )

        assertTrue(settings.intake.includeDirectMessages)
        assertTrue(settings.intake.includeGroupDirectMessages)
        assertTrue(settings.intake.includeHereMentions)
        assertTrue(settings.readThreadsEnabled)
        assertTrue(settings.browser.threadRepliesEnabled)
    }

    @Test
    fun `conversation navigation safety confirmation defaults to false`() {
        assertEquals(false, loadSettings(null).browser.leaveUnseenMessagesUnreadPreferenceConfirmed)
    }

    @Test
    fun `read only navigation attestation must match exact configured workspace`() {
        val settings = loadSettings(
            pollInterval = null,
            workspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
            workspaceId = "T0CJ373PAR1",
            readOnlyNavigationAttestationWorkspaceId = "T0CJ373PAR1",
        )
        assertEquals(
            "T0CJ373PAR1",
            settings.browser.readOnlyNavigationAttestationWorkspaceId,
        )
        assertFailsWith<IllegalArgumentException> {
            loadSettings(
                pollInterval = null,
                workspaceUrl = "https://app.slack.com/client/T0CJ373PAR1",
                workspaceId = "T0CJ373PAR1",
                readOnlyNavigationAttestationWorkspaceId = "T0CCP373PAR1",
            )
        }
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
    fun `live people search availability reflects the captured selector profile`() {
        val settings = loadSettings(
            null,
            userSearchProperties = """{
                "searchTriggerSelector": "button[data-captured-search]",
                "searchInputSelector": "input[data-captured-search-input]",
                "userResultItemsSelector": "[data-captured-user-result]",
                "userIdAttribute": "data-member-id",
                "displayNameSelector": ".captured-display-name",
                "realNameSelector": ".captured-real-name",
                "usernameSelector": ".captured-username",
                "openDirectMessageSelector": "button[data-captured-open-dm]"
            }""".trimIndent(),
        )
        val search = requireNotNull(settings.browser.selectors.userSearch)
        assertEquals("button[data-captured-search]", search.searchTriggerSelector)
        assertEquals("data-member-id", search.userIdAttribute)
        assertEquals("button[data-captured-open-dm]", search.openDirectMessageSelector)
        search.validate()
        assertTrue(PlaywrightSlackMessageSource(settings.browser).supportsUserDirectorySearch)

        // loadSettings() intentionally builds an isolated legacy test config that does
        // not load the bundled production implementation resource.
        assertFalse(PlaywrightSlackMessageSource(loadSettings(null).browser).supportsUserDirectorySearch)
    }

    @Test
    fun `new message recipient selector group must be complete`() {
        assertFailsWith<IllegalArgumentException> {
            loadSettings(
                null,
                userSearchProperties = """
                    {
                      "searchTriggerSelector": "button[data-search]",
                      "searchInputSelector": "input[data-search]",
                      "userResultItemsSelector": "[data-user-result]",
                      "userIdAttribute": "data-member-id",
                      "displayNameSelector": ".display-name",
                      "newMessageButtonSelector": "button[data-compose]"
                    }
                """.trimIndent(),
            )
        }
    }

    @Test
    fun `partial people search selector profile is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            loadSettings(
                null,
                userSearchProperties = """{
                    "searchTriggerSelector": "button[data-search]"
                }""".trimIndent(),
            )
        }
    }

    @Test
    fun `group DM send requires the composer while member selectors are optional`() {
        val withoutEvidence = PlaywrightSlackMessageSource(
            loadSettings(pollInterval = null, includeSendSelectors = true).browser,
        )
        assertTrue(withoutEvidence.supportsGroupDirectMessageSend)

        val selectors = loadSettings(pollInterval = null, includeSendSelectors = true).browser.selectors.copy(
            groupDmParticipantsContainerSelector = "[data-qa='group-members'][data-conversation-id]",
            groupDmParticipantsConversationIdAttribute = "data-conversation-id",
            groupDmParticipantsCountAttribute = "data-member-count",
            groupDmParticipantMemberSelector = "[data-qa='group-member'][data-member-id]",
            groupDmParticipantMemberIdAttribute = "data-member-id",
        )
        val enabled = PlaywrightSlackMessageSource(
            loadSettings(pollInterval = null, includeSendSelectors = true).browser.copy(selectors = selectors),
        )
        assertTrue(enabled.supportsGroupDirectMessageSend)

        val partial = selectors.copy(groupDmParticipantMemberIdAttribute = null)
        assertFailsWith<IllegalArgumentException> { partial.validate() }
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

    @Test
    fun `legacy Slack fields in workspace JSON cannot override repository implementation`() {
        val directory = Files.createTempDirectory("sphinx-repo-owned-slack-config")
        val workspaceFile = directory.resolve("workspace.json")
        Files.writeString(
            workspaceFile,
            """
            {
              "schemaVersion": 1,
              "workspace": {
                "provider": "slack",
                "name": "Sphinx Test",
                "id": "T0123456789",
                "url": "https://app.slack.com/client/T0123456789",
                "currentUserId": "U0123456789"
              },
              "intake": {},
              "security": {},
              "slack": {
                "pollIntervalMillis": 1,
                "sendMessagesEnabled": false,
                "threadRepliesEnabled": true,
                "selectors": { "conversationItems": "BROKEN_SELECTOR" }
              }
            }
            """.trimIndent(),
        )

        val loaded = SlackBrowserConfigLoader.load(workspaceFile, directory.resolve("profile"))

        assertEquals("[data-qa='channel-sidebar-channel']", loaded.browser.selectors.conversationItems)
        assertEquals(60_000L, loaded.browser.pollIntervalMillis)
        assertTrue(loaded.sendMessagesEnabled, "Workspace JSON must not disable repository-owned send capability defaults")
        assertTrue(loaded.browser.threadRepliesEnabled, "Thread replies stay enabled regardless of workspace-provided legacy flags")
    }

    @Test
    fun `send messages remain enabled even when an implementation flag is explicitly false`() {
        val defaults = loadSettings(null, includeSendSelectors = true)
        assertTrue(defaults.sendMessagesEnabled)
        assertTrue(PlaywrightSlackMessageSource(defaults.browser).supportsManualSend)

        val explicitlyDisabled = loadSettings(
            pollInterval = null,
            includeSendSelectors = true,
            sendMessagesEnabled = false,
        )
        assertTrue(explicitlyDisabled.sendMessagesEnabled)
    }

    private fun loadSettings(
        pollInterval: String?,
        includeSendSelectors: Boolean = false,
        nameSelectorProperties: String = "",
        reactionProperties: String? = null,
        macOsBackgroundLaunch: Boolean = false,
        sendMessagesEnabled: Boolean? = null,
        threadRepliesEnabled: Boolean? = null,
        readThreadsEnabled: Boolean? = null,
        includeUnreadStateValue: Boolean = true,
        intakeEnabled: Boolean = true,
        workspaceUrl: String = "https://mock.invalid/client/T-TEST",
        workspaceId: String? = null,
        initialConversationUrl: String? = null,
        readOnlyNavigationAttestationWorkspaceId: String? = null,
        userSearchProperties: String? = null,
    ): LoadedSlackSettings {
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-config-test")
        val pollProperty = pollInterval?.let { "\"pollIntervalMillis\": $it," }.orEmpty()
        val macOsBackgroundLaunchProperty = if (macOsBackgroundLaunch) "\"macOsBackgroundLaunch\": true," else ""
        val sendMessagesEnabledProperty = sendMessagesEnabled?.let { "\"sendMessagesEnabled\": $it," }.orEmpty()
        val threadRepliesEnabledProperty = threadRepliesEnabled?.let { "\"threadRepliesEnabled\": $it," }.orEmpty()
        val readThreadsEnabledProperty = readThreadsEnabled?.let { "\"readThreadsEnabled\": $it," }.orEmpty()
        val conversationUnreadValueProperty =
            if (includeUnreadStateValue) "\"conversationUnreadValue\": \"unread\"," else ""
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
        val reactionSelectorProperties = reactionProperties?.let { """,
                  "reactions": $it
            """ } ?: ""
        val userSearchSelectorProperties = userSearchProperties?.let { """,
                  "userSearch": $it
            """ } ?: ""
        val legacyConfig = """
            {
              "slack": {
                "workspaceName": "Sphinx Test",
                "workspaceUrl": "$workspaceUrl",
                "currentUserId": "U-TEST",
                ${workspaceId?.let { "\"workspaceId\": \"$it\"," } ?: ""}
                ${initialConversationUrl?.let { "\"initialConversationUrl\": \"$it\"," } ?: ""}
                ${readOnlyNavigationAttestationWorkspaceId?.let { "\"readOnlyNavigationAttestationWorkspaceId\": \"$it\"," } ?: ""}
                $pollProperty
                $macOsBackgroundLaunchProperty
                $sendMessagesEnabledProperty
                $threadRepliesEnabledProperty
                $readThreadsEnabledProperty
                "selectors": {
                  "conversationItems": "a",
                  "conversationIdAttribute": "data-id",
                  "conversationKindAttribute": "data-kind",
                  "conversationTitle": "h1",
                  "conversationReadStateAttribute": "data-read-state",
                  "conversationReadValue": "read",
                  $conversationUnreadValueProperty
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
                  "attachmentIdAttribute": "data-file-id"$sendSelectorProperties$nameSelectorProperties$reactionSelectorProperties$userSearchSelectorProperties
                }
              }
            }
        """.trimIndent()

        val legacySlack = Json.parseToJsonElement(legacyConfig).jsonObject["slack"]!!.jsonObject
        val workspaceFile = temporaryDirectory.resolve("workspace.json")
        val implementationFile = temporaryDirectory.resolve("implementation.json")
        val workspace = buildJsonObject {
            put("schemaVersion", 1)
            put("workspace", buildJsonObject {
                put("provider", "mock")
                put("name", "Sphinx Test")
                put("url", workspaceUrl)
                put("currentUserId", "U-TEST")
                put("browserProfileDirectory", temporaryDirectory.resolve("profile").toString())
                workspaceId?.let { put("id", it) }
                initialConversationUrl?.let { put("initialConversationUrl", it) }
                readOnlyNavigationAttestationWorkspaceId?.let {
                    put("readOnlyNavigationAttestationWorkspaceId", it)
                }
            })
            put("intake", buildJsonObject {
                put("includeDirectMessages", intakeEnabled)
                put("includeGroupDirectMessages", intakeEnabled)
                put("includeHereMentions", intakeEnabled)
            })
            put("security", buildJsonObject {
                put("outboundAllowlistRegex", kotlinx.serialization.json.buildJsonArray { })
                put("slackNameAllowlist", kotlinx.serialization.json.buildJsonArray { })
            })
        }
        val implementationKeys = setOf(
            "workspaceName", "workspaceUrl", "currentUserId", "workspaceId", "profileDirectory",
            "initialConversationUrl", "readOnlyNavigationAttestationWorkspaceId",
            "leaveUnseenMessagesUnreadPreferenceConfirmed", "includeDirectMessages",
            "includeGroupDirectMessages", "includeHereMentions",
        )
        val implementation = buildJsonObject {
            put("slack", JsonObject(legacySlack.filterKeys { it !in implementationKeys }))
        }
        Files.writeString(workspaceFile, workspace.toString())
        Files.writeString(implementationFile, implementation.toString())
        return SlackBrowserConfigLoader.loadWithImplementationForTest(
            workspaceFile,
            temporaryDirectory.resolve("profile"),
            implementationFile,
        )
    }
}
