package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.DestinationKind
import dev.mariusz.sphinx.domain.DestinationQuery
import dev.mariusz.sphinx.domain.DestinationResolution
import dev.mariusz.sphinx.domain.MessagingDestination
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.ScopedConversationReference
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SlackTargetedHistoryReadTest {
    @Test
    fun `targeted history refresh does not depend on workspace wide snapshot scan`() = runBlocking {
        val source = TargetedHistoryOnlySource()
        val connector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/TTEST12345",
            currentUserId = "UOPERATOR1",
            threadContextSupported = false,
        )
        val conversation = ScopedConversationReference(
            workspace = connector.workspaceReference,
            id = ConversationId("D12345678"),
            kind = ConversationKind.DIRECT_MESSAGE,
        )
        val query = ConversationHistoryQuery(
            conversation = conversation,
            page = MessagePageRequest(limit = 1),
            refresh = true,
            includeThreadContext = false,
        )

        val firstResult = connector.getConversationHistory(query)
        val firstPage = assertIs<ConnectorResult.Success<MessagePage>>(firstResult).value
        assertEquals("1798502460.000001", firstPage.messages.single().reference.id.value)
        assertEquals("REACHED_CONVERSATION_START", firstPage.metadata["historyTraversal"])
        assertEquals("3", firstPage.metadata["historyScrollIterations"])
        assertEquals("true", firstPage.metadata["olderSlackHistoryLoaded"])
        val cursor = requireNotNull(firstPage.nextCursor)

        // Cursor pages default to the targeted history cache; they must not launch
        // another workspace scan or lose messages outside the watcher snapshot.
        val secondResult = connector.getConversationHistory(
            query.copy(page = MessagePageRequest(limit = 10, cursor = cursor), refresh = false),
        )
        val secondPage = assertIs<ConnectorResult.Success<MessagePage>>(secondResult).value

        assertEquals(listOf("1798502400.000001"), secondPage.messages.map { it.reference.id.value })
        assertEquals("REACHED_CONVERSATION_START", secondPage.metadata["historyTraversal"])
        assertEquals(0, source.workspaceScanCount)
        assertEquals(1, source.historyReadCount)

        val restartedConnector = SlackMessagingConnector(
            source = source,
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://sphinx-lab.slack.com/client/TTEST12345",
            currentUserId = "UOPERATOR1",
            threadContextSupported = false,
        )
        val expiredCursorResult = restartedConnector.getConversationHistory(
            query.copy(page = MessagePageRequest(limit = 10, cursor = cursor), refresh = false),
        )
        val expiredFailure = assertIs<ConnectorResult.Failure>(expiredCursorResult)
        val expiredError = assertIs<ConnectorError.Failed>(expiredFailure.error)
        assertEquals("HISTORY_CURSOR_CACHE_EXPIRED", expiredError.code)
        assertEquals(1, source.historyReadCount)

        val destinationResult = connector.resolveDestination(
            DestinationQuery(
                workspace = connector.workspaceReference,
                kind = DestinationKind.USER,
                searchTerm = "MarcuTester",
                refresh = false,
            ),
        )
        val resolution = assertIs<ConnectorResult.Success<DestinationResolution>>(destinationResult).value
        val destination = assertIs<MessagingDestination.User>(resolution.candidates.single())
        assertEquals("UMARCUTESTER1", destination.userId.value)
    }

    private class TargetedHistoryOnlySource :
        SlackSnapshotReader,
        SlackConversationHistoryReader {
        var workspaceScanCount = 0
            private set
        var historyReadCount = 0
            private set

        override val supportsTargetedConversationHistory: Boolean = true

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> {
            workspaceScanCount += 1
            error("A targeted history refresh must not run a workspace-wide snapshot scan")
        }

        override suspend fun readConversationHistoryNow(
            conversationId: String,
            traceId: String,
        ): SlackConversationHistoryObservation {
            historyReadCount += 1
            return SlackConversationHistoryObservation(
            snapshots = listOf(
                SlackMessageSnapshot(
                    workspaceName = "Sphinx Test",
                    workspaceUrl = "https://sphinx-lab.slack.com/client/TTEST12345",
                    conversationId = conversationId,
                    conversationName = "MarcuTester",
                    conversationKind = ConversationKind.DIRECT_MESSAGE,
                    messageTs = "1798502400.000001",
                    senderId = "UMARCUTESTER1",
                    senderDisplayName = "MarcuTester",
                    senderUsername = null,
                    text = "czesc jak sie masz?",
                    sentAt = Instant.parse("2026-12-29T06:00:00Z"),
                    collectedAt = Instant.parse("2026-12-29T06:01:00Z"),
                    permalink = null,
                    threadRootTs = null,
                    threadContextText = null,
                    threadMessages = emptyList(),
                    mentionedUserIds = emptySet(),
                    hasHereMention = false,
                    attachments = emptyList(),
                    traceId = traceId,
                    sourceMode = "LIVE",
                    conversationReadState = SlackConversationReadState.READ,
                ),
                SlackMessageSnapshot(
                    workspaceName = "Sphinx Test",
                    workspaceUrl = "https://sphinx-lab.slack.com/client/TTEST12345",
                    conversationId = conversationId,
                    conversationName = "MarcuTester",
                    conversationKind = ConversationKind.DIRECT_MESSAGE,
                    messageTs = "1798502460.000001",
                    senderId = "UMARCUTESTER1",
                    senderDisplayName = "MarcuTester",
                    senderUsername = null,
                    text = "follow-up message",
                    sentAt = Instant.parse("2026-12-29T06:02:00Z"),
                    collectedAt = Instant.parse("2026-12-29T06:03:00Z"),
                    permalink = null,
                    threadRootTs = null,
                    threadContextText = null,
                    threadMessages = emptyList(),
                    mentionedUserIds = emptySet(),
                    hasHereMention = false,
                    attachments = emptyList(),
                    traceId = traceId,
                    sourceMode = "LIVE",
                    conversationReadState = SlackConversationReadState.READ,
                ),
            ),
            reachedConversationStart = true,
            scrollIterations = 3,
            initialVisibleMessageCount = 1,
            )
        }
    }
}
