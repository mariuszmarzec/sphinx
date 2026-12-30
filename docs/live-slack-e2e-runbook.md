# Live Slack E2E validation — Sphinx Lab

**Status:** procedural runbook only; live mutation acceptance remains pending. This document does **not** grant blanket authorization for any Slack write.
**Workspace:** synthetic Sphinx Lab, Slack workspace ID `T0CJ373PAR1`.
**Scope:** Sphinx Desktop, MCP and Playwright integration paths. Never use personal or production Slack.

**Current Sphinx Lab acceptance fixture (2026-12-26):** The continuation target documented by issues [#349](https://github.com/mariuszmarzec/sphinx/issues/349) and [#351](https://github.com/mariuszmarzec/sphinx/issues/351) is workspace `T0CJ373PAR1` at `https://app.slack.com/client/T0CJ373PAR1`. The already-existing Group DM is `C0D14PH3BG8`; use it as the conversation fixture and do not create another group. These identifiers are acceptance-fixture facts, not permission to write.

For this continuation, the authenticated runtime browser profile already exists at `~/.local/share/sphinx/playwright-slack-profile`. Before attaching to or launching against it, prove that the old #349 worker is stopped and no other process owns/uses the profile. If either fact cannot be established, stop without opening Chromium or touching the profile. Preserve this profile: do not delete, reset, clone, export, or inspect cookies, tokens, local storage, browser storage, or secrets. The separately named `slack-workspace-recorder-profile` and `slack-ui-inventory-profile` are capture-utility profiles; their existence or absence does not establish whether the runtime profile above exists.

When an active issue specifies a workspace/conversation, use those exact IDs. Do not silently substitute IDs from another Slack configuration or change the Sphinx config to make a mismatch disappear. Report a real disagreement between the task, issue, and runtime config as a blocker.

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

Run Sphinx Desktop with a dedicated Sphinx Lab configuration and persistent browser profile. Do not reuse the personal Slack browser profile. Keep automatic replies and proactive/automatic messages disabled.

For the current #349/#351 continuation, use the existing authenticated runtime profile `~/.local/share/sphinx/playwright-slack-profile` after the ownership preconditions at the top of this runbook are proven. Do not create a replacement profile merely because a different capture utility uses a different profile path. The crawler and passive inventory profiles are separate tools, not evidence that the Sphinx runtime profile is missing.

Verify the supported read surfaces:
1. `sphinx_search_users`: search known/live-observed users by display name, exact user ID, real name or username; ambiguous results must remain candidates.
2. `sphinx_resolve_destination`: exact workspace-scoped user/channel/DM resolution; ambiguous display names must return candidates, never auto-select.
3. `sphinx_recent_messages`: recent cached messages and pagination/deduplication behavior.
4. `sphinx_conversation_history`: bounded history for the exact conversation ID and kind, including normalized thread context where selectors support it.
5. `sphinx_message_by_permalink`: exact workspace-host permalink lookup; out-of-range or ambiguous targets must fail closed.
6. `sphinx_thread_by_permalink`: cache-only resolution of an observed root/reply permalink; a cache miss must not trigger navigation or a browser scan.
7. `sphinx_unread_conversations`: already-visible sidebar state only; confirm that unknown state remains UNKNOWN and that the tool does not open conversations.
8. `sphinx_threads_view` and `sphinx_navigate_threads_view`: inspect the already-open global Threads view, then separately verify the explicit navigation path and its read-state side effects.

Do not infer READ/UNREAD from typography, boldness or generic badges. Message-level unread filtering remains unsupported unless the provider has an independently validated state signal. Preserve the observed UNKNOWN cases in the result rather than forcing a PASS.

## 3. Live manual-send test through Desktop confirmation

The repository-owned Slack provider resource keeps `sendMessagesEnabled=false` by default, and `workspace.security.outboundAllowlistRegex` is empty by default. A provider capability or allowlist is a technical gate, **not operator authorization**. For a dedicated Sphinx Lab workspace config only, and only after the exact one-shot send has been separately authorized:
- set the workspace ID/URL and the correct test-user ID;
- use a dedicated Sphinx browser profile;
- enable manual sending only for the test profile;
- configure a narrow outbound allowlist for the exact synthetic test destination (not all workspaces/channels);
- keep automatic messages and automatic replies disabled;
- leave `threadRepliesEnabled=false` unless a separate exact thread-reply operation has independently been authorized.

Before clicking Desktop Confirm, the operator must separately approve exactly one send to the exact workspace and conversation ID/kind, with the exact body displayed in the Desktop panel. The operator then confirms that same destination and body once. No other destination, body, send or reply is covered by that approval. Preparing a local proposal is not permission to send.

Test sequence:
1. Resolve the exact test destination with `sphinx_search_users` (for an individual user) or `sphinx_resolve_destination` (for a typed user/channel/group-DM destination).
2. Send an allowlisted exact target with `sphinx_send_message`, or prepare a non-allowlisted but policy-valid proposal with `sphinx_prepare_manual_send`; use a unique marker such as `SPHINX-LIVE-E2E-<run-id>`.
3. Review the exact workspace, recipient, canonical destination and body in the Desktop panel.
4. Confirm once in Desktop.
5. Verify the message appears exactly once in the intended Sphinx Lab conversation and that the durable audit contains the exact target and outcome.
6. Verify replay/idempotency through the proposal/request path without generating a second message.

An ambiguous provider click/result is not retried. Inspect Slack and the durable proposal/audit state before any further action.

## 3.1 Live thread-reply acceptance (synthetic Sphinx Lab only)

Thread replies use the explicit `ThreadReference` path and the repository-owned `threadRepliesEnabled` capability. The provider resource keeps it false. Enabling this capability alone does not grant authorization: the workspace-scoped outbound allowlist, durable audit and final policy recheck still apply.

The remaining live acceptance is described by [`scripts/slack-thread-reply-acceptance.py`](../scripts/slack-thread-reply-acceptance.py); see [the one-shot runner instructions](slack-thread-reply-acceptance.md). Its `--execute` path is a mutating operation against one fixed synthetic target, not a reusable grant. It may be invoked only after separate, current authorization for that exact reply and content. The runner verifies the exact before/after Threads entry and matching durable SQLite audit row, refuses to send again after any prior send attempt and never retries an ambiguous operation. It does not authorize other sends, reactions, destinations, or personal/production Slack operations.

Before enabling it for the dedicated Sphinx Lab test profile:
1. Use only an exact synthetic CHANNEL, USER/1:1 DM or GROUP_DIRECT_MESSAGE thread and obtain explicit operator authorization for one exact reply.
2. Supply the root's exact conversation ID and kind independently from the destination. For a 1:1 DM, destinationKind=USER and destinationId=U... identify the peer, while threadConversationId=D... and threadConversationKind=DIRECT_MESSAGE identify the DM conversation. For a channel or Group DM, the destination ID must equal the root conversation ID (C... or G...).
3. Sphinx opens or verifies the exact destination conversation through the guarded navigation path, confirms positive READ state and peer identity (or the complete Group DM participant set), and opens the thread pane from the exact root message. The global Threads feed is not required.
4. The thread composer must be unique and bound to that exact conversation/root. The sender verifies the draft and Send control, performs one authorized click, and confirms the new reply under the same root.
5. If the click or verification result is ambiguous, do not retry. Inspect Slack and the durable audit first; a second attempt could duplicate a reply.

The MCP send tool requires all three thread fields together: threadRootTimestamp, threadConversationId and threadConversationKind. Missing or inconsistent thread metadata is rejected; it is never converted into a top-level DM. A 1:1 DM reply requires exact peer identity evidence, and a Group DM reply requires the live complete participant set from that exact group header. The shipped Slack implementation profile remains default-off until the live READ and selector evidence is captured and reviewed. Do not enable it for a personal/production Slack workspace.

For a standalone 1:1 DM thread-reply run, pass -PslackLiveE2EDestinationKind=USER, -PslackLiveE2EDestinationId=<exact-peer-U-id>, -PslackLiveE2EThreadConversationId=<exact-D-id>, -PslackLiveE2EThreadConversationKind=DIRECT_MESSAGE, -PslackLiveE2EThreadRoot=<exact-root-ts>, plus the exact message, request ID and one-shot authorization. CHANNEL and GROUP_DIRECT_MESSAGE use matching destination/thread conversation IDs and their corresponding PUBLIC_CHANNEL/PRIVATE_CHANNEL or GROUP_DIRECT_MESSAGE kind.


## 3.2 Compound send-then-thread-reply E2E scenario

The `send-and-thread-reply` case in [the Slack E2E scenario catalog](slack-e2e-scenarios.md) verifies the complete sequence against one exact USER, CHANNEL or GROUP_DIRECT_MESSAGE destination:

1. Resolve exactly one canonical destination in the configured Sphinx Lab workspace.
2. Send the first body with its own request ID and verify that the provider returns a top-level message bound to that destination.
3. Build the second send's `ThreadReference` directly from the returned root `MessageReference`; do not guess a timestamp or search for a lookalike message.
4. Send the distinct reply body with a different request ID.
5. Verify the returned reply carries the same root reference and conversation identity.

The invocation requires both `-PslackLiveE2EAuthorizeSend=true` and `-PslackLiveE2EAuthorizeThreadReply=true`. These are separate one-shot approvals for the root send and the reply; the first flag does not authorize the second operation. Both exact bodies, the destination and both request IDs must be reviewed before running. The app/API connector's allowlist, identity, READ, capability and durable-audit checks remain authoritative.

If the root send succeeds but the reply is blocked or cannot be verified, the runner records a partial mutation and stops. It never retries the root send or the thread reply. A failed/ambiguous result must be inspected in Slack and in the durable audit before any further operation. The default runtime profile stays fail-closed until the required capture-backed selectors and live READ evidence exist.

## 4. Live emoji reaction ADD/REMOVE test

The conditional `sphinx_modify_emoji_reaction` tool uses a durable request-ID claim; an ambiguous or in-flight operation must not be retried. ADD and REMOVE require independent exact approvals.

The reaction proposal tool is conditional. It is available only when the proposal service and complete live reaction capability are ready, including exact message/conversation identity, positive READ-state evidence, a complete selector profile and outbound authorization. The example config deliberately leaves the live READ attribute/value and reaction selectors unset. Offline/mock selector values are not live Slack evidence. An UNREAD value is optional; when absent, non-READ values remain UNKNOWN.

**Current continuation target:** use only workspace `T0CJ373PAR1` and the already-existing Group DM `C0D14PH3BG8` identified above. Do not create another group. The authenticated runtime profile for this continuation is `~/.local/share/sphinx/playwright-slack-profile`; prove profile ownership before use and preserve it. For TEST-ONLY issue #351, do not edit application source, tests, runtime configuration, documentation, branches or commits. If required live selectors or READ configuration are absent, record the exact blocker and stop that test path.

**Authorize ADD and REMOVE independently.** Before preparing ADD, obtain current approval for the exact workspace, conversation, message and emoji. A successful ADD or its Desktop confirmation does not authorize REMOVE. Before preparing REMOVE, obtain a new approval for that same exact target and emoji. If approval, identity, READ state, selector ownership or provider outcome is ambiguous, stop without mutation.

A previous all-READ operator attestation is historical and is not proof of the current target state. For passive capture/manual review, use an already-READ synthetic target and record its exact identity and visible state. Do not locate or manufacture an UNREAD conversation just to obtain a contrasting sample. Do not infer READ from typography or generic badges; if the exact target lacks current machine-verifiable positive READ evidence, keep the reaction capability blocked.

The connector requires a positive-READ-only signal: configure `conversationReadStateAttribute` and its exact `conversationReadValue`; `conversationUnreadValue` is optional and is used only to label an exact UNREAD value. When the optional UNREAD value is absent, every non-READ or missing value remains UNKNOWN and is blocked. Keep the reaction capability BLOCKED until the positive READ attribute/value are captured from the live DOM and configured; never bypass the guard or invent selector values.

### Capture and configure the live safety gates

Before any separately authorized mutation:

1. Treat the existing Dec 17/24 sanitized snapshots, summarized in [`slack-emoji-reactions-acceptance.md`](slack-emoji-reactions-acceptance.md), as evidence of rendered reaction chips, the Add reaction affordance and picker structure only. The target-bound `captureSlackUiInventory` flow in §1.1 verifies one exact Threads root and its empty composer; it is not a generic reaction-picker capture. Do not use the old unscoped command or open a message action under that flow.
2. The Dec 24 read-only capture shows an existing operator-owned `:100:` reaction with `aria-pressed="true"` on message `C0CK3QVB8AC / 1794935682.674949`. The provider read independently showed that reaction. This is **pre-existing state**, not evidence that Sphinx performed ADD. Do not use that already-reacted message/emoji pair as a fresh ADD acceptance target; use one clearly disposable synthetic message and an emoji not already owned by the operator.
3. Do not confuse the global Threads read-state capture with the conversation-sidebar gate. [`slack-read-state-evidence-capture.md`](slack-read-state-evidence-capture.md) captures the already-visible Threads list and records operator annotations; it does not supply `conversationReadStateAttribute`. For sidebar reconnaissance, use [`slack-sidebar-read-state-evidence-capture.md`](slack-sidebar-read-state-evidence-capture.md) and the `captureSlackSidebarReadStateEvidence` Gradle task. That new capture records only visible conversation IDs/kinds and sanitized candidate attributes; it does not classify READ, and its output is not itself an accepted selector. Do not infer READ from the absence of an unread marker, typography, font weight or generic badge. Keep the reaction capability blocked unless the exact target has a positively observed machine-readable READ signal and matching runtime configuration.
4. The captured Slack picker was a `role="dialog"` with emoji grid entries and did not expose message/conversation owner attributes. The default `EXPLICIT_TARGET_ATTRIBUTES` mode requires both `pickerMessageIdAttribute` and `pickerConversationIdAttribute`. `CAUSAL_SINGLETON` is an opt-in alternative only when the live run proves there was no visible picker before the exact message's Add reaction click, exactly one visible picker afterwards, and the same DOM node immediately before the emoji click. The picker root selector must match the captured dialog root (`[role="dialog"]`); the currently supplied `[role="grid"]` is not established as the root by that capture and can leave the causal picker-root count at zero. The emoji options are the descendant `button[role="gridcell"][data-qa="emoji_list_item"][data-name]` entries. Reconfirm this structure in the current live session before changing runtime config.
5. The reaction profile must be complete: exact message container and conversation binding; a unique reaction region even when it contains no chips; reaction button and emoji attribute; exactly one operator-owned-state strategy; Add reaction button; picker root, emoji item and emoji attribute; and one valid picker ownership mode. Capture values from the actual Slack DOM. Do not guess or copy mock selectors.
6. Keep the outbound allowlist narrow to the exact synthetic test workspace/conversation. The example config remains deny-all. A technical allowlist, an old broad attestation or Desktop Confirm does not replace current operation-specific approval.

### ADD/REMOVE sequence

After the evidence and authorization gates above pass:

1. Use the existing Group DM `C0D14PH3BG8`; do not create a conversation. Identify one clearly disposable synthetic message and capture its exact workspace, conversation ID/kind and message ID/timestamp. If creating the message requires a separate send, obtain approval for that exact send and body first.
2. Confirm that the exact conversation has positive READ evidence and that the running Sphinx configuration actually contains the matching attribute/value pair. Do not rely on an operator attestation or an on-disk config that the running Desktop process has not loaded.
3. Prepare ADD with `sphinx_modify_emoji_reaction` for an unused emoji and the exact message identity. MCP only creates a durable proposal; it does not navigate Slack, click the picker or mutate the workspace.
4. Review the exact workspace, conversation, message, emoji and ADD action in Sphinx Desktop. After the separate current approval, confirm that exact proposal once.
5. Verify the operator-owned reaction appears on that exact message (`aria-pressed="true"` or the currently documented equivalent), and retain matching provider result and durable audit evidence. Do not proceed to REMOVE without positive post-state proof.
6. Obtain a new, separate approval for REMOVE. Prepare and review a new exact REMOVE proposal in Desktop, then confirm it once.
7. Verify the operator-owned reaction is absent (`aria-pressed="false"` or no matching chip in a uniquely observed reaction region) and retain matching provider and audit evidence.
8. Check idempotent no-op behavior only after verifying current state. Never retry an ambiguous click or a durable `CONFIRMING` proposal.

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