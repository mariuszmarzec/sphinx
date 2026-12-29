package dev.mariusz.sphinx.connectors.slack

import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class SlackHistoryScrollRootResolution(
    val root: Locator?,
    val failureCode: String?,
)

/**
 * Slack's captured conversation-history pane is a stable semantic boundary.
 * Do not infer this root by walking message ancestors and guessing from CSS overflow:
 * Slack can render the correct pane with overflow hidden or a virtualized child.
 */
internal object SlackHistoryScrollSupport {
    const val ROOT_SELECTOR = "[data-qa='message_pane']"

    fun resolveRoot(page: Page): SlackHistoryScrollRootResolution {
        val candidates = page.locator(ROOT_SELECTOR)
        val visible = buildList {
            for (index in 0 until candidates.count()) {
                val candidate = candidates.nth(index)
                if (runCatching { candidate.isVisible }.getOrDefault(false)) add(candidate)
            }
        }
        return when (visible.size) {
            0 -> SlackHistoryScrollRootResolution(null, "HISTORY_SCROLL_CONTAINER_NOT_FOUND")
            1 -> SlackHistoryScrollRootResolution(visible.single(), null)
            else -> SlackHistoryScrollRootResolution(null, "HISTORY_SCROLL_CONTAINER_AMBIGUOUS")
        }
    }

    /**
     * Older history is prepended above the original viewport. Restore the same content
     * anchor by adding the scroll-height growth to the original scrollTop, then verify
     * that every initially visible exact-conversation message is visible again.
     */
    fun restoreViewport(
        page: Page,
        root: Locator,
        initialScrollTop: Double,
        initialScrollHeight: Double,
        conversationId: String,
        messageContainersSelector: String,
        messageConversationIdAttribute: String?,
        messageIdAttribute: String,
        initialVisibleMessageIds: List<String>,
    ): Boolean {
        val args = mapOf(
            "initialScrollTop" to initialScrollTop,
            "initialScrollHeight" to initialScrollHeight,
            "conversationId" to conversationId,
            "messageContainers" to messageContainersSelector,
            "messageConversationIdAttribute" to messageConversationIdAttribute,
            "messageIdAttribute" to messageIdAttribute,
            "initialVisibleMessageIds" to initialVisibleMessageIds,
        )
        val repositioned = runCatching {
            root.evaluate(
                """
                (pane, arg) => {
                  const growthAbove = Math.max(0, pane.scrollHeight - Number(arg.initialScrollHeight));
                  const maxTop = Math.max(0, pane.scrollHeight - pane.clientHeight);
                  const requestedTop = Math.max(0, Number(arg.initialScrollTop) + growthAbove);
                  const targetTop = Math.min(maxTop, requestedTop);
                  pane.scrollTop = targetTop;
                  return JSON.stringify({
                    restored: Math.abs(pane.scrollTop - targetTop) <= 1,
                    targetTop,
                    actualTop: pane.scrollTop
                  });
                }
                """.trimIndent(),
                args,
            ) as? String
        }.getOrNull() ?: return false
        if (!jsonFlag(repositioned, "restored")) return false

        return runCatching {
            page.waitForTimeout(350.0)
            val verification = root.evaluate(
                """
                (pane, arg) => {
                  const paneRect = pane.getBoundingClientRect();
                  const isInPaneViewport = node => {
                    const style = getComputedStyle(node);
                    if (style.display === "none" || style.visibility === "hidden") return false;
                    const rect = node.getBoundingClientRect();
                    return rect.width > 0 && rect.height > 0 &&
                      rect.bottom > paneRect.top && rect.top < paneRect.bottom &&
                      rect.right > paneRect.left && rect.left < paneRect.right;
                  };
                  const visibleIds = new Set(
                    [...pane.querySelectorAll(arg.messageContainers)]
                      .filter(node =>
                        (!arg.messageConversationIdAttribute ||
                          node.getAttribute(arg.messageConversationIdAttribute) === arg.conversationId) &&
                        isInPaneViewport(node)
                      )
                      .map(node => node.getAttribute(arg.messageIdAttribute))
                      .filter(Boolean)
                  );
                  const missing = (arg.initialVisibleMessageIds || [])
                    .filter(id => !visibleIds.has(id));
                  return JSON.stringify({
                    restored: missing.length === 0,
                    missing,
                    scrollTop: pane.scrollTop
                  });
                }
                """.trimIndent(),
                args,
            ) as? String ?: return@runCatching false
            jsonFlag(verification, "restored")
        }.getOrDefault(false)
    }

    private fun jsonFlag(raw: String, key: String): Boolean = runCatching {
        Json.parseToJsonElement(raw).jsonObject[key]?.jsonPrimitive?.content == "true"
    }.getOrDefault(false)
}
