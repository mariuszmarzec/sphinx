package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackObservationSafetyPolicyTest {
    @Test
    fun `navigation is denied by default even for a read conversation`() {
        assertFalse(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.READ,
                leaveUnseenMessagesUnreadPreferenceConfirmed = false,
            ),
        )
    }

    @Test
    fun `navigation requires explicit read state and confirmed Slack preference`() {
        assertTrue(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.READ,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
            ),
        )
        assertFalse(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.UNKNOWN,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
            ),
        )
        assertFalse(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.UNREAD,
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
            ),
        )
    }

    @Test
    fun `exact workspace all read attestation allows unknown read-only navigation but never unread`() {
        assertTrue(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.UNKNOWN,
                leaveUnseenMessagesUnreadPreferenceConfirmed = false,
                workspaceReadAttestationMatches = true,
            ),
        )
        assertFalse(
            SlackObservationSafetyPolicy.mayNavigateToConversation(
                SlackConversationReadState.UNREAD,
                leaveUnseenMessagesUnreadPreferenceConfirmed = false,
                workspaceReadAttestationMatches = true,
            ),
        )
    }

    @Test
    fun `global Threads navigation requires explicit leave-unseen preference confirmation`() {
        assertFalse(
            SlackObservationSafetyPolicy.mayNavigateToGlobalThreadsView(
                leaveUnseenMessagesUnreadPreferenceConfirmed = false,
            ),
        )
        assertTrue(
            SlackObservationSafetyPolicy.mayNavigateToGlobalThreadsView(
                leaveUnseenMessagesUnreadPreferenceConfirmed = true,
            ),
        )
    }
}
