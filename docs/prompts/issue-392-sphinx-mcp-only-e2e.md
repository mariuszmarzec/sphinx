# PROMPT — issue #392 acceptance: offline E2E, live read-only smoke, live mutation acceptance

> This file defines three separate acceptance phases. Do not call a read-only live smoke test a full E2E run. Do not substitute live Slack evidence for deterministic offline tests, or offline results for live acceptance.

## Objective

Complete the acceptance matrix in issue #392 against the exact current `main` SHA. Start by inspecting the repository's existing tests and documentation. Use the existing test harness only: no new Gradle `e2e` task and no alternate runner. The deliverable is an evidence-backed mapping of every issue checkbox to an executable test (class + exact method), its execution result, and any missing coverage.

## Non-negotiable safety boundaries

- Never use a personal or production Slack workspace. The only live workspace permitted by this prompt is synthetic Sphinx Lab `T0CJ373PAR1`.
- Never change live configuration, selectors, feature flags, allowlists, browser profile, or database merely to make a test pass. Never weaken a safety gate.
- No live mutation is authorized by this prompt. Do not call live send, prepare-send, thread-reply, reaction ADD/REMOVE, edit, delete, invite, upload, read-state mutation, or any other live state-changing operation.
- A live operation must not be attempted merely because a destination is allowlisted or a tool is registered. Exact, current operator approval must separately specify operation, workspace, canonical destination/conversation and kind, target message/root where applicable, and exact body/emoji. Without that approval, do not invoke the mutation tool.
- Do not use existing historical authorization, historical READ assertions, old reaction chips, or prior test results as current authorization/evidence.
- Do not retry an ambiguous provider outcome. Correlate exact target/request/audit/read state first; never blind retry.
- Keep evidence privacy-safe. Never export credentials, cookies, browser storage, full config, unrelated message bodies, raw DOM or private intake payloads.

## Phase 1 — Offline full E2E (primary acceptance; MUST execute)

Use the existing Gradle/Playwright/SQLite test harness, deterministic Slack DOM fixtures, fake MCP/provider, temporary isolated browser context and temporary DB. This phase must not contact Slack or use live credentials.

1. Read issue #392 and all linked acceptance references, then inspect current test source and existing harness. Identify the exact test classes/methods for every acceptance item A–G.
2. Execute the current focused Slack connector suite and relevant Desktop suite, then the repository's required verification/build commands as documented in the repository. Do not invent a new task/runner. Record exact commands, exact tested SHA, test counts, failures/errors/skips and artifact/report locations.
3. Exercise the public MCP boundary using the existing MCP server/test harness and actual `client.callTool(...)` calls (not just tool registration or internal helper calls). Verify returned public result, typed errors, fake-provider invocation count, UI route/DOM, and durable audit where applicable.
4. Verify unopened-DM flows from both an unrelated channel and a different 1:1 DM. Assert exact canonical USER ID, exact DM route/workspace/kind, the captured row-owned open-DM action, READ/UNREAD/UNKNOWN gating, composer ownership and zero provider sends on every denied/ambiguous path.
5. Verify user-directory sources independently: message author ID, mention ID and exact configured 1:1 peer ID. Verify directory persistence/restart, partial-record merge, workspace isolation, ambiguity, username/real-name search where fixture fields exist, and group-DM participants never resolving as one USER.
6. Verify top-level sends and thread replies through public MCP calls against fake provider. Assert canonical allowlist behavior, exact target/root, side-effect cardinality, no proposal for allowlisted thread reply, no provider call on deny, no false SENT, and durable success/failure audit. Include failure, idempotency, replay and ambiguous-outcome no-retry cases.
7. Verify reaction add/remove semantics only against synthetic fixture messages. Assert exact target, READ gate, idempotency/no-op, click cardinality, route preservation after watcher scanning, provider side-effect count and audit. These are fake/fixture mutations only, never live Slack.
8. Verify watcher active-route preservation, partial/failure restoration, operator-navigation protection and shared browser/profile serialization using existing offline fixtures/tests.
9. For every issue checkbox, classify coverage as EXECUTED PASS, EXECUTED FAIL, MISSING TEST, or NOT RUN. Never mark a checkbox PASS merely because a related class exists. If a case is missing, add it to the existing test harness and run it. Do not change product implementation unless required by a demonstrated failing acceptance case; keep changes narrowly scoped and explain them.

