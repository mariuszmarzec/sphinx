package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackThreadsNavigationMatcherTest {
    @Test
    fun `matches an exact accessible label only on a sidebar treeitem`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(index = 0, role = "treeitem", ariaLabel = "  Threads "),
                SlackThreadsNavigationItem(index = 1, role = "button", ariaLabel = "Threads"),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.EXACT_CANDIDATE, result.status)
        assertEquals(0, result.itemIndex)
        assertEquals(setOf("aria-label"), result.matchedSignals)
    }


    @Test
    fun `matches exact labels on global navigation tabs as well as sidebar treeitems`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "tab", ariaLabel = "Threads", visibleText = "Threads"),
                SlackThreadsNavigationItem(1, "treeitem", ariaLabel = "Threads mentions", level = 2),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.EXACT_CANDIDATE, result.status)
        assertEquals(0, result.itemIndex)
        assertEquals(setOf("aria-label", "visible-text"), result.matchedSignals)
    }

    @Test
    fun `duplicate exact tab and treeitem labels remain ambiguous`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "tab", ariaLabel = "Threads"),
                SlackThreadsNavigationItem(1, "treeitem", title = "Threads", level = 1),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.AMBIGUOUS, result.status)
        assertEquals(2, result.candidateCount)
        assertNull(result.itemIndex)
    }

    @Test
    fun `matches exact visible label case insensitively and accepts a numeric badge suffix`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(SlackThreadsNavigationItem(index = 4, role = "treeitem", visibleText = "THREADS 12")),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.EXACT_CANDIDATE, result.status)
        assertEquals(4, result.itemIndex)
        assertEquals(setOf("visible-text"), result.matchedSignals)
    }

    @Test
    fun `does not click a partial Threads label without exact evidence`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(
                    index = 3,
                    role = "treeitem",
                    visibleText = "Threads mentions in this channel",
                ),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.WEAK_CANDIDATE, result.status)
        assertEquals(3, result.itemIndex)
    }

    @Test
    fun `duplicate exact labels are ambiguous`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "treeitem", ariaLabel = "Threads"),
                SlackThreadsNavigationItem(1, "treeitem", title = "threads"),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.AMBIGUOUS, result.status)
        assertEquals(2, result.candidateCount)
        assertNull(result.itemIndex)
    }

    @Test
    fun `disabled and non-tree items are ignored`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "treeitem", ariaLabel = "Threads", disabled = true),
                SlackThreadsNavigationItem(1, "button", visibleText = "Threads"),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.NOT_FOUND, result.status)
        assertTrue(result.matchedSignals.isEmpty())
    }


    @Test
    fun `does not treat a nested channel or expanded section named Threads as the global destination`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "treeitem", ariaLabel = "Threads", level = 2),
                SlackThreadsNavigationItem(1, "treeitem", title = "Threads", expandable = true),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `a competing partial sidebar label makes the result ambiguous`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "treeitem", ariaLabel = "Threads"),
                SlackThreadsNavigationItem(1, "treeitem", visibleText = "Threads mentions"),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.AMBIGUOUS, result.status)
        assertEquals(2, result.candidateCount)
    }

    @Test
    fun `multiple partial matches are ambiguous`() {
        val result = SlackThreadsNavigationMatcher.resolve(
            listOf(
                SlackThreadsNavigationItem(0, "treeitem", visibleText = "Threads mentions"),
                SlackThreadsNavigationItem(1, "treeitem", ariaLabel = "Open Threads in channel"),
            ),
        )
        assertEquals(SlackThreadsNavigationMatchStatus.AMBIGUOUS, result.status)
        assertEquals(2, result.candidateCount)
    }
}
