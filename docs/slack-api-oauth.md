## OAuth/API implementation boundary

The API backend is wired into the shared MCP application contract for directory/user and conversation resolution (#420), conversation history and thread replies (#421), message search and permalink resolution (#422), and opt-in guarded message sends, thread replies and reactions (#423). The MCP facade and public tool catalogue remain shared with the Playwright backend; backend selection is fixed at process startup and there is no implicit fallback between implementations.

API send and reaction capabilities remain disabled by default and require explicit local configuration opt-in. Enabling them does not bypass the shared outbound allowlist, authorization, durable audit and denial handling. Mutating Web API requests are not automatically retried after ambiguous outcomes.

Recent-message intake, unread-state retrieval and the public guarded mark-as-read operation remain unavailable in API mode. A low-level `conversations.mark` transport call is not a public application/MCP capability. Saved items and user-group operations are also not implemented. Unsupported operations remain visible through the common MCP catalogue and return typed capability/scope errors; API mode never falls back to Playwright.
