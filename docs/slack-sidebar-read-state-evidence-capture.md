# Slack sidebar READ-state evidence capture

## Purpose

This utility inspects the **already-visible conversation sidebar** to find candidate DOM attributes that could provide the positive READ signal required by emoji reactions.

This is different from `captureSlackReadStateEvidence`, which inspects the global Threads list and exports visible thread/message content. A READ annotation on a Threads entry is not a substitute for a machine-readable READ attribute on the conversation sidebar row used by `conversationReadStateAttribute`.

## What it captures

The output contains:

- the configured workspace ID and host;
- visible sidebar conversation IDs and conversation kinds;
- attribute names on each sidebar row;
- candidate state attributes on the row and its descendants;
- exact values only for bounded state-related enum attributes (read/unread, selected, muted, badge/activity flags) when the value is one of `read`, `unread`, `true`, `false`, `1`, `0`, `yes`, or `no`;
- otherwise, a bounded classification such as `CONTAINS_UNREAD`, `CONTAINS_READ`, `SELECTION_FLAG_FALSE`, or `VALUE_REDACTED`;
- a bounded `structuralMarkers` inventory containing only tag names, roles, attribute names, and safe CSS/data-qa/data-testid tokens from the row and its descendants;
- `unreadMarkerDetected` and `badgeMarkerDetected`, with descendant inspection matching the production sidebar marker scan.

The utility does **not** export conversation names, accessible-label text, title text, message text, screenshots, cookies, browser storage, or network traffic. It does not derive READ from the absence of an unread marker. Selection and muted attributes are reported as such, never treated as READ. Structural CSS/data tokens are allowlisted identifier-shaped values only. Candidate attributes are observations, not an accepted production selector until the exact row/attribute/value semantics have been independently confirmed.

## Run (WSL / Linux)

Run from the Sphinx repository root:

```bash
./gradlew :connectors:slack:captureSlackSidebarReadStateEvidence \
  -PslackWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackSidebarReadStateProfile="$HOME/.local/share/sphinx/slack-browser-profile" \
  -PslackSidebarReadStateOutput="$HOME/.local/share/sphinx/slack-sidebar-readstate-evidence" \
  -PslackSidebarReadStateTargetConversationId=C0D14PH3BG8
```

Omit `slackSidebarReadStateTargetConversationId` to capture all visible conversation rows without requiring one particular row to be present.

The task reuses the established persistent Chromium profile at `~/.local/share/sphinx/slack-browser-profile`; it does not create a second profile or require a new login. Close any other Chromium instance using this profile before running the task, but do not delete, reset, or copy the profile. At startup the task navigates to the configured workspace root. Slack may restore the last selected conversation automatically; this is why the capture accepts either the exact workspace-root route or one exact conversation route belonging to the configured workspace. You do not need to edit the URL manually or open/select a conversation yourself.

At the `READY` prompt, confirm only when the workspace shell and sidebar are visible. The capture itself does not click, hover, scroll, send, react, or deliberately select a conversation. **Important:** when Slack restores a selected conversation, loading that route may have changed its read state as a Slack side effect. The JSON records `selectedConversationId`, `targetConversationIsSelected`, `selectedConversationMayHaveBeenMarkedReadOnPageLoad`, and `readStateMutationAssessment`. Do not use the selected row as evidence of its pre-capture READ state. `readStateMutated` is set to `null` in that case because the side effect cannot be verified from this passive capture.

The capture still fails closed for a different workspace/host, an invalid route, an empty sidebar, or a target ID that is not present in the visible rows. It never performs a Slack click, hover, scroll, send, or reaction.

## Output

Default output:

- `~/.local/share/sphinx/slack-sidebar-readstate-evidence/sidebar-read-state-evidence.json`

Default profile:

- `~/.local/share/sphinx/slack-browser-profile`

The JSON is small and contains only allowlisted structural metadata. Review it before sharing. Never share the browser profile.

## How to interpret the result

1. Find the exact target conversation ID and verify its conversation kind.
2. Check whether a candidate attribute is present directly on the row or only on a descendant. The current production reader reads `conversationReadStateAttribute` from the row itself; a descendant-only marker cannot be configured without a corresponding reader change. The structural inventory now shows the safe `data-qa`, `data-testid`, role and class tokens needed to identify candidate descendants.
3. For a boolean candidate such as `data-read-state=false`, establish which value means READ using independently known current state. Do not infer it from boldness, color, typography, or the absence of an unread badge.
4. If the only candidate is a descendant unread badge, that is evidence for UNREAD detection only. It does not establish a positive READ value. A generic badge marker may also be unrelated to read state, so inspect its structural context and do not classify it on its own.
5. Keep `conversationReadStateAttribute` and `conversationReadValue` unset until a stable, machine-readable positive READ signal is established. If the capture finds no such signal, the reaction capability must remain unavailable rather than weakening the safety gate.

The artifact does not itself configure Sphinx. After reviewing it, update the runtime config only with the exact evidence-backed selector/value and restart Sphinx Desktop so the connector reloads the configuration.
