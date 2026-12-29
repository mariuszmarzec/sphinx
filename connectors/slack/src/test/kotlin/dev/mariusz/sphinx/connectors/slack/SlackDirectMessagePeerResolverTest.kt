package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlackDirectMessagePeerResolverTest {
    @Test
    fun `resolves the sole non operator participant`() {
        assertEquals(
            "UPEER12345",
            resolveOneToOneDmPeerId("UOPERATOR1", listOf("UOPERATOR1", "UPEER12345", "UPEER12345")),
        )
    }

    @Test
    fun `does not resolve when multiple non operator participants are visible`() {
        assertNull(
            resolveOneToOneDmPeerId(
                "UOPERATOR1",
                listOf("UOPERATOR1", "UPEER12345", "UOTHER1234"),
            ),
        )
    }

    @Test
    fun `does not resolve when only operator messages are visible`() {
        assertNull(resolveOneToOneDmPeerId("UOPERATOR1", listOf("UOPERATOR1")))
    }

    @Test
    fun `ignores malformed participant identifiers`() {
        assertNull(
            resolveOneToOneDmPeerId("UOPERATOR1", listOf("UOPERATOR1", "not-a-user-id", "D12345678")),
        )
    }

    @Test
    fun `rejects malformed operator identity`() {
        assertNull(resolveOneToOneDmPeerId("operator", listOf("UPEER12345")))
    }

    @Test
    fun `matches DM sidebar display names and usernames only as candidates`() {
        assertTrue(
            directMessageSidebarNameMatches(
                rowLabel = "MarcuTester Active",
                displayName = "MarcuTester",
                username = null,
            ),
        )
        assertTrue(
            directMessageSidebarNameMatches(
                rowLabel = "@marcutester",
                displayName = null,
                username = "marcutester",
            ),
        )
        assertFalse(
            directMessageSidebarNameMatches(
                rowLabel = "MarcuTester2",
                displayName = "MarcuTester",
                username = null,
            ),
        )
        assertFalse(
            directMessageSidebarNameMatches(
                rowLabel = "",
                displayName = "MarcuTester",
                username = null,
            ),
        )
    }
}
