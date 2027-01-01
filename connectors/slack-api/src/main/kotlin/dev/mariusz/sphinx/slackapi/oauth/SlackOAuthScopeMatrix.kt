package dev.mariusz.sphinx.slackapi.oauth

/**
 * Repository-owned minimum user-scope set for the planned Slack messaging MCP surface.
 *
 * The app requests user scopes only. This deliberately does not request bot scopes because
 * the desktop PKCE callback is a public-client flow. Features outside this matrix must add
 * their exact documented scope in a reviewed change rather than silently broadening consent.
 */
object SlackOAuthScopeMatrix {
    val USER_MESSAGING: Set<String> = sortedSetOf(
        // Conversation directory and history, including channel, private channel, DM and MPIM.
        "channels:read",
        "groups:read",
        "im:read",
        "mpim:read",
        "channels:history",
        "groups:history",
        "im:history",
        "mpim:history",

        // User-scoped conversation inventory and per-conversation read-state inspection.
        // These scopes are already required for listing and inspecting channel/DM conversations.

        // Resolve people by ID/display name and support exact profile/email matching.
        "users:read",
        "users:read.email",

        // Messages, thread replies and reactions are performed as the authenticated user.
        "chat:write",
        "im:write",
        "mpim:write",
        "reactions:read",
        "reactions:write",

        // Search is available only through user tokens.
        "search:read",
    )
}