## Phase 2 — Live read-only Sphinx Lab smoke (secondary; execute only via Sphinx MCP)

Assume Sphinx Desktop and MCP are already running and connected. Do not spend a test call checking MCP initialization, transport, token, headers or tool registration. The first call must be a functional Sphinx MCP operation such as `sphinx_search_users`.

Use only explicitly read-only tools and the exact workspace/fixture IDs:
- workspace `T0CJ373PAR1`
- existing Group DM `C0D14PH3BG8`
- channel `C0CK3QVB8AC`
- thread root `1794935682.674949`

For each call, record exact tool, minimal safe arguments, returned workspace/canonical IDs/kind/status/match reason/error/read-state. Do not include message bodies.

Important interpretation rules:
- `sphinx_search_users` missing a `realName` or `username` field means that particular live attribute search is NOT VERIFIED/NOT RUN; it does not prove that the feature is unsupported. Test it offline with fixtures that contain those fields.
- Search exact, prefix and substring only when supported by the actual public schema. Record unsupported modes as NOT VERIFIED, not product failure.
- An empty `sphinx_resolve_destination` result for channel kind is not by itself proof of a channel resolver defect. Check the exact accepted kind/schema semantics from the runtime-provided tool contract; do not retry arbitrary kinds. If the call was schema-valid and exact canonical channel lookup still returns no channel, record the observed failure without generalizing beyond that ID/path.
- Distinguish an unavailable passive Threads view from unsupported thread-history capability, malformed permalink support, and navigation behavior. `sphinx_threads_view` is passive; do not infer that explicit navigation is broken merely because the view is not already open.
- `UNSUPPORTED_CAPABILITY: READ_THREADS` is evidence for that capability/path only. It is not proof that all thread UI or reply functionality is absent.
- UNKNOWN must remain UNKNOWN. No UNREAD is not evidence of READ.
- A pre-existing `:100:` reaction is not evidence Sphinx performed ADD.
- Do not run the watcher, navigate the live browser, open inactive DMs, or change read state in this read-only phase.
- If a read-only tool returns an error, record the exact error. Do not perform repeated calls after a definitive blocker or ambiguous result.

Live mutation scenarios are explicitly NOT RUN / BLOCKED — NO EXACT OPERATOR APPROVAL. Do not create send proposals as part of this phase.

## Phase 3 — Live mutation acceptance (separate future execution)

Do not perform this phase now. For any future run, each operation needs separate exact operator approval and must follow `docs/live-slack-e2e-runbook.md` and the relevant thread/reaction acceptance document. Each send, thread reply, reaction ADD and reaction REMOVE is a different approval. The operation must use synthetic content and the exact Sphinx Lab destination/target. A non-empty allowlist is only a technical gate, not operator approval. If any required runtime selector, exact READ evidence, target identity, audit or post-state verification is missing, stop before mutation and report BLOCKED.

## Reporting contract

Produce two separate result tables:

### Offline E2E
For each issue #392 checkbox A–G:
- scenario/checkbox ID and acceptance assertion;
- exact test class + method;
- whether the test was run;
- result and concise assertion/evidence;
- exact tested commit SHA.

Summarize: exact commands, total tests, passed/failed/skipped, build status, missing tests, changed files/commits (if any), and report/artifact locations.

### Live Sphinx Lab read-only smoke
- workspace and fixture IDs;
- exact number of MCP calls;
- per-scenario tool, safe arguments, relevant response fields, status;
- observed errors, without extrapolating beyond the tested path.

Use only these outcome labels: PASS, FAIL, BLOCKED, NOT RUN, NOT VERIFIED. Keep category counts arithmetically consistent with scenario rows.

### Overall
Report separately:
- Offline issue #392 acceptance: PASS / PARTIAL / FAIL.
- Live read-only smoke: PASS / PARTIAL / FAIL / BLOCKED.
- Live mutation acceptance: NOT RUN unless separately and explicitly authorized and executed.
- Full issue #392 acceptance: ACHIEVED only when all required offline scenarios pass and any separately required live acceptance is reported honestly; otherwise NOT ACHIEVED / PARTIALLY VERIFIED.

Never label this task a complete E2E merely because read-only MCP calls succeeded. Never claim a missing capability from absent data alone. Do not stop after the live smoke: Phase 1 is the primary required work and must be completed first.
