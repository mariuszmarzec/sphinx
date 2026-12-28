package dev.mariusz.sphinx.connectors.slack

import dev.mariusz.sphinx.domain.ConnectorError
import dev.mariusz.sphinx.domain.ConnectorResult
import dev.mariusz.sphinx.domain.ConversationHistoryQuery
import dev.mariusz.sphinx.domain.ConversationId
import dev.mariusz.sphinx.domain.ConversationKind
import dev.mariusz.sphinx.domain.MessagePage
import dev.mariusz.sphinx.domain.ScopedConversationReference
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class SlackConversationHistoryObservationTest {
    @Test
    fun `blocked conversation is not reported as successfully empty history`() = runBlocking {
        val connector = connector(
            SlackSnapshotObservation(
                snapshots = emptyList(),
                discoveredConversationIds = setOf("C-TEST"),
                observedConversationIds = emptySet(),
                blockedConversationReasons = mapOf("C-TEST" to "READ_STATE_UNKNOWN"),
            ),
        )

        val result = connector.readConversationHistory(query(connector))

        val failure = assertIs<ConnectorResult.Failure>(result)
        val error = assertIs<ConnectorError.Failed>(failure.error)
        assertEquals("CONVERSATION_NAVIGATION_BLOCKED", error.code)
        assertEquals(true, error.retryable)
    }

    @Test
    fun `observed conversation with no messages is a successful empty history`() = runBlocking {
        val connector = connector(
            SlackSnapshotObservation(
                snapshots = emptyList(),
                discoveredConversationIds = setOf("C-TEST"),
                observedConversationIds = setOf("C-TEST"),
            ),
        )

        val result = connector.readConversationHistory(query(connector))

        val success = assertIs<ConnectorResult.Success<MessagePage>>(result)
        assertEquals(emptyList(), success.value.messages)
        assertNotNull(success.value.freshness)
    }

    private fun connector(observation: SlackSnapshotObservation): SlackMessagingConnector =
        SlackMessagingConnector(
            source = ObservationReader(observation),
            workspaceName = "Sphinx Test",
            workspaceUrl = "https://app.slack.com/client/T-TEST",
            currentUserId = "U-TEST",
        )

    private fun query(connector: SlackMessagingConnector): ConversationHistoryQuery =
        ConversationHistoryQuery(
            conversation = ScopedConversationReference(
                workspace = connector.workspaceReference,
                id = ConversationId("C-TEST"),
                kind = ConversationKind.PUBLIC_CHANNEL,
            ),
            includeThreadContext = false,
        )

    private class ObservationReader(
        private val observation: SlackSnapshotObservation,
    ) : SlackSnapshotReader {
        override suspend fun readSnapshotsNow(): List<SlackMessageSnapshot> =
            observation.snapshots

        override suspend fun readSnapshotObservationNow(traceId: String): SlackSnapshotObservation =
            observation
    }
}
