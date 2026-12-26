# Live Slack E2E validation — Sphinx Lab

**Status:** procedural runbook only; live mutation acceptance remains pending. This document does **not** grant blanket authorization for any Slack write.
**Workspace:** synthetic Sphinx Lab, Slack workspace ID `T0CJ373PAR1`.
**Scope:** Sphinx Desktop, MCP and Playwright integration paths. Never use personal or production Slack.

**Per-operation authorization is mandatory.** Before each send, thread reply, reaction ADD, reaction REMOVE, edit, delete, conversation creation or read-state mutation, obtain a separate, current operator approval for the exact operation, workspace, destination/conversation ID and kind, target message where applicable, and exact message body or emoji. Review those exact values before the operation's Desktop confirmation. Approval for one operation does not authorize another: in particular, ADD does not authorize REMOVE, and a channel send does not authorize a thread reply. A historical broad authorization, this runbook, a test configuration, a non-empty allowlist or a previous Desktop confirmation is not continuing permission. The Desktop Confirm is an additional product gate, not a substitute for the required exact operator approval.

**Historical test-fixture note (not a current guarantee):** a previous operator attestation stated that conversations in `T0CJ373PAR1` were READ. Do not treat that statement as current state. Revalidate the exact target using machine-verifiable evidence before any app-driven operation. Do not search for or create an UNREAD conversation merely to satisfy a selector check. An attestation does not configure or bypass Sphinx's machine-verifiable read-state guard.

## 1. Separate the crawler from product write tests

The Gradle task `crawlSlackWorkspace` is a **workspace discovery and evidence-capture crawler**, not a full mutating E2E runner. Its current configuration intentionally:
- permits classified navigation to channels, DMs and Threads, accepting that Slack may mark conversations read;
- disables form/composer interactions and controls inside menus, dialogs and pickers;
- blocks message/workspace mutations;
- skips unknown provider controls and retains coverage blockers in the final report.

The Slack adapter also classifies send, edit/delete, reaction, invite, join/leave and upload actions as forbidden to this generic crawler. Do not set `allowStateChangingActions=true` to turn it into a test bot: that global switch would enable broad state-changing clicks, not a narrow test case.

Run the bounded navigation crawl from the repository root:

```bash
./gradlew :connectors:slack:crawlSlackWorkspace \
  -PslackRecorderWorkspaceUrl=https://app.slack.com/client/T0CJ373PAR1 \
  -PslackRecorderWorkspaceId=T0CJ373PAR1 \
  -PslackRecorderProfile="$HOME/.local/share/sphinx/slack-workspace-recorder-profile" \
  -PslackRecorderOutput="$HOME/.local/share/sphinx/slack-workspace-recorder-live"
```

Sign in only in the visible dedicated Chromium window when prompted. The crawler starts after the authenticated workspace is detected. It is configured for up to 750 states, 8,000 actions, depth 8 and 30 minutes. It can change read state as a navigation side effect; it will not deliberately click mark-read/mark-unread controls.

Review the final `manifest.json` before calling the crawl complete. Record:
- `automaticCrawl.status` and the final report;
- `coverageComplete` and `workspaceCoverageComplete` separately;
- `workspaceCoverageBlockers`, `unvisitedViewNodes`, `unvisitedViewVisits`;
- `skippedByReason`, especially `provider-action-unclassified`, `workspace-state-changing-actions-skipped`, restoration failures and scroll-sampling limits;
- exact state/action counts and the run's output directory.

`coverageComplete=true` means the discovered visit queue drained; it does not prove complete historical message export. `workspaceCoverageComplete=true` is the stronger discovered-workspace coverage signal, but virtualized older history can still be incomplete.

## 1.1 Capture target-bound thread-pane evidence before write tests

`captureSlackUiInventory` now requires an exact target conversation ID and root message timestamp. The older generic invocation without those arguments is no longer valid and fails closed. Use the target-bound passive flow documented in [`slack-thread-reply-structural-capture.md`](slack-thread-reply-structural-capture.md):

```bash
./gradlew :connectors:slack:captureSlackUiInventory \
  -PslackWorkspaceUrl=https://sphinx-lab.slack.com \
  -PslackWorkspaceId=T0CJ373PAR1 \
  -PslackInventoryProfile="$HOME/.local/share/sphinx/slack-ui-inventory-profile" \
  -PslackInventoryOutput="$HOME/.local/share/sphinx/slack-thread-reply-evidence" \
  -PslackInventoryTargetConversationId=C0CK3QVB8AC \
  -PslackInventoryTargetRootTimestamp=1794935682.674949
```

