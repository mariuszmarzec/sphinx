package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Playwright
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SlackSidebarReadStateEvidenceCaptureTest {
    @Test
    fun capturesSafeReadStateCandidatesWithoutExportingConversationNames() {
        val privateChannelName = "PRIVATE_CHANNEL_NAME_MUST_NOT_BE_EXPORTED"
        val privateDmName = "PRIVATE_DM_NAME_MUST_NOT_BE_EXPORTED"
        val html = """
            <html>
              <body>
                <aside style="display:block;width:320px;height:400px">
                  <div data-qa="channel-sidebar-channel"
                       data-qa-channel-sidebar-channel-id="CCHAN12345"
                       data-qa-channel-sidebar-channel-type="channel"
                       data-qa-channel-sidebar-channel-is-selected="false"
                       data-read-state="false"
                       class="p-channel_sidebar__channel p-channel_sidebar__channel--selected"
                       style="display:block;width:300px;height:40px">
                    <span>$privateChannelName</span>
                  </div>
                  <div data-qa="channel-sidebar-channel"
                       data-qa-channel-sidebar-channel-id="DUSER12345"
                       data-qa-channel-sidebar-channel-type="im"
                       style="display:block;width:300px;height:40px">
                    <span data-qa="unread-badge" aria-label="Unread"
                          class="p-channel_sidebar__badge"
                          style="display:inline-block;width:10px;height:10px"></span>
                    <span>$privateDmName</span>
                  </div>
                </aside>
              </body>
            </html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)

                val evidence = SlackSidebarReadStateEvidenceCapture.captureVisibleSidebar(
                    page = page,
                    workspaceUrl = "https://app.slack.com/client/TMOCK123",
                    workspaceId = "TMOCK123",
                    targetConversationId = "CCHAN12345",
                    currentPageUrl = "https://app.slack.com/client/TMOCK123",
                )
                val serialized = evidence.toString()
                val rows = evidence["rows"] as JsonArray

                assertEquals(2, rows.size)
                assertEquals("2", evidence["schemaVersion"]?.jsonPrimitive?.content)
                assertEquals("TMOCK123", evidence["workspaceId"]?.jsonPrimitive?.content)
                assertEquals("app.slack.com", evidence["workspaceHost"]?.jsonPrimitive?.content)
                assertEquals("CCHAN12345", rows[0].jsonObject["conversationId"]?.jsonPrimitive?.content)
                assertEquals("channel", rows[0].jsonObject["conversationKind"]?.jsonPrimitive?.content)
                assertEquals("true", rows[0].jsonObject["isTarget"]?.jsonPrimitive?.content)
                assertEquals("workspace-root", evidence["currentRoute"]?.jsonPrimitive?.content)
                assertEquals(JsonNull, evidence["selectedConversationId"])
                assertEquals("false", evidence["readStateMutated"]?.jsonPrimitive?.content)

                assertEquals("false", rows[0].jsonObject["unreadMarkerDetected"]?.jsonPrimitive?.content)
                assertEquals("false", rows[0].jsonObject["badgeMarkerDetected"]?.jsonPrimitive?.content)

                val rowCandidates = rows[0].jsonObject["stateAttributeCandidates"] as JsonArray
                val selectedCandidate = rowCandidates
                    .flatMap { (it.jsonObject["candidates"] as JsonArray).toList() }
                    .firstOrNull {
                        it.jsonObject["attributeName"]?.jsonPrimitive?.content ==
                            "data-qa-channel-sidebar-channel-is-selected"
                    }
                assertEquals("SELECTION_FLAG_FALSE", selectedCandidate
                    ?.jsonObject?.get("valueCategory")?.jsonPrimitive?.content)
                assertEquals("false", selectedCandidate
                    ?.jsonObject?.get("exactValue")?.jsonPrimitive?.content)

                val structuralMarkers = rows[0].jsonObject["structuralMarkers"] as JsonArray
                val rowClassTokens = structuralMarkers.first().jsonObject["classTokens"] as JsonArray
                assertTrue(rowClassTokens.any { it.jsonPrimitive.content == "p-channel_sidebar__channel--selected" })

                val selectedRouteEvidence = SlackSidebarReadStateEvidenceCapture.captureVisibleSidebar(
                    page = page,
                    workspaceUrl = "https://app.slack.com/client/TMOCK123",
                    workspaceId = "TMOCK123",
                    targetConversationId = "CCHAN12345",
                    currentPageUrl = "https://app.slack.com/client/TMOCK123/CCHAN12345",
                )
                assertEquals("conversation-selected", selectedRouteEvidence["currentRoute"]?.jsonPrimitive?.content)
                assertEquals("CCHAN12345", selectedRouteEvidence["selectedConversationId"]?.jsonPrimitive?.content)
                assertEquals("true", selectedRouteEvidence["targetConversationIsSelected"]?.jsonPrimitive?.content)
                assertEquals("true", selectedRouteEvidence["selectedConversationMayHaveBeenMarkedReadOnPageLoad"]?.jsonPrimitive?.content)
                assertEquals(JsonNull, selectedRouteEvidence["readStateMutated"])
                assertEquals(
                    "POSSIBLE_SLACK_SIDE_EFFECT_ON_SELECTED_ROUTE",
                    selectedRouteEvidence["readStateMutationAssessment"]?.jsonPrimitive?.content,
                )

                val directCandidates = rows[0].jsonObject["stateAttributeCandidates"] as JsonArray
                val directStateCandidate = directCandidates
                    .flatMap { (it.jsonObject["candidates"] as JsonArray).toList() }
                    .firstOrNull {
                        it.jsonObject["attributeName"]?.jsonPrimitive?.content == "data-read-state"
                    }
                val directState = checkNotNull(directStateCandidate)
                assertEquals("false", directState.jsonObject["exactValue"]?.jsonPrimitive?.content)

                assertEquals("true", rows[1].jsonObject["unreadMarkerDetected"]?.jsonPrimitive?.content)
                assertEquals("true", rows[1].jsonObject["badgeMarkerDetected"]?.jsonPrimitive?.content)
                val unreadStructure = rows[1].jsonObject["structuralMarkers"] as JsonArray
                assertTrue(unreadStructure.any {
                    val classes = it.jsonObject["classTokens"] as JsonArray
                    classes.any { token -> token.jsonPrimitive.content == "p-channel_sidebar__badge" }
                })

                val descendantCandidates = rows[1].jsonObject["stateAttributeCandidates"] as JsonArray
                val unreadCandidate = descendantCandidates
                    .flatMap { (it.jsonObject["candidates"] as JsonArray).toList() }
                    .firstOrNull {
                        it.jsonObject["valueCategory"]?.jsonPrimitive?.content == "CONTAINS_UNREAD"
                    }
                val unreadState = checkNotNull(unreadCandidate)
                assertEquals("unread-badge", unreadState.jsonObject["safeStructuralToken"]?.jsonPrimitive?.content)
                val unreadLabelState = descendantCandidates
                    .flatMap { (it.jsonObject["candidates"] as JsonArray).toList() }
                    .firstOrNull {
                        it.jsonObject["attributeName"]?.jsonPrimitive?.content == "aria-label"
                    }
                assertEquals("unread", unreadLabelState
                    ?.jsonObject?.get("exactValue")?.jsonPrimitive?.content)

                assertTrue(serialized.contains("\"messageTextExported\":false"))
                assertTrue(serialized.contains("\"conversationNamesExported\":false"))
                assertFalse(serialized.contains(privateChannelName))
                assertFalse(serialized.contains(privateDmName))
            } finally {
                browser.close()
            }
        }
    }

    @Test
    fun acceptsWorkspaceRootAndSameWorkspaceConversationRouteButRejectsOtherRoutes() {
        val root = SlackSidebarReadStateEvidenceCapture.workspaceRoute(
            "https://app.slack.com/client/TMOCK123",
            "TMOCK123",
            "app.slack.com",
        )
        assertEquals("workspace-root", root?.kind)
        assertEquals(null, root?.selectedConversationId)

        val selected = SlackSidebarReadStateEvidenceCapture.workspaceRoute(
            "https://app.slack.com/client/TMOCK123/GDM1234567",
            "TMOCK123",
            "app.slack.com",
        )
        assertEquals("conversation-selected", selected?.kind)
        assertEquals("GDM1234567", selected?.selectedConversationId)

        assertEquals(
            null,
            SlackSidebarReadStateEvidenceCapture.workspaceRoute(
                "https://example.invalid/client/TMOCK123",
                "TMOCK123",
                "app.slack.com",
            ),
        )
        assertEquals(
            null,
            SlackSidebarReadStateEvidenceCapture.workspaceRoute(
                "https://sphinx-lab.slack.com/client/TMOCK123",
                "TMOCK123",
                "app.slack.com",
            ),
        )
        assertEquals(
            null,
            SlackSidebarReadStateEvidenceCapture.workspaceRoute(
                "https://app.slack.com/client/TOTHER123/CCHAN12345",
                "TMOCK123",
                "app.slack.com",
            ),
        )
        assertEquals(
            null,
            SlackSidebarReadStateEvidenceCapture.workspaceRoute(
                "https://app.slack.com/client/TMOCK123/not-a-conversation",
                "TMOCK123",
                "app.slack.com",
            ),
        )
        assertEquals(
            null,
            SlackSidebarReadStateEvidenceCapture.workspaceRoute(
                "https://app.slack.com/client/TMOCK123/CCHAN12345?query=1",
                "TMOCK123",
                "app.slack.com",
            ),
        )
    }

    @Test
    fun rejectsTargetConversationThatIsNotPresentInVisibleSidebar() {
        val html = """
            <html><body>
              <div data-qa="channel-sidebar-channel"
                   data-qa-channel-sidebar-channel-id="CCHAN12345"
                   data-qa-channel-sidebar-channel-type="channel"
                   style="display:block;width:300px;height:40px"></div>
            </body></html>
        """.trimIndent()

        Playwright.create().use { playwright ->
            val browser = playwright.chromium().launch()
            try {
                val page = browser.newPage()
                page.setContent(html)
                assertFailsWith<IllegalArgumentException> {
                    SlackSidebarReadStateEvidenceCapture.captureVisibleSidebar(
                        page = page,
                        workspaceUrl = "https://app.slack.com/client/TMOCK123",
                        workspaceId = "TMOCK123",
                        targetConversationId = "GDM1234567",
                        currentPageUrl = "https://app.slack.com/client/TMOCK123",
                    )
                }
            } finally {
                browser.close()
            }
        }
    }
}
