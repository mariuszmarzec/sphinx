package dev.mariusz.sphinx.connectors.slack

import java.util.Locale

enum class SlackThreadsNavigationStatus {
    ALREADY_OPEN,
    NAVIGATED,
    WEAK_CANDIDATE,
    AMBIGUOUS,
    NOT_FOUND,
    VIEW_NOT_CONFIRMED,
    WRONG_WORKSPACE,
    BLOCKED_BY_READ_POLICY,
    UNAVAILABLE,
}

data class SlackThreadsNavigationResult(
    val status: SlackThreadsNavigationStatus,
    val candidateCount: Int = 0,
    val matchedSignals: Set<String> = emptySet(),
    val routePath: String? = null,
)

/** Minimal facts collected from a semantic item inside Slack's sidebar tree. */
internal data class SlackThreadsNavigationItem(
    val index: Int,
    val role: String?,
    val ariaLabel: String? = null,
    val title: String? = null,
    val visibleText: String? = null,
    /** Top-level sidebar items are level 1; deeper channel/folder rows are not nav targets. */
    val level: Int? = 1,
    /** True when the node exposes aria-expanded, even when the section is currently collapsed. */
    val expandable: Boolean = false,
    val disabled: Boolean = false,
)

internal enum class SlackThreadsNavigationMatchStatus {
    EXACT_CANDIDATE,
    WEAK_CANDIDATE,
    AMBIGUOUS,
    NOT_FOUND,
}

internal data class SlackThreadsNavigationMatch(
    val status: SlackThreadsNavigationMatchStatus,
    val itemIndex: Int? = null,
    val candidateCount: Int = 0,
    val matchedSignals: Set<String> = emptySet(),
)

/**
 * Matches only semantic tabs inside the app-shell tablist and top-level treeitems
 * inside the workspace sidebar tree. Labels are supporting evidence, not global
 * selectors: "Threads" in a message, channel name, composer or unrelated content
 * is never considered.
 *
 * Exact standalone labels are eligible for a click, but only a subsequent
 * same-workspace Threads-view check can confirm navigation. Partial label matches
 * are surfaced for diagnostics and are never clicked automatically.
 */
internal object SlackThreadsNavigationMatcher {
    private val threadsWord = Regex("(?i)\\bthreads\\b")
    private val exactLabel = Regex("(?i)^threads(?:\\s+\\(?[0-9]+\\)?)?$")

    fun resolve(items: List<SlackThreadsNavigationItem>): SlackThreadsNavigationMatch {
        val exact = mutableListOf<Pair<SlackThreadsNavigationItem, Set<String>>>()
        val weak = mutableListOf<Pair<SlackThreadsNavigationItem, Set<String>>>()

        for (item in items) {
            val role = item.role?.lowercase(Locale.ROOT)
            val eligibleRole = when (role) {
                "tab" -> true
                "treeitem" -> item.level == 1 && !item.expandable
                else -> false
            }
            if (!eligibleRole || item.disabled) continue

            val sources = listOf(
                "aria-label" to item.ariaLabel,
                "title" to item.title,
                "visible-text" to item.visibleText,
            )
            val strongSignals = sources
                .filter { (_, value) -> !value.isNullOrBlank() && exactLabel.matches(normalize(value)) }
                .map { it.first }
                .toSet()
            if (strongSignals.isNotEmpty()) {
                exact += item to strongSignals
                continue
            }

            val weakSignals = sources
                .filter { (_, value) -> !value.isNullOrBlank() && threadsWord.containsMatchIn(value.orEmpty()) }
                .map { it.first }
                .toSet()
            if (weakSignals.isNotEmpty()) weak += item to weakSignals
        }

        if (exact.size > 1) {
            return SlackThreadsNavigationMatch(
                status = SlackThreadsNavigationMatchStatus.AMBIGUOUS,
                candidateCount = exact.size,
                matchedSignals = exact.flatMap { it.second }.toSet(),
            )
        }
        if (exact.size == 1 && weak.any { it.first.index != exact.single().first.index }) {
            return SlackThreadsNavigationMatch(
                status = SlackThreadsNavigationMatchStatus.AMBIGUOUS,
                candidateCount = exact.size + weak.size,
                matchedSignals = exact.flatMap { it.second }.toSet() + weak.flatMap { it.second },
            )
        }
        if (exact.size == 1) {
            val (item, signals) = exact.single()
            return SlackThreadsNavigationMatch(
                status = SlackThreadsNavigationMatchStatus.EXACT_CANDIDATE,
                itemIndex = item.index,
                candidateCount = 1,
                matchedSignals = signals,
            )
        }
        if (weak.size > 1) {
            return SlackThreadsNavigationMatch(
                status = SlackThreadsNavigationMatchStatus.AMBIGUOUS,
                candidateCount = weak.size,
                matchedSignals = weak.flatMap { it.second }.toSet(),
            )
        }
        if (weak.size == 1) {
            val (item, signals) = weak.single()
            return SlackThreadsNavigationMatch(
                status = SlackThreadsNavigationMatchStatus.WEAK_CANDIDATE,
                itemIndex = item.index,
                candidateCount = 1,
                matchedSignals = signals,
            )
        }
        return SlackThreadsNavigationMatch(SlackThreadsNavigationMatchStatus.NOT_FOUND)
    }

    private fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
}
