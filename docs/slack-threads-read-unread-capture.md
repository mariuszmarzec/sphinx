# Sphinx Lab global Threads READ/UNREAD capture

## Purpose

Prepare one independently known READ thread and one independently known UNREAD thread in the disposable Sphinx Lab workspace, then capture both in the global Threads view. The setup is a human-operated precondition. The Gradle capture task itself remains passive: it does not click, open, scroll, send, reply, react, or mark anything read.

## Important finding from the 2026-11-30 capture

The three visible Threads roots in the supplied schema-v6 snapshot all point to conversation `C0CK3QVB8AC`. They are three threads in the same conversation, not three independent conversations. Opening that conversation may mark all three as read. Do not try to preserve one of those three as UNREAD while reading another.

The extra supplied channel snapshot is route `C0CHU374G8P`, a different conversation. It can be used as the separate test conversation if it is still accessible in Sphinx Lab.

## Prepare the pair

Use two existing Sphinx Lab test accounts:

- **Account A** is the operator account used in the dedicated capture browser.
- **Account B** is the second test account, in a separate browser/profile.

1. Start the capture task below and sign in as Account A in the dedicated Chromium window. At the `READY` prompt, type `READY`. The process then waits at `CAPTURE`; leave it running.
2. In Account A's capture browser, open conversation `C0CK3QVB8AC` and let Slack mark its existing messages as read using its normal UI/read preference. Verify in Slack's UI that the unread indication is cleared. This intentionally creates the READ reference set for the three existing Threads roots from that conversation.
3. In a **different** conversation, preferably `C0CHU374G8P`, create a harmless test thread that Account A participates in:
   - Account A posts a short synthetic root message in that conversation (only if there is no suitable existing root already authored by or involving Account A).
   - Account B replies to that root using Slack's normal **reply in thread** UI.
   - Do not open that new thread or conversation again as Account A. Leave the new reply unread.
4. Back in Account A's capture browser, manually select the global **Threads** destination. Confirm the list visibly contains at least one of the READ roots from `C0CK3QVB8AC` and the new UNREAD thread from the other conversation. The two examples must have different conversation IDs.
5. Keep both examples in the visible viewport. Manual positioning by the operator is allowed; the capture task itself will not scroll.
6. Return to the terminal and type `CAPTURE`.

The one or two synthetic Slack messages in step 3 are sent manually by the operator in the disposable test workspace. The capture code never sends messages. Do not use personal or production conversations.

## Run command (WSL / Linux)

Install Chromium once if needed:

```bash
gradle :connectors:slack:installSlackBrowser
```

Run the capture with the existing dedicated profile and a **new output directory** so the previous evidence is not overwritten:

```bash
gradle :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-threads-read-unread-20261130"
```

On Windows, the default persistent profile is under `%LOCALAPPDATA%\\Sphinx\\slack-ui-inventory-profile`; use that same profile path in `-PslackInventoryProfile` when reusing the existing Windows capture session. Never point it at a personal Chrome profile or Sphinx runtime profile.

## What to upload

Inspect the output directory and upload only:

- `manifest.json`
- `001-workspace-shell-workspace.json`

Do not upload the Chromium profile, cookies, browser storage, screenshots, or other session files.

## Interpreting schema v7

Each DOM node includes `unreadMarkerDetected`:

- `true`: the element or one of its five nearest ancestors has an `aria-label`, `data-qa`, `data-testid`, or class token containing an explicit `unread` marker.
- `false`: no such marker was observed in that bounded ancestor search.

This boolean is privacy-preserving reconnaissance metadata. **A false value does not mean READ.** It only becomes useful when correlated with the independently labelled READ and UNREAD examples in the same live capture. Typography, generic badges, and the absence of a marker must not be used as a read-state heuristic.

When sharing the capture, also state which visible root is the READ reference and which is the UNREAD reference, using its visible position and conversation context. This operator label is required because message text and user-facing names are deliberately omitted from the JSON.
