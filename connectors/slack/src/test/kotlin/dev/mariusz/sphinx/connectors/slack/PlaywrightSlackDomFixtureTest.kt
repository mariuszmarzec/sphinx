package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import dev.mariusz.sphinx.application.NoOpSlackDiagnosticLogger
import dev.mariusz.sphinx.application.SlackDiagnosticEvent
import dev.mariusz.sphinx.application.SlackDiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaywrightSlackDomFixtureTest {
    @Test
    fun `people search indexes Enterprise Grid users with W-prefixed IDs`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-w-user-search-test")
        val fixture = temporaryDirectory.resolve("mock-workspace-with-w-prefixed-person.html")
        val peopleSearchMarkup = """
            <button type="button" data-user-search-trigger>Search people</button>
            <input type="text" data-user-search-input />
            <div data-search-autocomplete hidden>
              <div data-unreads-and-drafts>mmawsff02</div>
            </div>
            <button type="button" data-people-filter hidden>People</button>
            <div data-people-results hidden>
              <div data-user-search-result data-member-id="W0123ABCDE">
                <span class="display-name">MMA WSFF</span>
                <span class="real-name">M Mawsff</span>
                <span class="username">mmawsff02</span>
              </div>
            </div>
            <script>
              (() => {
              const searchInput = document.querySelector('[data-user-search-input]');
              const autocomplete = document.querySelector('[data-search-autocomplete]');
              const peopleFilter = document.querySelector('[data-people-filter]');
              const peopleResults = document.querySelector('[data-people-results]');
              searchInput.addEventListener('input', () => {
                const hasQuery = searchInput.value.trim().length > 0;
                autocomplete.hidden = !hasQuery;
                peopleResults.hidden = !hasQuery;
              });
              searchInput.addEventListener('keydown', event => {
                if (event.key === 'Enter') {
                  autocomplete.hidden = true;
                  peopleResults.hidden = true;
                }
              });
              })();
            </script>
        """.trimIndent()
        Files.writeString(fixture, original.replace("</body>", "$peopleSearchMarkup\n</body>"))

        val selectors = fixtureSelectors().copy(
            userSearch = SlackUserSearchDomSelectors(
                searchTriggerSelector = "button[data-user-search-trigger]",
                searchInputSelector = "input[data-user-search-input]",
                userResultItemsSelector = "[data-user-search-result]",
                userIdAttribute = "data-member-id",
                displayNameSelector = ".display-name",
                realNameSelector = ".real-name",
                usernameSelector = ".username",
            ),
        )
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                workspaceUrl = "https://mock.invalid/client/TMOCK123",
                workspaceId = "TMOCK123",
                selectors = selectors,
            ),
        )

        val entries = try {
            // Load the HTML fixture into the browser-owned mock page before querying its people UI.
            source.readSnapshotsNow()
            source.searchUsersNow("mmawsff02", "w-prefixed-user-search")
        } finally {
            source.close()
        }

        assertEquals(1, entries.size)
        assertEquals("W0123ABCDE", entries.single().userId)
        assertEquals("mmawsff02", entries.single().username)
        assertEquals("MMA WSFF", entries.single().displayName)
    }

    @Test
    fun `people search resolves the member ID from the suggestion ancestor`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-user-search-ancestor-test")
        val fixture = temporaryDirectory.resolve("mock-workspace-search-ancestor.html")
        val peopleSearchMarkup = """
            <button type="button" data-user-search-trigger>Search people</button>
            <input type="text" data-user-search-input />
            <div data-search-autocomplete hidden>
              <div data-unreads-and-drafts>mmawsff02</div>
            </div>
            <button type="button" data-people-filter hidden>People</button>
            <div id="people-search-results" hidden>
              <div role="option" class="member-suggestion">
                <div data-member-id="W0123ABCDE">
                  <span data-qa="member-entity__primary-name">
                    <span data-qa="member_name">mmawsff02</span>
                  </span>
                </div>
              </div>
              <div role="option" class="member-suggestion">
                <span data-qa="member_name">unresolved-name-without-provider-id</span>
              </div>
            </div>
            <script>
              (() => {
              const searchInput = document.querySelector('[data-user-search-input]');
              const autocomplete = document.querySelector('[data-search-autocomplete]');
              const peopleFilter = document.querySelector('[data-people-filter]');
              const peopleResults = document.querySelector('#people-search-results');
              searchInput.addEventListener('input', () => {
                const hasQuery = searchInput.value.trim().length > 0;
                autocomplete.hidden = !hasQuery;
                peopleResults.hidden = !hasQuery;
              });
              searchInput.addEventListener('keydown', event => {
                if (event.key === 'Enter') {
                  autocomplete.hidden = true;
                  peopleResults.hidden = true;
                }
              });
              })();
            </script>
        """.trimIndent()
        Files.writeString(fixture, original.replace("</body>", "$peopleSearchMarkup\n</body>"))

        val selectors = fixtureSelectors().copy(
            userSearch = SlackUserSearchDomSelectors(
                searchTriggerSelector = "button[data-user-search-trigger]",
                searchInputSelector = "input[data-user-search-input]",
                userResultItemsSelector = "#people-search-results [data-qa='member_name']",
                userIdAttribute = "data-member-id",
                displayNameSelector = "xpath=.",
            ),
        )
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                workspaceUrl = "https://mock.invalid/client/TMOCK123",
                workspaceId = "TMOCK123",
                selectors = selectors,
            ),
        )

        val entries = try {
            source.readSnapshotsNow()
            source.searchUsersNow("mmawsff02", "nested-slack-people-search")
        } finally {
            source.close()
        }

        assertEquals(1, entries.size)
        assertEquals("W0123ABCDE", entries.single().userId)
        assertEquals("mmawsff02", entries.single().displayName)
    }

    @Test
    fun `on demand MCP read scans snapshots without advancing the watcher cursor`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-read-only-scan-test")
        val cursorFile = temporaryDirectory.resolve("cursor.json")
        val scanResults = mutableListOf<Boolean>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(cursorFile = cursorFile),
            onScanSucceeded = { cursorPersisted -> scanResults += cursorPersisted },
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertTrue(snapshots.isNotEmpty())
        assertEquals(listOf(false), scanResults)
        assertFalse(Files.exists(cursorFile), "Read-only MCP scans must not create or advance the watch cursor")
    }

    @Test
    fun `configured data unread attribute reports unread conversation and filters unread messages`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val unreadChannel = original.replace(
            """data-sphinx="conversation" data-channel-id="C-MOCK-CHANNEL" data-channel-kind="channel"
       href="/client/T-MOCK/C-MOCK-CHANNEL" aria-current="page" data-unread="false"""",
            """data-sphinx="conversation" data-channel-id="C-MOCK-CHANNEL" data-channel-kind="channel"
       href="/client/T-MOCK/C-MOCK-CHANNEL" aria-current="page" data-unread="true"""",
        ).replace(
            """data-sphinx="conversation" data-channel-id="G-MOCK-GROUP" data-channel-kind="mpim"
       href="/client/T-MOCK/G-MOCK-GROUP" data-unread="false"""",
            """data-sphinx="conversation" data-channel-id="G-MOCK-GROUP" data-channel-kind="mpim"
       href="/client/T-MOCK/G-MOCK-GROUP"""",
        )
        assertTrue(unreadChannel != original, "The fixture must exercise the configured mock data-unread selector")
        val fixture = Files.createTempFile("sphinx-slack-explicit-unread", ".html")
        Files.writeString(fixture, unreadChannel)
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-explicit-unread-test")
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory)
        val source = PlaywrightSlackMessageSource(config)
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://mock.invalid/client/T-MOCK",
            currentUserId = "U-MARIUSZ",
            // This fixture verifies read-state behavior only; it does not exercise outbound sending.
            sendMessagesEnabled = false,
            threadContextSupported = true,
        )

        val unreadMessages: dev.mariusz.sphinx.domain.MessagePage
        val readStates: List<SlackConversationReadStateSnapshot>
        try {
            val result = connector.getRecentMessages(
                dev.mariusz.sphinx.domain.RecentMessagesQuery(
                    workspace = connector.workspaceReference,
                    operatorUser = connector.operatorReference,
                    page = dev.mariusz.sphinx.domain.MessagePageRequest(limit = 20),
                    unreadOnly = true,
                    refresh = true,
                ),
            )
            unreadMessages = (result as dev.mariusz.sphinx.domain.ConnectorResult.Success<dev.mariusz.sphinx.domain.MessagePage>).value
            readStates = (connector.readConversationReadStatesNow() as
                dev.mariusz.sphinx.domain.ConnectorResult.Success<List<SlackConversationReadStateSnapshot>>).value
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }

        assertTrue(connector.descriptor.capabilities.supports(dev.mariusz.sphinx.domain.ConnectorCapability.READ_UNREAD_STATE))
        // One unread root plus both captured thread replies are separate messages.
        assertEquals(3, unreadMessages.messages.size)
        assertEquals(
            setOf("C-MOCK-CHANNEL"),
            unreadMessages.messages.map { it.reference.conversation.id.value }.toSet(),
        )
        assertEquals(
            setOf(
                "1794852000.000100",
                "1794852050.000100",
                "1794852100.000100",
            ),
            unreadMessages.messages.map { it.reference.id.value }.toSet(),
        )
        assertTrue(
            unreadMessages.messages.all {
                it.conversationReadState == dev.mariusz.sphinx.domain.MessageReadState.UNREAD
            },
        )

        val stateById = readStates.associateBy { it.conversationId }
        assertEquals(SlackConversationReadState.UNREAD, stateById.getValue("C-MOCK-CHANNEL").readState)
        assertEquals(SlackConversationReadState.READ, stateById.getValue("D-MOCK-DM").readState)
        assertEquals(SlackConversationReadState.UNKNOWN, stateById.getValue("G-MOCK-GROUP").readState)
        assertFalse(Files.exists(config.cursorFile), "The passive read must never advance the watcher cursor")
    }

    @Test
    fun `starred sidebar conversations are retained and prioritized before the scan limit`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val starredHtml = original
            .replace(
                """data-channel-id="C-MOCK-CHANNEL" data-channel-kind="channel"""",
                """data-channel-id="C-MOCK-CHANNEL" data-channel-kind="channel" data-starred="false" data-section-id="SECTION-CHANNELS"""",
            )
            .replace(
                """data-channel-id="D-MOCK-DM" data-channel-kind="im"""",
                """data-channel-id="D-MOCK-DM" data-channel-kind="im" data-starred="false" data-section-id="SECTION-DMS"""",
            )
            .replace(
                """data-channel-id="G-MOCK-GROUP" data-channel-kind="mpim"""",
                """data-channel-id="G-MOCK-GROUP" data-channel-kind="mpim" data-starred="unknown" data-section-id="SECTION-GROUPS"""",
            )
            .replace(
                """data-channel-id="C-MOCK-FYI" data-channel-kind="channel"""",
                """data-channel-id="C-MOCK-FYI" data-channel-kind="channel" data-starred="true" data-section-id="SECTION-STARRED"""",
            )
        assertTrue(starredHtml != original, "The fixture must exercise the starred conversation attribute")

        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-starred-priority-test")
        val fixture = temporaryDirectory.resolve("starred-workspace.html")
        Files.writeString(fixture, starredHtml)
        val selectors = fixtureSelectors().copy(
            conversationStarredAttribute = "data-starred",
            conversationSectionIdAttribute = "data-section-id",
        )
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                selectors = selectors,
                maxConversationsPerCycle = 1,
            ),
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }

        assertTrue(snapshots.isNotEmpty())
        assertEquals(setOf("C-MOCK-FYI"), snapshots.map { it.conversationId }.toSet())
        assertTrue(snapshots.all { it.conversationIsStarred == true })
        assertTrue(snapshots.all { it.conversationSectionId == "SECTION-STARRED" })
        val mappedConversation = SlackMessageMapper("U-MARIUSZ").map(snapshots.first()).conversation
        assertEquals(true, mappedConversation.isStarred)
        assertEquals("SECTION-STARRED", mappedConversation.sectionId)
    }

    @Test
    fun `invalid sidebar section identifiers are omitted`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val malformedHtml = original.replace(
            """data-channel-id="C-MOCK-FYI" data-channel-kind="channel"""",
            """data-channel-id="C-MOCK-FYI" data-channel-kind="channel" data-starred="true" data-section-id="SECTION WITH SPACES"""",
        )
        assertTrue(malformedHtml != original)

        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-invalid-section-test")
        val fixture = temporaryDirectory.resolve("invalid-section.html")
        Files.writeString(fixture, malformedHtml)
        val selectors = fixtureSelectors().copy(
            conversationStarredAttribute = "data-starred",
            conversationSectionIdAttribute = "data-section-id",
        )
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                selectors = selectors,
                maxConversationsPerCycle = 1,
            ),
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }

        assertTrue(snapshots.isNotEmpty())
        assertEquals(setOf("C-MOCK-FYI"), snapshots.map { it.conversationId }.toSet())
        assertTrue(snapshots.all { it.conversationIsStarred == true })
        assertTrue(snapshots.all { it.conversationSectionId == null })
        assertEquals(
            null,
            SlackMessageMapper("U-MARIUSZ").map(snapshots.first()).conversation.sectionId,
        )
    }

    @Test
    fun `watcher restores the conversation that was active before its polling cycle`() = runBlocking {
        val baseFixture = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        )
        // This fixture variant behaves like a route-changing Slack SPA: clicks update
        // the URL hash, and the watcher must verify its route before restoring the operator's.
        val routeAwareFixtureText = baseFixture
            .replace(
                "currentConversation = link.dataset.channelId;",
                "currentConversation = link.dataset.channelId;\n        window.location.hash = '/client/T-MOCK/' + currentConversation;",
            )
            .replace("href=\"/client/T-MOCK/C-MOCK-CHANNEL\"", "")
            .replace("href=\"/client/T-MOCK/D-MOCK-DM\"", "")
            .replace("href=\"/client/T-MOCK/G-MOCK-GROUP\"", "")
            .replace("href=\"/client/T-MOCK/C-MOCK-FYI\"", "")
        assertTrue(routeAwareFixtureText != baseFixture)
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-watcher-route-restore-test")
        val fixture = temporaryDirectory.resolve("route-aware-workspace.html")
        Files.writeString(fixture, routeAwareFixtureText)
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            diagnostics = SlackDiagnosticLogger { diagnosticEvents += it },
        )

        try {
            // Initialize the mock page and fixture first; the first scan starts from about:blank.
            source.refreshNow { }
            source.setMockActiveConversationForTesting("D-MOCK-DM")
            val originalUrl = requireNotNull(source.currentPageUrlForTesting())
            assertTrue(originalUrl.endsWith("/client/T-MOCK/D-MOCK-DM"))

            // A watcher scan visits the other sidebar rows, but must return to the
            // exact conversation that was active when the scan began.
            source.refreshNow { }
            assertEquals(originalUrl, source.currentPageUrlForTesting())
            assertTrue(
                diagnosticEvents.any {
                    it.stage == "WATCHER_ACTIVE_ROUTE_RESTORATION" &&
                        it.outcome == "SUCCEEDED" &&
                        it.reasonCode == "ACTIVE_CONVERSATION_RESTORED" &&
                        it.expectedConversationId == "D-MOCK-DM" &&
                        it.actualConversationId == "D-MOCK-DM"
                },
                "The route restoration must be explicit and correlated in diagnostics",
            )
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }
    }

    @Test
    fun `source reports scan lifecycle and cursor persistence`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-health-callback-test")
        var scanStarts = 0
        val scanResults = mutableListOf<Boolean>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            onScanStarted = { scanStarts++ },
            onScanSucceeded = { cursorAdvanced -> scanResults += cursorAdvanced },
        )
        try {
            source.refreshNow { }
            source.refreshNow { }
        } finally {
            source.close()
        }

        assertEquals(2, scanStarts)
        assertEquals(listOf(true, false), scanResults)
    }


    @Test
    fun `source reconnects after the persistent browser session is closed without replaying the cursor`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-session-reconnect-test")
        val scanResults = mutableListOf<Boolean>()
        val diagnosticEvents = mutableListOf<SlackDiagnosticEvent>()
        val diagnosticLogger = SlackDiagnosticLogger { diagnosticEvents += it }
        val firstScanMessages = mutableListOf<SlackMessageSnapshot>()
        val afterReconnectMessages = mutableListOf<SlackMessageSnapshot>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            onScanSucceeded = { cursorPersisted -> scanResults += cursorPersisted },
            diagnostics = diagnosticLogger,
        )

        try {
            source.refreshNow { firstScanMessages += it }
            source.resetBrowserSession()
            source.refreshNow { afterReconnectMessages += it }
        } finally {
            source.close()
        }

        assertTrue(firstScanMessages.isNotEmpty(), "The initial browser session must collect the fixture baseline")
        assertTrue(scanResults.first(), "The initial scan must persist its cursor")
        assertEquals(2, scanResults.size)
        assertFalse(scanResults.last(), "A reconnect with no new messages must not rewrite the cursor")
        assertTrue(
            afterReconnectMessages.isEmpty(),
            "Reopening the persistent browser profile must not replay messages already covered by the cursor",
        )
        assertTrue(
            diagnosticEvents.any {
                it.stage == "BROWSER_SESSION_CREATE" &&
                    it.outcome == "SUCCEEDED" &&
                    it.reasonCode == "RECONNECTED"
            },
            "A browser context recovery must be explicit in the diagnostic trace",
        )
    }

    @Test
    fun `mock Slack DOM exposes conversation message mention thread and attachment context`() {
        val selectors = fixtureSelectors()
        selectors.validate()

        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)

                val conversations = page.locator(selectors.conversationItems)
                assertEquals(4, conversations.count())
                assertTrue(conversations.nth(0).getAttribute("href").orEmpty().endsWith("C-MOCK-CHANNEL"))
                assertEquals("channel", conversations.nth(0).getAttribute(selectors.conversationKindAttribute))
                assertTrue(conversations.nth(1).getAttribute("href").orEmpty().endsWith("D-MOCK-DM"))

                val messages = page.locator(selectors.messageContainers)
                assertEquals(4, messages.count())
                val message = messages.first()
                assertEquals("1794852000.000100", message.getAttribute(selectors.messageIdAttribute))
                assertEquals("U-ALICE", message.locator(selectors.senderIdSelector).getAttribute(selectors.senderIdAttribute))
                assertTrue(message.locator(selectors.messageText).innerText().contains("@here"))
                assertEquals(
                    setOf("U-MARIUSZ", "U-BOB"),
                    buildSet {
                        val mentions = message.locator(selectors.mentionTargetSelector!!)
                        repeat(mentions.count()) {
                            mentions.nth(it).getAttribute(selectors.mentionTargetAttribute!!)?.let(::add)
                        }
                    },
                )

                val thread = message.locator(selectors.threadMessageContainers!!)
                assertEquals(2, thread.count())
                assertEquals("U-BOB", thread.nth(0).locator(selectors.threadMessageSenderIdSelector!!)
                    .getAttribute(selectors.threadMessageSenderIdAttribute!!))
                assertTrue(thread.nth(1).locator(selectors.threadMessageTextSelector!!).innerText().contains("@Mariusz"))

                val attachment = message.locator(selectors.attachmentSelector!!)
                assertEquals(1, attachment.count())
                assertEquals("https://example.invalid/files/release-plan.pdf", attachment.first().getAttribute("href"))
                assertEquals("release-plan.pdf", attachment.first().locator(selectors.attachmentNameSelector!!).innerText())
                assertEquals(
                    "F-MOCK-RELEASE-PLAN",
                    attachment.first().getAttribute(selectors.attachmentIdAttribute!!),
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `Playwright source emits full DM and mention snapshots from mock Slack UI`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-playwright-test")
        val selectors = fixtureSelectors()
        val source = PlaywrightSlackMessageSource(
            config = PlaywrightSlackConfig(
                workspaceName = "Sphinx Mock",
                workspaceUrl = "https://mock.invalid/client/T-MOCK",
                currentUserId = "U-MARIUSZ",
                profileDirectory = temporaryDirectory.resolve("browser-profile"),
                cursorFile = temporaryDirectory.resolve("cursor.json"),
                selectors = selectors,
                mockFixturePath = fixture,
                emitExistingMessagesOnFirstScan = true,
                pollIntervalMillis = 60_000,
                headless = true,
            ),
        )

        val snapshots = try {
            runBlocking { source.observeSnapshots().take(6).toList() }
        } finally {
            source.close()
        }

        assertEquals(6, snapshots.size)
        val channel = snapshots.single { it.messageTs == "1794852000.000100" }
        assertEquals("U-ALICE", channel.senderId)
        assertEquals("F-MOCK-RELEASE-PLAN", channel.attachments.single().id)
        assertTrue(channel.text.contains("@here"))
        assertEquals(setOf("U-MARIUSZ", "U-BOB"), channel.mentionedUserIds)
        assertTrue(SlackMessageMapper("U-MARIUSZ").map(channel).mentionedCurrentUser)
        assertTrue(SlackMessageMapper("U-BOB").map(channel).mentionedCurrentUser)
        assertFalse(SlackMessageMapper("U-CHRIS").map(channel).mentionedCurrentUser)
        assertEquals(2, channel.threadMessages.size)
        assertEquals("U-BOB", channel.threadMessages.first().senderId)
        assertEquals("release-plan.pdf", channel.attachments.single().name)

        val threadReply = snapshots.single { it.messageTs == "1794852100.000100" }
        assertEquals("U-CHRIS", threadReply.senderId)
        assertEquals(setOf("U-MARIUSZ"), threadReply.mentionedUserIds)
        assertTrue(threadReply.text.contains("@Mariusz"))
        assertEquals("1794851900.000100", threadReply.threadRootTs)

        val dm = snapshots.single { it.messageTs == "1794852200.000100" }
        assertEquals("DIRECT_MESSAGE", dm.conversationKind.name)
        assertEquals("U-ALEX", dm.senderId)
        assertTrue(dm.text.contains("API migration"))

        val groupDm = snapshots.single { it.messageTs == "1794852300.000100" }
        assertEquals("GROUP_DIRECT_MESSAGE", groupDm.conversationKind.name)
        assertEquals("U-SAM", groupDm.senderId)
        assertTrue(groupDm.text.contains("launch checklist"))

        val fyi = snapshots.single { it.messageTs == "1794852350.000100" }
        assertEquals("PUBLIC_CHANNEL", fyi.conversationKind.name)
        assertEquals("C-MOCK-FYI", fyi.conversationId)
        assertEquals("#sphinx-fyi", fyi.conversationName)
        assertEquals("U-MARIUSZ", fyi.senderId)
        assertTrue(fyi.text.contains("FYI"))
        assertTrue(fyi.text.contains("Broadcast notice"))
        assertTrue(fyi.text.contains("No action required"))
    }

    @Test
    fun `poll interval defaults to sixty seconds and accepts inclusive bounds`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val selectors = fixtureSelectors()
        val defaults = PlaywrightSlackConfig(
            workspaceName = "Sphinx Mock",
            workspaceUrl = "https://mock.invalid/client/T-MOCK",
            currentUserId = "U-MARIUSZ",
            profileDirectory = Files.createTempDirectory("sphinx-slack-default-profile"),
            selectors = selectors,
            mockFixturePath = fixture,
        )
        assertEquals(60_000L, defaults.pollIntervalMillis)

        assertEquals(5_000L, fixtureConfig(fixture, 5_000L).pollIntervalMillis)
        assertEquals(3_600_000L, fixtureConfig(fixture, 3_600_000L).pollIntervalMillis)
    }

    @Test
    fun `poll interval rejects values outside the approved range`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        assertFailsWith<IllegalArgumentException> { fixtureConfig(fixture, 4_999L) }
        assertFailsWith<IllegalArgumentException> { fixtureConfig(fixture, 3_600_001L) }
    }

    @Test
    fun `manual refresh is immediate and waits for the active watcher scan`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-refresh-lock-test")
        val source = PlaywrightSlackMessageSource(
            fixtureConfig(fixture, 60_000L, temporaryDirectory),
        )
        val watcherFirstMessageStarted = CompletableDeferred<Unit>()
        val releaseWatcher = CompletableDeferred<Unit>()
        val watcher = launch {
            source.observeSnapshots().collect {
                if (!watcherFirstMessageStarted.isCompleted) {
                    watcherFirstMessageStarted.complete(Unit)
                    releaseWatcher.await()
                }
            }
        }
        try {
            watcherFirstMessageStarted.await()

            val manualRefresh = async { source.refreshNow { } }
            delay(100)
            assertFalse(
                manualRefresh.isCompleted,
                "An on-demand refresh must serialize behind the active watcher scan",
            )

            releaseWatcher.complete(Unit)
            manualRefresh.await()
        } finally {
            releaseWatcher.complete(Unit)
            watcher.cancelAndJoin()
            source.close()
        }
    }
    @Test
    fun `failed intake is retried and successful cursor survives source restart`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-cursor-recovery-test")
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory)

        val firstSource = PlaywrightSlackMessageSource(config)
        try {
            assertFailsWith<IllegalStateException> {
                firstSource.refreshNow { throw IllegalStateException("simulated inbox persistence failure") }
            }
        } finally {
            firstSource.close()
        }

        val recovered = mutableListOf<SlackMessageSnapshot>()
        val retrySource = PlaywrightSlackMessageSource(config)
        try {
            retrySource.refreshNow { recovered += it }
        } finally {
            retrySource.close()
        }
        assertEquals(6, recovered.size, "A failed callback must not advance the cursor")

        val afterRestart = mutableListOf<SlackMessageSnapshot>()
        val restartSource = PlaywrightSlackMessageSource(config)
        try {
            restartSource.refreshNow { afterRestart += it }
        } finally {
            restartSource.close()
        }
        assertTrue(afterRestart.isEmpty(), "A persisted cursor must prevent replay after restart")
    }


    @Test
    fun `offline mock supports group DM navigation reactions threads edits and deletion`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val networkRequests = mutableListOf<String>()
                page.onRequest { request -> networkRequests += request.url() }
                page.setContent(fixture)

                val conversations = page.locator("[data-sphinx='conversation']")
                assertEquals(4, conversations.count())
                conversations.nth(2).click()
                assertEquals("Alex and Sam", page.locator("[data-sphinx='conversation-title']").innerText())
                assertEquals("page", conversations.nth(2).getAttribute("aria-current"))
                val groupMessage = page.locator("[data-sphinx='message'][data-message-id='1794852300.000100']")
                assertEquals(null, groupMessage.getAttribute("hidden"))

                page.locator("[data-sphinx='mark-unread']").click()
                assertEquals("true", conversations.nth(2).getAttribute("data-unread"))
                assertEquals("Unread", page.locator("[data-sphinx='unread-status']").innerText())

                val channel = conversations.nth(0)
                channel.click()
                val firstMessage = page.locator("[data-sphinx='message'][data-message-id='1794852000.000100']")
                assertEquals("release-plan.pdf", firstMessage.locator("[data-sphinx='attachment-name']").innerText())

                val reaction = firstMessage.locator("[data-sphinx-action='reaction']")
                reaction.click()
                assertEquals("true", reaction.getAttribute("aria-pressed"))
                assertEquals("1", reaction.locator("[data-sphinx='reaction-count']").innerText())

                firstMessage.locator("[data-sphinx-action='edit']").last().click()
                firstMessage.locator("[data-sphinx='edit-input']").fill("Updated release plan")
                firstMessage.locator("[data-sphinx-action='save-edit']").click()
                assertTrue(firstMessage.locator("[data-sphinx='message-text']").innerText().contains("Updated release plan"))
                assertEquals("true", firstMessage.getAttribute("data-edited"))

                firstMessage.locator("[data-sphinx-action='reply']").click()
                val threadPane = page.locator("[data-sphinx='thread-pane']")
                assertEquals(null, threadPane.getAttribute("hidden"))
                assertEquals(2, threadPane.locator("[data-sphinx='thread-message']").count())
                page.locator("[data-sphinx='thread-reply-input']").fill("I will verify this in the mock thread.")
                page.locator("[data-sphinx='thread-reply-form'] button[type='submit']").click()
                assertEquals(3, threadPane.locator("[data-sphinx='thread-message']").count())

                conversations.nth(2).click()
                val group = page.locator("[data-sphinx='message'][data-message-id='1794852300.000100']")
                group.locator("[data-sphinx-action='delete']").last().click()
                assertEquals("true", group.getAttribute("data-deleted"))
                assertTrue(group.locator("[data-sphinx='message-text']").innerText().contains("deleted"))

                assertTrue(
                    networkRequests.isEmpty(),
                    "Offline mock navigation and modeled mutations must not issue network requests: $networkRequests",
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `offline mock supports FYI broadcast scenario distinguishing it from channel DM and group DM`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)

                val conversations = page.locator("[data-sphinx='conversation']")
                assertEquals(4, conversations.count())

                // FYI conversation is the 4th nav item and is a channel, not a DM.
                val fyiConversation = conversations.nth(3)
                assertEquals("#sphinx-fyi", fyiConversation.innerText())
                assertEquals("channel", fyiConversation.getAttribute("data-channel-kind"))
                assertEquals("C-MOCK-FYI", fyiConversation.getAttribute("data-channel-id"))

                fyiConversation.click()
                assertEquals("#sphinx-fyi", page.locator("[data-sphinx='conversation-title']").innerText())

                val fyiMessage = page.locator("[data-sphinx='message'][data-message-id='1794852350.000100']")
                assertEquals(null, fyiMessage.getAttribute("hidden"))
                assertTrue(fyiMessage.locator("[data-sphinx='message-text']").innerText().contains("FYI"))
                assertTrue(fyiMessage.locator("[data-sphinx='message-text']").innerText().contains("No action required"))

                // The FYI badge is a mock-only selector distinct from message text.
                assertEquals(1, fyiMessage.locator("[data-sphinx='fyi-badge']").count())
                assertEquals("FYI", fyiMessage.locator("[data-sphinx='fyi-badge']").innerText())

                // FYI is distinguishable from the channel, DM and group-DM messages.
                val channelMessage = page.locator("[data-sphinx='message'][data-message-id='1794852000.000100']")
                assertEquals(0, channelMessage.locator("[data-sphinx='fyi-badge']").count())
                val dmMessage = page.locator("[data-sphinx='message'][data-message-id='1794852200.000100']")
                assertEquals(0, dmMessage.locator("[data-sphinx='fyi-badge']").count())
                val groupMessage = page.locator("[data-sphinx='message'][data-message-id='1794852300.000100']")
                assertEquals(0, groupMessage.locator("[data-sphinx='fyi-badge']").count())

                // FYI messages support the same mock actions and reset cleanly.
                fyiMessage.locator("[data-sphinx-action='reaction']").click()
                assertEquals("true", fyiMessage.locator("[data-sphinx-action='reaction']").getAttribute("aria-pressed"))
                assertEquals("1", fyiMessage.locator("[data-sphinx='reaction-count']").innerText())

                fyiMessage.locator("[data-sphinx-action='edit']").click()
                fyiMessage.locator("[data-sphinx='edit-input']").fill("Updated broadcast notice")
                fyiMessage.locator("[data-sphinx-action='save-edit']").click()
                assertTrue(fyiMessage.locator("[data-sphinx='message-text']").innerText().contains("Updated broadcast notice"))
                assertEquals("true", fyiMessage.getAttribute("data-edited"))

                page.locator("[data-sphinx='reset']").click()
                assertEquals(
                    4,
                    page.locator("[data-sphinx='conversation']").count(),
                    "Reset must restore all conversations including the FYI channel",
                )
                assertEquals(
                    0,
                    page.locator("[data-sphinx='message'][data-edited='true']").count(),
                    "Reset must clear all edits including FYI edits",
                )
                fyiConversation.click()
                val resetFyiMessage = page.locator("[data-sphinx='message'][data-message-id='1794852350.000100']")
                assertEquals(
                    1,
                    resetFyiMessage.count(),
                )
                assertEquals(
                    1,
                    resetFyiMessage.locator("[data-sphinx='fyi-badge']").count(),
                    "Reset must restore the FYI badge on the FYI message",
                )
                assertTrue(
                    resetFyiMessage.locator("[data-sphinx='message-text']").innerText().contains("Broadcast notice"),
                    "Reset must restore the original FYI broadcast text",
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `offline mock supports history paging burst deduplication and reset`() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(fixture)
                val messageSelector = "[data-sphinx='message'][data-conversation-id='C-MOCK-CHANNEL']"
                val initialCount = page.locator(messageSelector).count()
                assertEquals(1, initialCount)

                page.locator("[data-sphinx='load-older']").click()
                assertEquals(initialCount + 1, page.locator(messageSelector).count())
                assertTrue(page.locator("[data-sphinx='history-state']").innerText().contains("mock-cursor-1"))

                val requestId = "same-request"
                page.locator("[data-sphinx='request-id']").fill(requestId)
                page.locator("[data-sphinx='composer-input']").fill("A deduplicated mock message")
                page.locator("[data-sphinx='compose-form'] button[type='submit']").click()
                page.locator("[data-sphinx='composer-input']").fill("A duplicate retry")
                page.locator("[data-sphinx='compose-form'] button[type='submit']").click()
                assertEquals(
                    1,
                    page.locator("[data-sphinx='message'][data-request-id='$requestId']").count(),
                )

                page.locator("[data-sphinx='burst']").click()
                assertEquals(3, page.locator("[data-sphinx='message'][data-request-id^='burst-']").count())

                page.locator("[data-sphinx='mark-unread']").click()
                assertEquals(
                    "true",
                    page.locator("[data-sphinx='conversation'][data-channel-id='C-MOCK-CHANNEL']").getAttribute("data-unread"),
                )
                page.locator("[data-sphinx='reset']").click()
                assertEquals(
                    setOf("false"),
                    buildSet {
                        val links = page.locator("[data-sphinx='conversation']")
                        repeat(links.count()) {
                            add(requireNotNull(links.nth(it).getAttribute("data-unread")))
                        }
                    },
                    "Reset must restore a deterministic READ baseline for every mock conversation",
                )
                assertEquals(initialCount, page.locator(messageSelector).count())
                assertEquals(0, page.locator("[data-sphinx='message'][data-request-id]").count())
                assertEquals(0, page.locator("[data-sphinx='message'][data-page='older']").count())
                assertEquals("Newest messages loaded", page.locator("[data-sphinx='history-state']").innerText())
                assertEquals("Read", page.locator("[data-sphinx='unread-status']").innerText())
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun `source clicks real Slack sidebar divs and only reads verified same-workspace routes`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-real-sidebar.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-real-sidebar-navigation-test")
        val selectors = fixtureSelectors().copy(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationReadStateAttribute = "data-sphinx-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
        )
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
            workspaceUrl = "https://mock.invalid/client/TMOCK123",
            selectors = selectors,
            navigationTimeoutMillis = 500.0,
        )
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = config,
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        val (snapshots, conversationStates) = try {
            val messages = source.readSnapshotsNow()
            messages to source.readConversationReadStatesNow()
        } finally {
            source.close()
        }

        assertTrue(source.supportsConversationReadState)
        assertEquals(2, snapshots.size)
        assertEquals(setOf("CMOCK123", "DMOCK123"), snapshots.map { it.conversationId }.toSet())
        assertEquals(
            SlackConversationReadState.READ,
            snapshots.single { it.conversationId == "CMOCK123" }.conversationReadState,
        )
        assertEquals(
            SlackConversationReadState.READ,
            snapshots.single { it.conversationId == "DMOCK123" }.conversationReadState,
        )
        val statesByConversation = conversationStates.associateBy { it.conversationId }
        assertEquals(SlackConversationReadState.UNREAD, statesByConversation.getValue("GUNREAD1").readState)
        assertEquals(SlackConversationReadState.UNKNOWN, statesByConversation.getValue("DUNREAD2").readState)
        assertEquals(SlackConversationReadState.UNKNOWN, statesByConversation.getValue("DUNREAD3").readState)
        assertEquals(SlackConversationReadState.UNKNOWN, statesByConversation.getValue("DUNKNOWN4").readState)
        assertEquals(
            setOf("GUNREAD1"),
            conversationStates.filter { it.readState == SlackConversationReadState.UNREAD }
                .map { it.conversationId }.toSet(),
            "Generic unread-looking decorations are not user-facing unread evidence",
        )
        assertEquals("Channel message", snapshots.single { it.conversationId == "CMOCK123" }.text)
        assertEquals("Direct message", snapshots.single { it.conversationId == "DMOCK123" }.text)
        assertFalse(
            snapshots.any { it.conversationId in setOf("GUNREAD1", "DUNREAD2", "DUNREAD3", "DUNKNOWN4") },
            "Unread markers and conversations without positive READ evidence must prevent navigation",
        )
        assertFalse(
            snapshots.any { it.conversationId == "DOTHER99" },
            "A click that lands in a different workspace must not be read",
        )
        assertFalse(
            snapshots.any { it.conversationId == "DMISMATCH" },
            "A click that lands on a different conversation in the same workspace must not be read",
        )
        assertTrue(
            events.any {
                it.stage == "CONVERSATION_NAVIGATION" &&
                    it.outcome == "BLOCKED" &&
                    it.reasonCode == "ROUTE_WORKSPACE_MISMATCH" &&
                    it.expectedWorkspaceId == "TMOCK123" &&
                    it.actualWorkspaceId == "TOTHER999" &&
                    it.expectedConversationId == "DOTHER99" &&
                    it.actualConversationId == "DOTHER99"
            },
            "Wrong-workspace route must expose validated expected/actual identities only",
        )
        assertTrue(
            events.any {
                it.stage == "CONVERSATION_NAVIGATION" &&
                    it.outcome == "BLOCKED" &&
                    it.reasonCode == "ROUTE_CONVERSATION_MISMATCH" &&
                    it.expectedWorkspaceId == "TMOCK123" &&
                    it.actualWorkspaceId == "TMOCK123" &&
                    it.expectedConversationId == "DMISMATCH" &&
                    it.actualConversationId == "DWRONG99"
            },
            "Wrong same-workspace route must be observable without recording its URL",
        )
        assertFalse(Files.exists(config.cursorFile), "Read-only navigation must not advance the watcher cursor")
    }

    @Test
    fun `conflicting duplicate sidebar read states remain unknown`() = runBlocking {
        val originalFixture = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-real-sidebar.html")).toURI()),
        )
        val duplicateRow = """
            <div role="treeitem" data-qa="virtual-list-item" id="CMOCK123-DUP" data-item-key="CMOCK123-DUP">
              <div data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="CMOCK123"
                   data-qa-channel-sidebar-channel-type="channel"
                   data-sphinx-read-state="unread"
                   data-route="#/client/TMOCK123/CMOCK123">conflicting duplicate</div>
            </div>
        """.trimIndent()
        val fixture = Files.createTempFile("sphinx-slack-conflicting-read-state", ".html")
        Files.writeString(fixture, originalFixture.replace("</nav>", "$duplicateRow\n</nav>"))

        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-conflicting-read-state-test")
        val selectors = fixtureSelectors().copy(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationReadStateAttribute = "data-sphinx-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
        )
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
            workspaceUrl = "https://mock.invalid/client/TMOCK123",
            selectors = selectors,
        )
        val source = PlaywrightSlackMessageSource(config)
        val states = try {
            source.readSnapshotsNow()
            source.readConversationReadStatesNow()
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }

        assertEquals(
            SlackConversationReadState.UNKNOWN,
            states.single { it.conversationId == "CMOCK123" }.readState,
        )
        assertFalse(Files.exists(config.cursorFile), "The read-state inspection must not advance the watcher cursor")
    }

    @Test
    fun `configuration rejects a conversation permalink as workspace URL`() {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        assertFailsWith<IllegalArgumentException> {
            fixtureConfig(fixture, 60_000L).copy(
                workspaceUrl = "https://mock.invalid/client/T-MOCK/C-MOCK-CHANNEL",
            )
        }
    }

    @Test
    fun `source does not navigate even read conversations without preference confirmation`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-real-sidebar.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-navigation-disabled-test")
        val selectors = fixtureSelectors().copy(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationReadStateAttribute = "data-sphinx-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
        )
        val config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
            workspaceUrl = "https://mock.invalid/client/TMOCK123",
            selectors = selectors,
            leaveUnseenMessagesUnreadPreferenceConfirmed = false,
        )
        val source = PlaywrightSlackMessageSource(config)

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertTrue(snapshots.isEmpty(), "Navigation must remain disabled without explicit preference confirmation")
        assertFalse(Files.exists(config.cursorFile), "A passive MCP read must not advance the watcher cursor")
    }

    @Test
    fun `mock Playwright scan emits one privacy-safe correlated diagnostic trace`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-diagnostic-trace-test")
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertTrue(snapshots.isNotEmpty())
        assertEquals(setOf("MOCK"), snapshots.map { it.sourceMode }.toSet())
        val traceIds = snapshots.mapNotNull { it.traceId }.toSet()
        assertEquals(1, traceIds.size, "All messages from one scan share one trace id")
        val traceId = traceIds.single()
        val traceEvents = events.filter { it.traceId == traceId }
        assertTrue(traceEvents.isNotEmpty())
        assertTrue(traceEvents.any { it.stage == "OBSERVATION_SCAN_STARTED" })
        assertTrue(traceEvents.any { it.stage == "MOCK_FIXTURE_LOADED" })
        assertTrue(traceEvents.any { it.stage == "CONVERSATION_CANDIDATES_DISCOVERED" })
        assertTrue(traceEvents.any { it.stage == "CONVERSATION_NAVIGATION" && it.outcome == "SUCCEEDED" })
        assertTrue(traceEvents.any { it.stage == "MESSAGE_PARSED" })
        assertEquals(
            true,
            traceEvents.single { it.stage == "MESSAGE_PARSED" && it.conversationId == "C-MOCK-CHANNEL" }.hasHereMention,
        )
        assertEquals(
            false,
            traceEvents.single { it.stage == "MESSAGE_PARSED" && it.conversationId == "C-MOCK-FYI" }.hasHereMention,
        )
        assertTrue(traceEvents.any { it.stage == "SCAN_DOM_PARSED" })
        assertTrue(traceEvents.any { it.stage == "OBSERVATION_SCAN_COMPLETED" })
        assertTrue(traceEvents.all { it.sourceMode == "MOCK" })
        assertFalse(
            traceEvents.toString().contains("Please review the release plan"),
            "Diagnostics must not contain the message body",
        )
        assertFalse(
            traceEvents.toString().contains("Alice Example"),
            "Diagnostics must not contain sender display names",
        )
    }

    @Test
    fun `conversation message window limit is surfaced as partial scan diagnostic`() = runBlocking {
        val originalFixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-message-window-test")
        val originalHtml = Files.readString(originalFixture)
        val additionalMessage = """
            <article data-sphinx="message" data-conversation-id="C-MOCK-CHANNEL"
                     data-message-id="1794852060.000100" data-thread-root="1794851900.000100">
              <div data-sphinx="sender" data-user-id="U-ALICE">
                <span data-sphinx="sender-name">Alice Example</span>
              </div>
              <time data-sphinx="timestamp" datetime="2026-11-16T18:01:00Z"></time>
              <div data-sphinx="message-text">Second fixture message for truncation coverage.</div>
              <a data-sphinx="permalink" href="https://example.invalid/slack/mock/p1794852060000100">Open second message</a>
              <div data-sphinx="thread-context">Additional thread context</div>
            </article>
        """.trimIndent()
        val fixture = temporaryDirectory.resolve("mock-workspace-with-extra-message.html")
        check("</body>" in originalHtml) { "Mock workspace fixture is missing its body close tag." }
        Files.writeString(
            fixture,
            originalHtml.replace("</body>", "$additionalMessage\n</body>"),
        )
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                maxMessagesPerConversation = 1,
            ),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        val truncation = events.single {
            it.stage == "CONVERSATION_MESSAGE_WINDOW_LIMIT" &&
                it.conversationId == "C-MOCK-CHANNEL"
        }
        assertEquals("PARTIAL", truncation.outcome)
        assertEquals("MAX_MESSAGES_PER_CONVERSATION", truncation.reasonCode)
        assertTrue((truncation.messageCount ?: 0) > 1)
    }

    @Test
    fun `missing conversation selector is diagnosed without navigating`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-missing-selector-test")
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                selectors = fixtureSelectors().copy(conversationItems = "[data-sphinx='missing-conversation']"),
            ),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        var failed = false
        try {
            source.readSnapshotsNow()
        } catch (_: IllegalStateException) {
            failed = true
        } finally {
            source.close()
        }
        assertTrue(failed, "A missing configured selector must fail the scan")

        assertTrue(
            events.any {
                it.stage == "CONVERSATION_CANDIDATES_DISCOVERED" &&
                    it.outcome == "FAILED" &&
                    it.reasonCode == "NO_MATCHING_ROWS"
            },
        )
    }

    @Test
    fun `ambiguous stable conversation selector fails closed`() = runBlocking {
        val original = requireNotNull(
            javaClass.getResourceAsStream("/slack/mock-workspace.html"),
        ).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val duplicateRow = """
            <a data-sphinx="conversation" data-channel-id="C-MOCK-CHANNEL" data-channel-kind="channel"
               href="/client/T-MOCK/C-MOCK-CHANNEL" data-unread="false">Duplicate channel row</a>
        """.trimIndent()
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-ambiguous-selector-test")
        val fixture = temporaryDirectory.resolve("ambiguous-workspace.html")
        Files.writeString(fixture, original.replace("</nav>", "$duplicateRow\n</nav>"))
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        val snapshots = try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertFalse(
            snapshots.any { it.conversationId == "C-MOCK-CHANNEL" },
            "A duplicated stable ID must never select the first matching row",
        )
        assertTrue(
            events.any {
                it.stage == "CONVERSATION_CANDIDATE_SKIPPED" &&
                    it.conversationId == "C-MOCK-CHANNEL" &&
                    it.reasonCode == "AMBIGUOUS_CONVERSATION_SELECTOR"
            },
        )
    }

    @Test
    fun `conversation scan limit is explicitly reported as partial`() = runBlocking {
        val fixture = Path.of(
            requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI(),
        )
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-partial-scan-test")
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                maxConversationsPerCycle = 1,
            ),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        val partial = events.single {
            it.stage == "CONVERSATION_SCAN_LIMIT" && it.outcome == "PARTIAL"
        }
        assertEquals("MAX_CONVERSATIONS_PER_CYCLE", partial.reasonCode)
        assertTrue(requireNotNull(partial.conversationCount) > requireNotNull(partial.messageCount))
        assertEquals(1, partial.messageCount)
    }

    @Test
    fun `navigation timeout emits a distinct diagnostic reason`() = runBlocking {
        val original = requireNotNull(
            javaClass.getResourceAsStream("/slack/mock-real-sidebar.html"),
        ).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val fixtureHtml = original.replace(
            "window.location.hash = row.getAttribute(\"data-route\");",
            "window.location.hash = \"#/client/TMOCK123/NOT-THE-TARGET\";",
        )
        assertTrue(fixtureHtml != original, "The timeout fixture must suppress the expected route transition")
        val temporaryDirectory = Files.createTempDirectory("sphinx-slack-navigation-timeout-test")
        val fixture = temporaryDirectory.resolve("timeout-workspace.html")
        Files.writeString(fixture, fixtureHtml)
        val selectors = fixtureSelectors().copy(
            conversationItems = "[data-qa='channel-sidebar-channel']",
            conversationIdAttribute = "data-qa-channel-sidebar-channel-id",
            conversationKindAttribute = "data-qa-channel-sidebar-channel-type",
            conversationReadStateAttribute = "data-sphinx-read-state",
            conversationReadValue = "read",
            conversationUnreadValue = "unread",
        )
        val events = mutableListOf<SlackDiagnosticEvent>()
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, temporaryDirectory).copy(
                workspaceUrl = "https://mock.invalid/client/TMOCK123",
                selectors = selectors,
                // Keep the click itself reliable under loaded CI runners; the fixture
                // still suppresses the expected route so the diagnostic timeout path
                // is exercised after the click completes.
                navigationTimeoutMillis = 1_000.0,
            ),
            diagnostics = SlackDiagnosticLogger { events += it },
        )

        try {
            source.readSnapshotsNow()
        } finally {
            source.close()
        }

        assertTrue(
            events.any {
                it.stage == "CONVERSATION_NAVIGATION" &&
                    it.outcome == "FAILED" &&
                    it.reasonCode == "NAVIGATION_TIMEOUT"
            },
        )
    }

    @Test
    fun `DOM supplied conversation and message IDs are validated before diagnostics`() = runBlocking {
        val original = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        suspend fun scan(fixtureHtml: String): List<SlackDiagnosticEvent> {
            val directory = Files.createTempDirectory("sphinx-slack-invalid-dom-id-test")
            val fixture = directory.resolve("invalid-id-workspace.html")
            Files.writeString(fixture, fixtureHtml)
            val events = mutableListOf<SlackDiagnosticEvent>()
            val source = PlaywrightSlackMessageSource(
                config = fixtureConfig(fixture, 60_000L, directory),
                diagnostics = SlackDiagnosticLogger { events += it },
            )
            try {
                source.readSnapshotsNow()
            } finally {
                source.close()
            }
            return events
        }

        val textLikeConversationId = "Alice Example - confidential message body"
        val textLikeConversationFixture = original.replace(
            "data-channel-id=\"C-MOCK-CHANNEL\"",
            "data-channel-id=\"$textLikeConversationId\"",
        )
        assertTrue(textLikeConversationFixture != original)
        val textLikeConversationEvents = scan(textLikeConversationFixture)
        assertTrue(textLikeConversationEvents.any { it.reasonCode == "INVALID_CONVERSATION_ID" })
        assertFalse(textLikeConversationEvents.toString().contains(textLikeConversationId))

        val overlongConversationId = "C" + "A".repeat(40)
        val overlongConversationFixture = original.replace(
            "data-channel-id=\"C-MOCK-CHANNEL\"",
            "data-channel-id=\"$overlongConversationId\"",
        )
        val overlongConversationEvents = scan(overlongConversationFixture)
        assertTrue(overlongConversationEvents.any { it.reasonCode == "INVALID_CONVERSATION_ID" })
        assertFalse(overlongConversationEvents.toString().contains(overlongConversationId))

        val textLikeMessageId = "Alice Example: confidential message body"
        val textLikeMessageFixture = original.replace(
            "data-message-id=\"1794852000.000100\"",
            "data-message-id=\"$textLikeMessageId\"",
        )
        val textLikeMessageEvents = scan(textLikeMessageFixture)
        assertTrue(textLikeMessageEvents.any { it.reasonCode == "INVALID_MESSAGE_ID" })
        assertFalse(textLikeMessageEvents.toString().contains(textLikeMessageId))

        val overlongMessageId = "1794852000." + "0".repeat(100)
        val overlongMessageFixture = original.replace(
            "data-message-id=\"1794852000.000100\"",
            "data-message-id=\"$overlongMessageId\"",
        )
        val overlongMessageEvents = scan(overlongMessageFixture)
        assertTrue(overlongMessageEvents.any { it.reasonCode == "INVALID_MESSAGE_ID" })
        assertFalse(overlongMessageEvents.toString().contains(overlongMessageId))

        // Thread reply ID validation (defensive boundary at readThreadMessages + SlackIntakeService)
        val textLikeThreadReplyId = "Bob Example: I will review the deployment section"
        val textLikeThreadReplyFixture = original.replace(
            "data-thread-message-id=\"1794852050.000100\"",
            "data-thread-message-id=\"$textLikeThreadReplyId\"",
        )
        assertTrue(textLikeThreadReplyFixture != original)
        val textLikeThreadReplyEvents = scan(textLikeThreadReplyFixture)
        // Text-like thread reply IDs should be skipped silently (not in diagnostics)
        assertFalse(textLikeThreadReplyEvents.toString().contains(textLikeThreadReplyId))
        // The valid root message must still produce its exact MESSAGE_PARSED diagnostic
        // and no diagnostic may carry the injected (invalid) reply ID.
        assertTrue(
            textLikeThreadReplyEvents.any {
                it.stage == "MESSAGE_PARSED" && it.messageId == "1794852000.000100"
            },
        )
        assertTrue(textLikeThreadReplyEvents.none { it.messageId == textLikeThreadReplyId })

        val overlongThreadReplyId = "1794852050." + "0".repeat(100)
        val overlongThreadReplyFixture = original.replace(
            "data-thread-message-id=\"1794852050.000100\"",
            "data-thread-message-id=\"$overlongThreadReplyId\"",
        )
        val overlongThreadReplyEvents = scan(overlongThreadReplyFixture)
        assertFalse(overlongThreadReplyEvents.toString().contains(overlongThreadReplyId))
        // The valid root message must still produce its exact MESSAGE_PARSED diagnostic
        // and no diagnostic may carry the injected (invalid) reply ID.
        assertTrue(
            overlongThreadReplyEvents.any {
                it.stage == "MESSAGE_PARSED" && it.messageId == "1794852000.000100"
            },
        )
        assertTrue(overlongThreadReplyEvents.none { it.messageId == overlongThreadReplyId })

        // Verify thread replies are correctly filtered in snapshots (not just diagnostics)
        suspend fun scanSnapshots(fixtureHtml: String): List<SlackMessageSnapshot> {
            val directory = Files.createTempDirectory("sphinx-slack-thread-reply-test")
            val fixture = directory.resolve("thread-reply-workspace.html")
            Files.writeString(fixture, fixtureHtml)
            val source = PlaywrightSlackMessageSource(
                config = fixtureConfig(fixture, 60_000L, directory),
                diagnostics = NoOpSlackDiagnosticLogger,
            )
            try {
                return source.readSnapshotsNow()
            } finally {
                source.close()
            }
        }

        val validThreadRepliesSnapshot = scanSnapshots(original)
        val rootMessage = validThreadRepliesSnapshot.find { it.messageTs == "1794852000.000100" }
        assertNotNull(rootMessage)
        assertEquals(2, rootMessage.threadMessages.size)
        assertTrue(rootMessage.threadMessages.any { it.messageId == "1794852050.000100" })
        assertTrue(rootMessage.threadMessages.any { it.messageId == "1794852100.000100" })

        val textLikeThreadRepliesSnapshot = scanSnapshots(textLikeThreadReplyFixture)
        val textLikeRootMessage = textLikeThreadRepliesSnapshot.find { it.messageTs == "1794852000.000100" }
        assertNotNull(textLikeRootMessage)
        // Invalid thread reply should be filtered out, only valid one remains
        assertEquals(1, textLikeRootMessage.threadMessages.size)
        assertTrue(textLikeRootMessage.threadMessages.any { it.messageId == "1794852100.000100" })
        assertFalse(textLikeRootMessage.threadMessages.any { it.messageId == textLikeThreadReplyId })

        val overlongThreadRepliesSnapshot = scanSnapshots(overlongThreadReplyFixture)
        val overlongRootMessage = overlongThreadRepliesSnapshot.find { it.messageTs == "1794852000.000100" }
        assertNotNull(overlongRootMessage)
        assertEquals(1, overlongRootMessage.threadMessages.size)
        assertTrue(overlongRootMessage.threadMessages.any { it.messageId == "1794852100.000100" })
        assertFalse(overlongRootMessage.threadMessages.any { it.messageId == overlongThreadReplyId })
    }

    @Test
    fun `watcher only initializes a newly claimed blank tab and never forces auth redirects back to Slack`() {
        val directory = Files.createTempDirectory("sphinx-slack-watcher-initial-navigation-test")
        val config = PlaywrightSlackConfig(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T1234567",
            currentUserId = "U-MARIUSZ",
            profileDirectory = directory.resolve("browser-profile"),
            selectors = fixtureSelectors(),
            workspaceId = "T1234567",
            headless = true,
        )
        val source = PlaywrightSlackMessageSource(config)
        try {
            assertTrue(source.shouldNavigateToWorkspace("about:blank"))
            assertFalse(source.shouldNavigateToWorkspace("https://slack.com/signin"))
            assertFalse(source.shouldNavigateToWorkspace("https://app.slack.com/client/T1234567"))
            assertFalse(source.shouldNavigateToWorkspace("https://app.slack.com/client/T1234567/C12345678"))
            assertFalse(source.shouldNavigateToWorkspace("https://example.com/"))
        } finally {
            source.close()
        }
    }

    @Test
    fun watcherPageSelectionOnlyReusesItsOwnMarkedTab() {
        val directory = Files.createTempDirectory("sphinx-slack-watcher-page-selection-test")
        val config = PlaywrightSlackConfig(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T1234567",
            currentUserId = "U-MARIUSZ",
            profileDirectory = directory.resolve("browser-profile"),
            selectors = fixtureSelectors(),
            workspaceId = "T1234567",
            headless = true,
        )
        val source = PlaywrightSlackMessageSource(config)
        try {
            val marker = "sphinx-slack-watcher:T1234567"
            assertEquals(null, source.selectWatcherPageIndex(listOf(
                "operator-slack-tab", "another-tab", null,
            )))
            assertEquals(1, source.selectWatcherPageIndex(listOf(
                "operator-slack-tab", marker, "another-tab",
            )))
            assertEquals(0, source.selectWatcherPageIndex(listOf(marker, "operator-slack-tab")))
        } finally {
            source.close()
        }
    }

    @Test
    fun `popup storm during repeated watcher scans does not grow the persistent context pages`() = runBlocking {
        val original = Files.readString(
            Path.of(requireNotNull(javaClass.getResource("/slack/mock-workspace.html")).toURI()),
        ).replace("\r\n", "\n")
        val popupFixture = original
            .replace(
                """href="/client/T-MOCK/C-MOCK-CHANNEL" """,
                """onclick="window.open('about:blank', '_blank')" """,
            )
            .replace(
                """href="/client/T-MOCK/D-MOCK-DM" """,
                """onclick="window.open('about:blank', '_blank')" """,
            )
            .replace(
                """href="/client/T-MOCK/G-MOCK-GROUP" """,
                """onclick="window.open('about:blank', '_blank')" """,
            )
            .replace(
                """href="/client/T-MOCK/C-MOCK-FYI" """,
                """onclick="window.open('about:blank', '_blank')" """,
            )
        assertFalse(
            popupFixture == original,
            "The popup fixture must replace each conversation href with a popup-producing click",
        )
        val fixture = Files.createTempFile("sphinx-slack-popup-storm", ".html")
        Files.writeString(fixture, popupFixture)
        val directory = Files.createTempDirectory("sphinx-slack-popup-storm-test")
        val events = mutableListOf<SlackDiagnosticEvent>()
        val diagnostics = SlackDiagnosticLogger { events += it }
        val source = PlaywrightSlackMessageSource(
            config = fixtureConfig(fixture, 60_000L, directory).copy(
                navigationTimeoutMillis = 300.0,
                maxConversationsPerCycle = 4,
            ),
            diagnostics = diagnostics,
        )

        try {
            repeat(3) { cycle ->
                source.readSnapshotsNow()
                assertEquals(
                    1,
                    source.currentBrowserPageCountForTesting(),
                    "Watcher cycle ${cycle + 1} must reuse its single managed page and close scan popups",
                )
            }

            val closedPopups = events.count {
                it.stage == "BROWSER_POPUP" &&
                    it.outcome == "BLOCKED" &&
                    it.reasonCode == "UNEXPECTED_POPUP_CLOSED"
            }
            assertTrue(
                closedPopups >= 8,
                "Repeated fixture scans should create and close a popup storm; observed $closedPopups closed popups",
            )
        } finally {
            source.close()
            Files.deleteIfExists(fixture)
        }
    }

    @Test
    fun `unexpected pages are closed only while the watcher is scanning`() {
        val directory = Files.createTempDirectory("sphinx-slack-popup-policy-test")
        val config = PlaywrightSlackConfig(
            workspaceName = "Sphinx Lab",
            workspaceUrl = "https://app.slack.com/client/T1234567",
            currentUserId = "U-MARIUSZ",
            profileDirectory = directory.resolve("browser-profile"),
            selectors = fixtureSelectors(),
            workspaceId = "T1234567",
            headless = true,
        )
        val source = PlaywrightSlackMessageSource(config)
        try {
            assertFalse(source.shouldCloseUnexpectedPopup(scanActive = false, isManagedPopup = true))
            assertFalse(source.shouldCloseUnexpectedPopup(scanActive = true, isManagedPopup = false))
            assertTrue(source.shouldCloseUnexpectedPopup(scanActive = true, isManagedPopup = true))
        } finally {
            source.close()
        }
    }

    @Test
    fun offlineMockSupportsSearchAutocompleteResultsAndAttachmentFiltersWithoutNetwork() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val networkRequests = mutableListOf<String>()
                page.onRequest { request -> networkRequests += request.url() }
                page.setContent(fixture)

                val searchInput = page.locator("[data-sphinx='search-input']")
                val autocomplete = page.locator("[data-sphinx='search-autocomplete']")
                val results = page.locator("[data-sphinx='search-results']")
                searchInput.fill("release")
                assertTrue(autocomplete.isVisible())
                page.locator("[data-sphinx='search-submit']").click()

                assertTrue(results.isVisible())
                assertEquals("1 results", page.locator("[data-sphinx='search-result-count']").innerText())
                assertTrue(page.locator("[data-sphinx='search-result-list']").innerText().contains("release plan"))

                page.locator("[data-sphinx='search-filter-toggle']").click()
                assertTrue(page.locator("[data-sphinx='search-filter-panel']").isVisible())
                page.locator("[data-sphinx='search-attachments-only']").check()
                searchInput.fill("API")
                page.locator("[data-sphinx='search-submit']").click()
                assertEquals("0 results", page.locator("[data-sphinx='search-result-count']").innerText())

                assertTrue(
                    networkRequests.isEmpty(),
                    "Offline search and filtering must not issue network requests: $networkRequests",
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun offlineMockSupportsEmojiSearchComposerFormattingAndUserProfilesWithoutNetwork() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val networkRequests = mutableListOf<String>()
                page.onRequest { request -> networkRequests += request.url() }
                page.setContent(fixture)

                page.locator("[data-sphinx='emoji-picker-open']").click()
                val picker = page.locator("[data-sphinx='emoji-picker']")
                assertTrue(picker.isVisible())
                page.locator("[data-sphinx='emoji-search']").fill("rocket")
                val rocket = page.locator("[data-sphinx='emoji-choice'][data-name='rocket']")
                assertTrue(rocket.isVisible())
                assertFalse(page.locator("[data-sphinx='emoji-choice'][data-name='party']").isVisible())
                rocket.click()
                assertTrue(page.locator("[data-sphinx='composer-input']").inputValue().contains("🚀"))
                assertFalse(picker.isVisible())

                page.locator("[data-sphinx='formatting-toggle']").click()
                assertTrue(page.locator("[data-sphinx='formatting-toolbar']").isVisible())
                page.locator("[data-sphinx='format-bold']").click()
                assertEquals("true", page.locator("[data-sphinx='format-bold']").getAttribute("aria-pressed"))

                page.locator("[data-sphinx='profile-trigger']").click()
                val popover = page.locator("[data-sphinx='profile-popover']")
                assertTrue(popover.isVisible())
                assertEquals("Alice Example", page.locator("[data-sphinx='profile-name']").innerText())
                page.locator("[data-sphinx='profile-full']").click()
                assertTrue(page.locator("[data-sphinx='profile-full-view']").isVisible())
                assertEquals("Alice Example", page.locator("[data-sphinx='profile-full-name']").innerText())
                page.locator("[data-sphinx='profile-close']").click()
                assertFalse(page.locator("[data-sphinx='profile-full-view']").isVisible())

                assertTrue(
                    networkRequests.isEmpty(),
                    "Offline emoji, formatting and profile interactions must not issue network requests: $networkRequests",
                )
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun offlineMockSupportsOverflowReactionAttachmentPreviewAndOverlaysWithoutNetwork() {
        val fixture = requireNotNull(javaClass.getResourceAsStream("/slack/mock-workspace.html"))
            .bufferedReader(StandardCharsets.UTF_8)
            .use { it.readText() }

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                val networkRequests = mutableListOf<String>()
                page.onRequest { request -> networkRequests += request.url() }
                page.setContent(fixture)

                val message = page.locator("[data-sphinx='message'][data-message-id='1794852000.000100']")
                message.locator("[data-sphinx-action='overflow']").click()
                val menu = message.locator("[data-sphinx='overflow-menu']")
                assertTrue(menu.isVisible())
                menu.locator("[role='menuitem'][data-sphinx-action='edit']").click()
                assertTrue(message.locator("[data-sphinx='edit-form']").isVisible())
                message.locator("[data-sphinx='edit-input']").fill("Edited using the offline menu")
                message.locator("[data-sphinx-action='save-edit']").click()
                assertTrue(message.locator("[data-sphinx='message-text']").innerText().contains("Edited using the offline menu"))

                message.locator("[data-sphinx-action='reaction-picker']").click()
                val reactionPicker = message.locator("[data-sphinx='reaction-picker-panel']")
                assertTrue(reactionPicker.isVisible())
                reactionPicker.locator("[data-sphinx='reaction-choice'][data-emoji='🚀']").click()
                assertEquals("1", message.locator("[data-sphinx='reaction-count']").innerText())

                message.locator("[data-sphinx='attachment']").click()
                val preview = page.locator("[data-sphinx='attachment-preview']")
                assertTrue(preview.isVisible())
                assertEquals("release-plan.pdf", page.locator("[data-sphinx='attachment-preview-name']").innerText())
                page.locator("[data-sphinx='attachment-preview-close']").click()

                page.locator("[data-sphinx='modal-open']").click()
                assertTrue(page.locator("[data-sphinx='modal'][role='dialog']").isVisible())
                page.locator("[data-sphinx='modal-close']").click()
                assertFalse(page.locator("[data-sphinx='modal']").isVisible())

                page.locator("[data-sphinx='tooltip-trigger']").click()
                assertTrue(page.locator("[data-sphinx='tooltip']").isVisible())
                page.locator("[data-sphinx='reset']").click()
                assertFalse(page.locator("[data-sphinx='emoji-picker']").isVisible())
                assertFalse(page.locator("[data-sphinx='profile-popover']").isVisible())
                assertFalse(page.locator("[data-sphinx='attachment-preview']").isVisible())
                assertFalse(page.locator("[data-sphinx='tooltip']").isVisible())
                assertFalse(page.locator("[data-sphinx='modal']").isVisible())

                assertTrue(
                    networkRequests.isEmpty(),
                    "Offline message menus, reactions, previews and overlays must not issue network requests: $networkRequests",
                )
            } finally {
                browser.close()
            }
        }
    }

    private fun fixtureConfig(
        fixture: Path,
        pollIntervalMillis: Long,
        temporaryDirectory: Path = Files.createTempDirectory("sphinx-slack-poll-test"),
    ) = PlaywrightSlackConfig(
        workspaceName = "Sphinx Mock",
        workspaceUrl = "https://mock.invalid/client/T-MOCK",
        currentUserId = "U-MARIUSZ",
        profileDirectory = temporaryDirectory.resolve("browser-profile"),
        cursorFile = temporaryDirectory.resolve("cursor.json"),
        selectors = fixtureSelectors(),
        leaveUnseenMessagesUnreadPreferenceConfirmed = true,
        mockFixturePath = fixture,
        emitExistingMessagesOnFirstScan = true,
        pollIntervalMillis = pollIntervalMillis,
        headless = true,
    )

    private fun fixtureSelectors() = SlackDomSelectors(
        conversationItems = "[data-sphinx='conversation']",
        conversationIdAttribute = "data-channel-id",
        conversationKindAttribute = "data-channel-kind",
        conversationTitle = "[data-sphinx='conversation-title']",
        messageContainers = "[data-sphinx='message']",
        messageIdAttribute = "data-message-id",
        messageConversationIdAttribute = "data-conversation-id",
        messageText = "[data-sphinx='message-text']",
        senderName = "[data-sphinx='sender-name']",
        senderIdSelector = "[data-sphinx='sender']",
        senderIdAttribute = "data-user-id",
        timestampSelector = "[data-sphinx='timestamp']",
        timestampAttribute = "datetime",
        permalinkSelector = "[data-sphinx='permalink']",
        threadRootAttribute = "data-thread-root",
        threadContextSelector = "[data-sphinx='thread-context']",
        threadMessageContainers = "[data-sphinx='thread-message']",
        threadMessageIdAttribute = "data-thread-message-id",
        threadMessageSenderIdSelector = "[data-sphinx='thread-sender']",
        threadMessageSenderIdAttribute = "data-user-id",
        threadMessageSenderNameSelector = "[data-sphinx='thread-sender-name']",
        threadMessageTimestampSelector = "[data-sphinx='thread-timestamp']",
        threadMessageTimestampAttribute = "datetime",
        threadMessageTextSelector = "[data-sphinx='thread-text']",
        threadMessagePermalinkSelector = "[data-sphinx='thread-permalink']",
        mentionTargetSelector = "[data-sphinx='mention']",
        mentionTargetAttribute = "data-user-id",
        attachmentSelector = "[data-sphinx='attachment']",
        attachmentNameSelector = "[data-sphinx='attachment-name']",
        attachmentIdAttribute = "data-file-id",
        conversationReadStateAttribute = "data-unread",
        conversationReadValue = "false",
        conversationUnreadValue = "true",
    )
}
