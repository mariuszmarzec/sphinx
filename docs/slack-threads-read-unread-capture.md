# Sphinx Lab global Threads READ/UNREAD capture

## Purpose

Prepare one independently known READ thread and one independently known UNREAD thread in the synthetic Sphinx Lab workspace, then capture both in the global Threads view. This is a human-operated setup procedure, **not blanket authorization** to change Slack read state. Before opening/reading a thread (which may mark it read) obtain separate, current operator approval for that exact conversation/thread; before selecting **Mark unread**, obtain a second separate approval for the exact message. If either approval is absent, do not perform that setup action; use existing evidence and leave the state UNKNOWN. The Gradle capture task itself remains passive: it does not click, open, scroll, send, reply, react, or mark anything read.

## Important finding from the 2026-11-30 capture

The three visible Threads roots in the supplied schema-v6 snapshot all point to conversation `C0CK3QVB8AC`. They are three threads in the same conversation, not three independent conversations. Opening one thread may clear the conversation's unread state for all three. Do not assume the other two remain UNREAD after reading one.

Slack's own help says that threads with unread replies appear at the top of Threads and that an individual reply can be marked unread after it has been read. Use that explicit per-message action to recreate one controlled UNREAD example after creating a READ example. See [Use threads to organize discussions](https://slack.com/help/articles/115000769927-Use-threads-to-organize-discussions).

## Prepare the pair

Use the primary Sphinx Lab account in the dedicated capture browser. No second account and no new test message are required.

1. Start the capture task below and sign in as the primary account in the dedicated Chromium window. At the `READY` prompt, type `READY`. The process then waits at `CAPTURE`; leave it running.
2. In that browser, manually open the global **Threads** destination.
3. Only after separately approving this exact read-state action, choose one existing thread entry and open it to read the latest reply. This may mark the conversation read and is the intended operation that creates the READ reference. Since all three current examples belong to `C0CK3QVB8AC`, Slack may clear unread state for all three; that side effect must be included in the approval.
4. Return to the global **Threads** list. Only after obtaining a separate approval for the exact second message, open its **More actions** menu and select **Mark unread**. This explicitly mutates that reply's read state; approval for the previous read/open operation does not authorize it.
5. Do not open the newly marked-unread reply again. Keep the global Threads list visible and make sure both the READ entry and the UNREAD entry are in the visible viewport. Marking a reply unread may move its thread to the top of the list.
6. Return to the terminal and type `CAPTURE` immediately. The capture utility snapshots the currently visible view without interacting with Slack.

The manual open/read and **Mark unread** actions are deliberate test-data mutations in the synthetic Sphinx Lab workspace. They are not performed by Sphinx automation and are **not authorized by this runbook**. Each action requires its own separate, current approval for the exact target and expected side effect. Do not use personal or production conversations.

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

- `true`: the element or one of its four nearest ancestors has an `aria-label`, `data-qa`, `data-testid`, or class token containing an explicit `unread` marker.
- `false`: no such marker was observed in that bounded ancestor search.

This boolean is privacy-preserving reconnaissance metadata. **A false value on one node does not mean READ by itself.** In the Threads reader, explicit markers are scoped to the selected list and attached to the following virtual row/thread. After correlation with this independently labelled pair, a marker associated with a thread group maps to UNREAD, even if other group fields are partial. READ requires a latest visible reply, a matching composer boundary confirming that the thread group is complete, no group-scoped marker, and at least one explicit unread marker observed elsewhere in the same selected Threads list. All other cases remain UNKNOWN, including marker-less lists, root-only entries without a marker, and partial groups without a matching boundary. Typography, generic badges, and markers outside the Threads list are not read-state signals.

When sharing the capture, also state which visible root is the READ reference and which is the UNREAD reference, using its visible position and conversation context. This operator label is required because message text and user-facing names are deliberately omitted from the JSON.
