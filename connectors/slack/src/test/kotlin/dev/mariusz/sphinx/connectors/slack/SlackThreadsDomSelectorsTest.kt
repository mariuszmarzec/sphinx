package dev.mariusz.sphinx.connectors.slack

import kotlin.test.Test
import kotlin.test.assertEquals

class SlackThreadsDomSelectorsTest {
    @Test
    fun `defaults provide both app shell tabs and workspace sidebar tree selectors`() {
        val selectors = SlackThreadsDomSelectors()

        assertEquals("[role='tablist']", selectors.sidebarTabList)
        assertEquals("[role='tab']", selectors.sidebarTabs)
        assertEquals("[role='tree']", selectors.sidebarTree)
        assertEquals("[role='treeitem']", selectors.sidebarTreeItems)
        assertEquals("[role='textbox']", selectors.replyComposerEditorSelector)
        selectors.validate()
    }
}
