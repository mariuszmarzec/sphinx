package dev.mariusz.sphinx.desktop

/**
 * Selects the Slack implementation once at process startup.
 *
 * The MCP facade and its public tool contract are shared. PLAYWRIGHT is the existing default;
 * API selects the independent Kotlin Slack Web API backend.
 */
enum class SlackBackendMode {
    PLAYWRIGHT,
    API;

    companion object {
        fun fromArguments(args: Array<String>): SlackBackendMode =
            if (args.firstOrNull() == "api") API else PLAYWRIGHT
    }
}