At `READY`, sign in to Sphinx Lab in the visible dedicated Chromium window. In the browser, manually open the global **Threads** view and the exact target root (`C0CK3QVB8AC` / `1794935682.674949`). Leave its matching reply composer visible and empty, then type `CAPTURE` in the terminal. Do not type a draft, click Send, open a message action, scroll history, change read state, or change a reaction. The collector does not navigate, click, hover, scroll, or mutate Slack.

The capture fails closed unless the live DOM proves an available global Threads content view, exactly one observation of the requested root, exactly one matching snapshot entry, and at least one visible matching empty composer. Review `manifest.json` and confirm `threadPaneEvidence.status` is `AVAILABLE`, `messageTextExported=false`, `formValuesExported=false`, `cookiesOrBrowserStorageExported=false`, `networkRequestsUsed=false`, and `mutatingMessageActionsUsed=false`. Share only the reviewed structural JSON and manifest; never share the browser profile.

This capture proves only the exact visible thread pane and its empty composer. It does **not** prove long/virtualized history, provider or UI pagination, terminal history completeness, current runtime safety flags, or live reply acceptance.

**Reaction-selector limitation:** this target-bound flow is not a generic toolbar/picker capture and must not be used with the old instructions to open **Add reaction**. The previously reviewed read-only reaction-chip and picker snapshots are summarized in [`slack-emoji-reactions-acceptance.md`](slack-emoji-reactions-acceptance.md). They prove rendered UI structures only; they do not prove live ADD/REMOVE or supply guessed selector values. Keep the reaction capability disabled when any required live selector or READ gate is unknown.
## 2. Live read-path tests through Sphinx

Run Sphinx Desktop with a dedicated Sphinx Lab configuration and its own persistent browser profile. Do not reuse the personal Slack browser profile. Keep automatic replies and proactive/automatic messages disabled.

Verify the supported read surfaces:
1. `sphinx_resolve_destination`: exact workspace-scoped channel/DM ID resolution; ambiguous display names must return candidates, never auto-select.
2. `sphinx_recent_messages`: recent cached messages and pagination/deduplication behavior.
3. `sphinx_conversation_history`: bounded history for the exact conversation ID and kind, including normalized thread context where selectors support it.
4. `sphinx_message_by_permalink`: exact workspace-host permalink lookup; out-of-range or ambiguous targets must fail closed.
5. `sphinx_unread_conversations`: already-visible sidebar state only; confirm that unknown state remains UNKNOWN and that the tool does not open conversations.
6. `sphinx_threads_view` and `sphinx_navigate_threads_view`: inspect the already-open global Threads view, then separately verify the explicit navigation path and its read-state side effects.

Do not infer READ/UNREAD from typography, boldness or generic badges. Message-level unread filtering remains unsupported unless the provider has an independently validated state signal. Preserve the observed UNKNOWN cases in the result rather than forcing a PASS.

## 3. Live manual-send test through Desktop confirmation

The baseline example config defaults to `sendMessagesEnabled=false` and an empty outbound allowlist. A config flag or allowlist is a technical capability gate, **not operator authorization**. For a dedicated Sphinx Lab test config only, and only after the exact one-shot send has been separately authorized:
- set the workspace ID/URL and the correct test-user ID;
- use a dedicated Sphinx browser profile;
- enable manual sending only for the test profile;
- configure a narrow outbound allowlist for the exact synthetic test destination (not all workspaces/channels);
- keep automatic messages and automatic replies disabled;
- leave `threadRepliesEnabled=false` unless a separate exact thread-reply operation has independently been authorized.

Before clicking Desktop Confirm, the operator must separately approve exactly one send to the exact workspace and conversation ID/kind, with the exact body displayed in the Desktop panel. The operator then confirms that same destination and body once. No other destination, body, send, reply or reaction is covered by that approval. Preparing a local proposal is not permission to send.

Test sequence:
1. Resolve the exact test destination with `sphinx_resolve_destination`.
2. Prepare a single synthetic message with `sphinx_prepare_manual_send`; use a unique marker such as `SPHINX-LIVE-E2E-<run-id>`.
3. Review the exact workspace, recipient, canonical destination and body in the Desktop panel.
4. Confirm once in Desktop.
5. Verify the message appears exactly once in the intended Sphinx Lab conversation and that the durable audit contains the exact target and outcome.
6. Verify replay/idempotency through the proposal/request path without generating a second message.

