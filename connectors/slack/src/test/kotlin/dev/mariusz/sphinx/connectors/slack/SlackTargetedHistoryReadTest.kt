package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.MessagePageRequest
import dev.mariusz.sphinx.domain.ProviderId
import dev.mariusz.sphinx.domain.ProviderReference
import dev.mariusz.sphinx.domain.ScopedConversationReference
import dev.mariusz.sphinx.domain.WorkspaceId
import dev.mariusz.sphinx.domain.WorkspaceReference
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
            workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
            currentUserId = "U-OPERATOR",
            threadContextSupported = false,
        )
        val query = ConversationHistoryQuery(
            conversation = ScopedConversationReference(
                workspace = connector.workspaceReference,
                id = ConversationId("D12345678"),
                kind = ConversationKind.DIRECT_MESSAGE,
            ),
            page = MessagePageRequest(limit = 10),
            refresh = true,
            includeThreadContext = false,
        )

        val result = connector.getConversationHistory(query)
        val success = assertIs<ConnectorResult.Success<MessagePage>>(result)

        assertEquals(0, source.workspaceScanCount)
        assertEquals("200.1", success.value.messages.single().reference.id.value)
        assertEquals("REACHED_CONVERSATION_START", success.value.metadata["historyTraversal"])
        assertEquals("3", success.value.metadata["historyScrollIterations"])
        assertEquals("true", success.value.metadata["olderSlackHistoryLoaded"])
    }

    private class TargetedHistoryOnlySource :
        SlackSnapshotReader,
        SlackConversationHistoryReader {
        var workspaceScanCount = 0
            private set

        override val supportsTargetedConversationHistory: Boolean = true

        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> {
            workspaceScanCount += 1
            error("A targeted history refresh must not run a workspace-wide snapshot scan")
        }

        override suspend fun readConversationHistoryNow(
            conversationId: String,
            traceId: String,
        ): SlackConversationHistoryObservation = SlackConversationHistoryObservation(
            snapshots = listOf(
                SlackMessageSnapshot(
                    workspaceName = "Sphinx Test",
                    workspaceUrl = "https://sphinx-lab.slack.com/client/T-TEST",
                    conversationId = conversationId,
                    conversationName = "MarcuTester",
                    conversationKind = ConversationKind.DIRECT_MESSAGE,
                    messageTs = "200.1",
                    senderId = "U-MARCUTESTER",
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
            ),
            reachedConversationStart = true,
            scrollIterations = 3,
        )
    }
}