An ambiguous provider click/result is not retried. Inspect Slack and the durable proposal/audit state before any further action.

## 3.1 Live thread-reply acceptance (synthetic Sphinx Lab only)

Thread replies use the explicit `ThreadReference` path and the dedicated `slack.threadRepliesEnabled` opt-in. The example config keeps it false. Enabling this setting alone does not grant authorization: the shared outbound allowlist, durable audit and final policy recheck still apply.

The remaining live acceptance is described by [`scripts/slack-thread-reply-acceptance.py`](../scripts/slack-thread-reply-acceptance.py); see [the one-shot runner instructions](slack-thread-reply-acceptance.md). Its `--execute` path is a mutating operation against one fixed synthetic target, not a reusable grant. It may be invoked only after separate, current authorization for that exact reply and content. The runner verifies the exact before/after Threads entry and matching durable SQLite audit row, refuses to send again after any prior send attempt and never retries an ambiguous operation. It does not authorize other sends, reactions, destinations, or personal/production Slack operations.

Before enabling it for the dedicated Sphinx Lab test profile:
1. Use only a synthetic test channel/thread and obtain explicit operator authorization for one exact test reply.
2. Keep the active UI on the global Threads view. The root must be present exactly once and the baseline must expose a known latest-reply timestamp; otherwise sending fails closed.
3. Confirm the capture-backed reply composer is present for the exact channel/root. Slack renders two composer copies (Threads card and detail pane); both must agree on the exact draft and Send state. Sphinx clicks only the Send control inside the canonical Threads card.
4. Send one unique marker once. The sender takes a fresh Threads snapshot under the same browser-profile lock and returns success only when the exact body, operator author, newer reply timestamp and exact root are verified.
5. If the click or verification result is ambiguous, do not retry. Inspect Slack and the durable audit first; a second attempt could duplicate a reply.

The current implementation is restricted to channel threads. DM/group-DM thread replies remain unsupported pending explicit peer-identity evidence. After acceptance, disable the test-only setting again; do not enable it for a personal/production Slack workspace.

## 4. Live emoji reaction ADD/REMOVE test

The reaction proposal tool is conditional. It is available only when the complete live selector profile, exact message/conversation identity, positive READ-state evidence and outbound authorization are configured. The example config deliberately leaves the positive live READ attribute/value pair unset and does not provide reaction selectors; offline mock selectors are not live Slack evidence. An UNREAD value is optional; when absent, non-READ values remain UNKNOWN.

**Authorize ADD and REMOVE independently.** Before preparing ADD, obtain approval for the exact workspace, conversation, message and emoji. A successful ADD or its Desktop confirmation does not authorize REMOVE. Before preparing REMOVE, obtain a new approval for that same exact target and emoji. If approval, identity, READ state, selector ownership or provider outcome is ambiguous, stop without mutation.

A previous all-READ operator attestation is historical and is not proof of the current target state. For passive capture/manual review, use an already-READ synthetic target and record its exact identity and visible state. Do not locate or manufacture an UNREAD conversation just to obtain a contrasting sample. Do not infer READ from typography or generic badges; if the exact target lacks current machine-verifiable positive READ evidence, keep the reaction capability blocked.

This does not satisfy the Sphinx runtime gate by itself. App-driven ADD/REMOVE must still pass the actual code-level positive READ check and final authorization. The connector accepts a positive-READ-only signal: configure `conversationReadStateAttribute` and its exact `conversationReadValue`; `conversationUnreadValue` is optional and is used only to label an exact UNREAD value. When the optional UNREAD value is absent, every non-READ or missing value remains UNKNOWN and is blocked. Keep the reaction capability BLOCKED until the positive READ attribute/value are captured from the live DOM and configured; do not bypass the guard or invent selector values.

### Capture and configure the live safety gates

Before any separately authorized mutation:

1. Treat the existing Dec 17/24 sanitized snapshots, summarized in [`slack-emoji-reactions-acceptance.md`](slack-emoji-reactions-acceptance.md), as evidence of rendered reaction chips, the Add reaction affordance and picker structure only. The current target-bound `captureSlackUiInventory` flow in §1.1 verifies one exact Threads root and its empty composer; it is not a generic reaction-picker capture. Do not use the stale unscoped command or open a message action under that flow. The existing snapshots do not establish every live selector value or prove ADD/REMOVE.
2. For read-state reconnaissance, follow [`slack-read-state-evidence-capture.md`](slack-read-state-evidence-capture.md) in the dedicated Sphinx Lab workspace. Keep its limits explicit: it observes only the already-visible Threads view and does not scroll or open conversations. Its operator `R`/`U` annotations are independent human knowledge, not DOM-derived truth. Do not infer READ from the absence of an unread marker, typography, font weight, or a generic badge. Unless the exact target has a positively observed machine-readable READ signal and the corresponding configured values, keep the reaction capability blocked.
3. Confirm that the observed chip uses `aria-pressed` and that the current state is interpreted strictly (`true`/`false`; unknown values remain UNKNOWN). The earlier capture showed `false`. The required positive `true` evidence is produced and recorded by the Sphinx ADD post-state below; do not perform a manual reaction mutation just to manufacture it.
4. The captured Slack picker was a `role="dialog"` with emoji grid entries and did not expose message/conversation owner attributes. In that case configure `pickerOwnershipMode="CAUSAL_SINGLETON"` with both picker owner attributes null. The default `EXPLICIT_TARGET_ATTRIBUTES` mode still requires both exact owner attributes. Do not select the causal mode merely because it is convenient: its pre-click no-visible-picker and same-DOM-node checks must be verified by the live Sphinx Lab operation.
5. Keep the outbound allowlist narrow to the exact synthetic test workspace and conversation. The example config remains deny-all.
### ADD/REMOVE sequence

After the evidence gates above pass and the dedicated profile is configured:

1. Create a synthetic test message through the manual-send workflow above. Use its exact returned message ID/timestamp, conversation ID and conversation kind; do not guess an identity.
2. Confirm that the exact conversation has a positive READ state. The all-READ Lab attestation removes any need to locate an UNREAD sample, but it does not bypass the app-driven runtime READ gate; if that gate rejects, stop and leave the reaction unavailable. Sphinx must not navigate to another conversation to find it.
3. Prepare an ADD with `sphinx_modify_emoji_reaction` for one selected emoji that is not already owned by the operator. Review the exact target/action in Desktop.
4. Confirm once. Verify the reaction chip appears on the exact message and exposes `aria-pressed="true"`; record the provider result and audit entry. This is the required live positive operator-owned evidence. Do not proceed to REMOVE unless this post-state is positively observed.
5. Prepare REMOVE for the same exact message/emoji and confirm once.
6. Verify the operator-owned reaction is absent (`aria-pressed="false"` or no matching chip in a uniquely observed reaction region) and the provider result/audit records the exact target.
7. Check idempotent no-op behavior only after verifying the current reaction state. Never retry an ambiguous click or a durable `CONFIRMING` proposal.

For `CAUSAL_SINGLETON`, verify the UI ownership sequence during the same run: no visible picker before the exact message's Add reaction click, exactly one visible picker after it, and the same picker DOM node immediately before the final emoji selection. A pre-existing/competing dialog or a replacement node must fail closed.

Expected UI action counts are ADD=2 clicks (open picker + choose emoji), REMOVE=1 click (owned reaction chip), and already-satisfied no-op=0 clicks.

## 5. Explicit product-scope boundary

The current MCP surface includes reading messages/history/permalinks/Threads, destination resolution, manual-send preparation and emoji-reaction preparation. The verified thread-reply sender is a separately gated connector path; do not report the thread-reply capability as live-accepted until its exact one-shot Sphinx Lab operation has been separately authorized and passed. The product still does **not** expose general-purpose edit/delete-message tools or explicit mark-read/mark-unread tools. Native Slack edit/delete actions are not implicitly authorized for fixture setup or cleanup; each such operation requires its own exact approval and is not Sphinx feature verification.

## 6. Evidence and completion criteria

Keep live evidence distinct from offline fixture/CI evidence. For each tested capability, record:
- exact `main` commit SHA and app/config version;
- workspace ID (Sphinx Lab only), test conversation ID/kind and message timestamp/ID where applicable;
- operation/request ID, action, result and durable audit outcome;
- before/after state evidence and whether Slack changed read state;
- errors, retries (expected none after ambiguous clicks), skipped cases and unresolved selectors.

Never commit the dedicated browser profile, cookies, tokens, credentials or raw session material. Keep raw captures local and review them before creating sanitized fixtures.

A capability becomes **PASS** only when its live scenario was executed and the evidence above is available. Until then keep it **NOT RUN / NOT VERIFIED**, even when all offline tests and CI builds pass.