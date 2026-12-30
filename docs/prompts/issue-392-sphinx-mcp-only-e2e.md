# Sphinx MCP-only E2E acceptance prompt

## Mission

Perform a complete, evidence-backed end-to-end acceptance of Sphinx's Slack integration. This prompt is the sole specification for the run: all scope, scenarios, safety rules, expected behavior, and reporting requirements are defined here.

The purpose is to verify the complete path:

`MCP client call -> public Sphinx MCP tool -> internal application interface -> implementation -> browser/Slack interaction -> observed result -> audit/persistence`.

The tests must prove behavior through the public MCP boundary. A connected MCP server, a registered tool, a successful internal method call, or a passing unit test is not by itself an E2E pass.

Do not consult, require, or refer the operator to any issue, PR, external prompt, runbook, checklist, repository document, or other file as a source of acceptance requirements. Do not instruct the agent to read any such artifact. This file is self-contained.

## Required execution model

Run two distinct test groups and report them separately:

1. **Offline deterministic E2E:** mandatory. Exercise the public MCP interface with a fake Slack/browser boundary and isolated test data. These tests must not contact Slack or use live credentials.
2. **Live Sphinx Lab acceptance:** use only the already-running Sphinx MCP integration and the synthetic workspace specified below. Read-only checks may be executed. Live mutations are prohibited unless this prompt's exact per-operation approval conditions are met; this run does not contain such approval, so do not perform live mutations.

Do not substitute one group for the other. In particular, live read-only smoke checks do not replace offline E2E, and offline fake-provider tests do not prove live Slack behavior.

## Absolute safety boundaries

- The only permitted live workspace is the synthetic Sphinx Lab workspace with ID `T0CJ373PAR1`.
- Never use a personal, customer, employer, or production Slack workspace.
- Never send a live message, reply, reaction, edit, delete, invite, upload, change read state, or perform any other live state-changing operation during this run.
- Do not create send proposals as a workaround for the live-mutation prohibition.
- Do not change live configuration, selectors, feature flags, allowlists, browser profile, database, environment variables, or runtime settings to make a test pass.
- Do not weaken, bypass, or fake a safety gate.
- Do not use previous test results, historical authorization, old READ assertions, old reaction chips, or prior audit records as evidence of current authorization or current state.
- An allowlisted destination or registered mutation tool is not operator approval.
- Never retry an ambiguous provider outcome. First correlate the exact request, target, audit entry, and resulting state. Never blindly repeat a potentially successful operation.
- Keep evidence privacy-safe. Do not export credentials, tokens, cookies, browser storage, complete configuration, raw DOM, unrelated message bodies, or private payloads. Redact secrets and unrelated personal data from logs and reports.

## Test architecture requirements

The offline suite must call the actual public MCP server interface using real MCP client tool-call operations (for example, the project's real `client.callTool(...)` mechanism). It must not merely inspect tool registration or call internal implementation methods directly.

For each tested operation, verify as many of the following as apply:

- public MCP request schema and argument validation;
- public MCP response shape and semantic result;
- typed errors and error classification;
- mapping from MCP request to the internal application interface;
- exact browser route, selected conversation, target message, and relevant DOM state;
- fake browser/provider interaction and exact side-effect count;
- denial behavior and proof that no provider side effect occurred;
- persisted state and durable audit event;
- idempotency, replay handling, and ambiguous-outcome behavior;
- restoration of browser state and protection of operator navigation.

Use existing project test infrastructure and conventions. Do not create a parallel test runner or a new Gradle E2E task just for this work. First identify the existing test entry points and use them. If a necessary acceptance case is missing, add it to the existing test structure. Keep implementation changes limited to defects demonstrated by a failing acceptance test.

## Offline deterministic E2E scenarios — all mandatory (groups A–L)

For every scenario below, execute an actual public MCP call against the offline fake environment. Assert both the externally visible response and the relevant internal/browser/provider/audit effects. A test that stops at an internal helper is not sufficient.

### A. MCP boundary and tool contract

1. Start the MCP server through the existing test harness with an isolated fake browser/provider and temporary database.
2. Connect a real MCP test client and invoke representative read and write-capable tools using public tool calls.
3. Verify tool names, required/optional arguments, enum and type validation, structured response fields, and typed error serialization.
4. Verify that a tool call reaches the intended internal application interface and then the intended implementation. Use test doubles only at the external browser/provider boundary, not by bypassing the application path.
5. Verify that malformed or unsupported requests produce a clear error and zero browser/provider side effects.
6. Verify that a failed operation is not reported as successful, and that no response claims a mutation occurred when the fake provider did not perform it.

### B. User search and identity resolution

1. Search for a user by exact display name.
2. Search for a user by partial display-name match and verify deterministic results.
3. Search by username/handle.
4. Search by exact canonical Slack user ID.
5. Verify exact, prefix, and substring matching where the public tool schema supports those modes. Do not invent unsupported search modes.
6. Verify ambiguity handling: multiple matches must not silently resolve to an arbitrary person.
7. Verify not-found behavior.
8. Verify that a group-DM conversation or participant list is never misclassified as a single USER destination.
9. Verify identity sources independently:
   - message author user ID;
   - mention user ID;
   - exact configured 1:1 conversation peer user ID.
10. Verify directory records are merged without overwriting known fields with missing/null values.
11. Verify directory persistence across restart, workspace isolation, and behavior with partial records.
12. Verify that display name, real name, username, and canonical ID are not conflated. Missing attributes must remain missing rather than being fabricated.

### C. Destination resolution and unopened-DM navigation

1. Resolve a destination by exact canonical user ID.
2. Resolve a destination by exact display name and username when supported by the public schema.
3. Verify that ambiguous names are rejected and provide enough safe information to disambiguate.
4. From an unrelated channel, request a DM operation for a user whose conversation is not currently open. Sphinx must search/resolve the user, identify the canonical USER ID, open the correct 1:1 DM, verify the resulting conversation identity, and only then continue through the requested operation's safety checks.
5. Repeat the unopened-DM case while a different 1:1 DM is currently open.
6. Verify that the currently open conversation is not mistaken for the requested recipient.
7. Verify exact workspace ID, canonical user ID, conversation ID, conversation kind, and route after navigation.
8. Verify the implementation uses the correct row-owned/open-DM action captured by the fake DOM, rather than a guessed selector or unrelated clickable element.
9. Verify missing, ambiguous, stale, or mismatched identities stop the flow before any send.
10. Verify that a group DM is not treated as a 1:1 DM even if the requested user appears among its participants.

### D. Read-state and safety gates

1. Test READ, UNREAD, and UNKNOWN independently.
2. Only explicit, current, target-specific READ evidence may satisfy a READ requirement.
3. UNKNOWN must remain UNKNOWN. Absence of unread markers, an empty unread list, or lack of evidence must never be treated as READ.
4. Verify that missing, stale, contradictory, or wrong-conversation evidence denies a gated operation.
5. Verify that READ evidence for one conversation cannot authorize an operation in another conversation.
6. Verify that a target message's identity and conversation/root relationship are checked before a gated reaction or thread action.
7. For every denied or ambiguous path, assert zero provider mutations and no false success audit.
8. Verify that UI navigation required to inspect state does not silently mutate read state in the test model.

### E. Top-level message send

1. Invoke the public MCP send operation for an explicitly allowlisted synthetic destination.
2. Verify destination canonicalization, workspace and conversation identity, message body preservation, and exact composer ownership.
3. Verify that the fake provider receives exactly one send with the exact intended destination and content.
4. Verify that successful provider confirmation produces the correct public result and durable success audit.
5. Verify that provider rejection produces a typed failure and durable failure evidence, with no false SENT status.
6. Verify a denied/non-allowlisted destination causes zero provider sends.
7. Verify malformed destination, ambiguous user, wrong workspace, wrong conversation kind, missing composer, and READ/safety-gate failures all stop before the provider call.
8. Verify idempotency and replay handling: a repeated request must not create an unintended duplicate send.
9. Simulate a timeout/ambiguous provider response. Verify that Sphinx records an ambiguous outcome and does not automatically retry.
10. Verify recovery/correlation behavior can determine whether the original operation took effect before any further attempt.

### F. Thread replies

1. Invoke the public MCP thread-reply operation against a synthetic fixture with a known thread root.
2. Verify the exact channel/conversation, root message timestamp, thread identity, reply body, and composer target.
3. Verify a reply is sent as a thread reply, not as a new top-level channel message.
4. Verify exact one-call side-effect cardinality and durable audit.
5. Verify the allowlist/safety policy for thread replies is applied to the canonical destination and exact root.
6. Verify an allowed thread reply does not incorrectly create a top-level send proposal when the operation is directly permitted by policy.
7. Verify denied, malformed, missing-root, wrong-channel, wrong-workspace, ambiguous, or stale-target cases produce zero provider sends.
8. Verify provider failure, idempotency, replay, ambiguous outcome, and no-blind-retry behavior.

### G. Emoji reactions

1. Invoke the public MCP reaction-add operation against a synthetic fixture message.
2. Invoke the public MCP reaction-remove operation against a synthetic fixture message.
3. Verify exact workspace, conversation, message timestamp, and reaction identity.
4. Verify current target-specific READ evidence is required wherever the operation's policy requires it.
5. Verify adding an already-present reaction and removing an absent reaction follow explicit idempotent/no-op semantics.
6. Verify each real change causes exactly one intended fake provider/UI action.
7. Verify denial, UNKNOWN state, stale target, wrong conversation, wrong workspace, missing selector, and ambiguous target all cause zero mutation.
8. Verify the UI remains on the intended route after any watcher scan or DOM refresh.
9. Verify audit records distinguish ADD, REMOVE, no-op, denied, failed, and ambiguous outcomes.
10. A reaction already present in a fixture is not evidence that the Sphinx operation added it.

### H. Watcher, browser state, and concurrency

1. Verify watcher scanning preserves the active route when it is not supposed to navigate.
2. Verify route restoration after successful, partial, and failed scans.
3. Verify operator navigation wins: the watcher must not restore an outdated route over a newer operator-selected route.
4. Verify the same browser/profile is serialized where concurrent operations could race.
5. Verify a browser interaction cannot act on a stale tab, stale conversation, or stale message after a route change.
6. Verify failures during navigation or restoration are surfaced and do not produce false operation success.
7. Verify temporary browser contexts, database state, and test fixtures are isolated and cleaned up without touching live data.

### I. Persistence, audit, and failure recovery

1. Verify successful and failed operations write the expected durable audit evidence.
2. Verify denied operations do not write misleading success events.
3. Verify audit entries identify operation type, canonical target, workspace, outcome, and correlation/idempotency information without leaking secrets or unrelated content.
4. Verify persistence across application restart.
5. Verify duplicate/replayed requests do not create duplicate external effects.
6. Verify ambiguous outcomes are distinguishable from confirmed success and confirmed failure.
7. Verify recovery inspects the exact prior operation and does not issue a blind second mutation.
8. Verify partial writes and database failures are handled without reporting a completed provider action that did not occur.

### J. MCP client tool-name dispatch and direct-send continuation

These cases are mandatory in the offline deterministic E2E suite and must use the real public MCP client `callTool(...)` path against the fake provider/browser boundary.

1. Assert that `tools/list` exposes the canonical `sphinx_send_message` tool and the compatibility spelling `sphinx.send_message`.
2. Invoke `sphinx.send_message` exactly as listed. Verify it reaches the same guarded send handler as `sphinx_send_message`; it must not fail with an unknown-tool/dispatch error.
3. Invoke `sphinx_send_message` as a compatibility comparison and verify both names share the same schema, validation, authorization, audit and provider behavior.
4. Exercise `sphinx_prepare_manual_send` for a destination that is already explicitly allowlisted. It must return the typed `DESTINATION_ALREADY_ALLOWLISTED` result and must not create a proposal, call the provider, or claim a send.
5. After that exact result, continue with the exact direct-send tool name returned by `tools/list`, using the same workspace, canonical destination, body and request ID. Verify a single provider send, `status=SENT`, exact canonical destination, ALLOWED then SENT audit evidence, and no pending Desktop proposal.
6. Exercise a non-allowlisted destination separately. Verify it returns `PENDING_REVIEW` without a provider send; never treat this result as SENT.
7. Assert that a tool name not returned by `tools/list` is never guessed or invoked. Record the exact advertised and invoked names in the test evidence.

A dispatch failure such as `Unknown tool 'sphinx.send_message'` is a FAIL at the MCP-client boundary even if the server advertises a differently named tool. A `DESTINATION_ALREADY_ALLOWLISTED` result is a routing instruction to the direct-send tool, not a successful send and not a reason to stop the workflow. These offline tests do not authorize any live Slack mutation.

### K. Complete connector capability contract — all 13 values

This group is mandatory. The test must prove both the complete connector declaration and the public MCP operation surface. Do not equate one MCP tool with one capability: several capabilities are represented by fields in a returned message, and several share a tool with a typed `kind` argument.

First, assert through the offline application/connector test harness that `descriptor.capabilities.supported` is exactly the complete `ConnectorCapability` set below (13/13), not a subset inferred from configured selectors. Then use a real MCP client and the public tool-call path for every mapped operation. `tools/list` must contain the tools needed to attempt every operation even when the fake implementation deliberately omits its selectors or service dependency.

| Connector capability | Public MCP operation / evidence surface | Mandatory assertions |
|---|---|---|
| `READ_RECENT_MESSAGES` | `sphinx_recent_messages` | Read a bounded recent page; verify cursor/freshness and exact provider messages. |
| `READ_CONVERSATION_HISTORY` | `sphinx_conversation_history` | Read an exact channel, 1:1 DM and Group DM history independently; verify conversation kind and scope. |
| `READ_THREADS` | `sphinx_conversation_history` with `includeThreadContext=true`, plus `sphinx_thread_by_permalink` | Return captured thread replies and explicit `COMPLETE`/`PARTIAL`/`UNKNOWN` completeness. A request with `includeThreadContext=false` must behave identically to `true`; missing reply evidence remains null/UNKNOWN/PARTIAL, never a successful top-level-history fallback. |
| `READ_GLOBAL_THREADS_VIEW` | `sphinx_threads_view` | Read the currently visible global Threads root list and latest visible replies; verify passive read behavior and honest pagination metadata. |
| `NAVIGATE_GLOBAL_THREADS_VIEW` | `sphinx_navigate_threads_view` | In the offline fake browser, invoke navigation and verify the exact global Threads route, unique target selection, route outcome and no unintended message/read-state mutation. The tool must remain exposed when navigation selectors are missing; invocation must return an explicit failure rather than hiding the capability. |
| `READ_ATTACHMENTS` | `attachments[]` in `sphinx_recent_messages` and `sphinx_conversation_history` message results | Use fixtures with attachment metadata and verify `id`, `fileName`, `mediaType`, `sizeBytes` and `permalink` survive the public MCP serialization. This contract is attachment metadata unless the public tool explicitly returns file content; never claim binary download was tested when it was not. Missing selectors/evidence must remain explicitly unavailable, not fabricated. |
| `READ_UNREAD_STATE` | `sphinx_unread_conversations`; `sphinx_recent_messages` with `unreadOnly=true` | Test explicit `READ`, `UNREAD` and `UNKNOWN`; verify the result distinguishes each state and that an empty/unknown result is never upgraded to READ or UNREAD. |
| `READ_MESSAGE_MUTATIONS` | `mutationStateAvailable` and `mutation.{editedAt,deletedAt}` in message results from `sphinx_recent_messages` and `sphinx_conversation_history` | Use edited, deleted and uninspected fixtures. Verify the public response preserves exact mutation metadata and `mutationStateAvailable=null` when the provider did not inspect it. Do not represent absence of evidence as “not edited” or “not deleted”. |
| `RESOLVE_USERS` | `sphinx_search_users`; `sphinx_resolve_destination` with `destinationKind=USER` | Verify exact ID, display name, real name and username matching, persisted directory results, ambiguity and not-found behavior. |
| `RESOLVE_CHANNELS` | `sphinx_resolve_destination` with `destinationKind=CHANNEL` | Verify exact canonical channel ID, name matching, ambiguity and that a channel is not represented as a user. |
| `RESOLVE_GROUP_DIRECT_MESSAGES` | `sphinx_resolve_destination` with `destinationKind=GROUP_DIRECT_MESSAGE` | Verify exact group conversation ID/kind and participant evidence; a participant must never be substituted as a 1:1 USER destination. |
| `SEND_MESSAGES` | `sphinx_send_message` and the exact aliases returned by `tools/list` | Execute the guarded top-level send and thread-reply paths from groups E, F and J. Verify all names reach the same authorization/audit/provider handler. Missing send selectors/dependencies leave the capability exposed but return an explicit invocation failure. |
| `MODIFY_EMOJI_REACTIONS` | `sphinx_modify_emoji_reaction` | Execute both `ADD` and `REMOVE` through public MCP calls. Verify idempotency, exact target/read-state checks, durable audit and zero UI actions when denied or unsupported. The tool remains exposed without reaction selectors/service dependencies and reports the runtime failure. |

For every mapped tool, inspect the exact schema from `tools/list`, call it with valid minimal fixture arguments, and record the actual returned structured fields, typed error, browser route and provider/audit side effects. Include compatibility aliases only when they are actually returned by `tools/list`; never guess tool names.

Repeat the catalogue and invocation checks with deliberately incomplete fake selector profiles and with optional reaction/manual-send dependencies absent. In those cases:
- the complete 13-value connector capability set and public MCP tools remain discoverable;
- calls are attempted through MCP rather than skipped based on a `supports*` preflight;
- unsupported operations return their typed error or `UNKNOWN`/`PARTIAL` evidence;
- no mutation is reported as successful and no provider side effect occurs unless the normal authorization and evidence gates pass.

### L. Always-on feature flags and intake behavior

This group verifies feature flags separately from the 13-value connector capability enum. It must use the existing offline config/runtime test infrastructure and then exercise the resulting behavior through the offline MCP surface where a public operation exists.

1. Supply a valid Slack workspace config and a valid repository-owned implementation fixture in which these legacy booleans are explicitly `false`: `threadRepliesEnabled`, `includeDirectMessages`, `includeGroupDirectMessages`, `includeHereMentions`, `sendMessagesEnabled` and `readThreadsEnabled`. The loaded/runtime values must nevertheless remain `true`.
2. Verify that `supportsManualSend`, `supportsGroupDirectMessageSend`, `supportsThreadSend`, `supportsConversationReadState`, `supportsEmojiReactions`, `supportsTargetedConversationHistory` and `supportsUserDirectorySearch` are all `true` even when their corresponding selectors are absent or incomplete.
3. Through `sphinx_recent_messages`, verify that the intake path attempts direct messages, group direct messages, direct mentions and `@here` candidates with fixtures for each. The corresponding feature must not disappear because a configuration boolean is false. Do not fabricate message content or a peer identity when the fixture lacks evidence.
4. Through `sphinx_conversation_history`, explicitly pass `includeThreadContext=false` and prove that captured replies are still included exactly as when it is `true`. If no thread root/reply evidence exists, preserve null/UNKNOWN/PARTIAL rather than making up an empty thread.
5. Supply root config with `mcp.enabled=false` and with `mcp.providers` absent or empty. In the production runtime creation path, verify the local MCP host remains enabled and the built-in Slack provider is discovered; then call `tools/list` and representative public operations. Do not disable MCP through a test-only constructor parameter.
6. Supply `outbound.automation.automaticMessages.enabled=false` and `automaticReplies.enabled=false`. Verify both are loaded as enabled and verify the existing offline runtime/automation harness actually attempts each configured automation path with fake inputs. Assert policy denials, rate limits, idempotency, loop detection and provider failures are still handled honestly.
7. Assert the emergency stop and operator safety controls are not rewritten as feature toggles: `emergencyDisable` remains an authoritative global stop; outbound allowlist, rate limits, durable audit/denial sinks, exact destination identity, positive READ evidence, Group DM participant checks and explicit read-only-navigation attestation remain enforced. A missing selector or dependency is an implementation/runtime limitation, not permission to bypass one of these controls.
8. Do not interpret browser mode/resource settings such as `headless`, `macOsBackgroundLaunch`, polling intervals or timeouts as capability switches. Their configured values retain their own meanings.

A forced-on capability means “advertise and attempt the operation”, not “pretend the provider succeeded”. Unsupported or unimplemented behavior must be visible as an invocation error or honest UNKNOWN/PARTIAL result, with zero unverified side effects.

## Offline execution requirements

Execute the focused Slack MCP/integration test suites and relevant Desktop/browser suites using the repository's existing test harness. Then execute the normal required verification/build checks for the affected modules using existing project commands. Do not invent commands or claim that a command ran when it did not.

Record:

- exact commit SHA tested;
- exact commands executed;
- test class and exact test method for each scenario;
- number of tests passed, failed, skipped, and not run;
- failures and relevant assertion messages;
- build/verification result;
- changed files and commit SHAs, if code was changed;
- locations of generated test reports/artifacts.

A scenario is PASS only if its public MCP call was executed and all required assertions passed. The existence of a test method is not execution evidence. A successful build is not behavioral evidence.

## Live Sphinx Lab read-only acceptance

Assume the Sphinx Desktop application and MCP server are already running and connected. Do not waste a test call checking MCP initialization, transport, authorization headers, tokens, or whether tools are registered. The first call must perform a useful functional operation through Sphinx MCP, such as user search.

Use only the synthetic workspace and fixture identifiers below:

- Workspace: `T0CJ373PAR1`
- Existing Group DM: `C0D14PH3BG8`
- Channel: `C0CK3QVB8AC`
- Thread root timestamp: `1794935682.674949`

Use only public Sphinx MCP tools that are explicitly read-only. Suitable checks include user search, destination resolution, passive conversation/thread inspection, and other read-only information retrieval exposed by the actual runtime tool contract.

For every live call, record the exact tool name, minimal safe arguments, relevant returned canonical IDs/kinds/status/match reason/read-state, and outcome. Do not include message bodies or unrelated user data.

Interpret results conservatively:

- A missing `realName`, `username`, or other attribute in a live result means that attribute search is NOT VERIFIED for that live record. It does not prove the implementation is unsupported. Prove matching behavior offline with fixtures that contain the relevant fields.
- Search only using modes/arguments exposed by the actual public tool schema. Do not invent arguments.
- An empty destination resolution result for a particular kind is evidence only for that exact schema-valid lookup. Do not retry arbitrary destination kinds or generalize one result into a broad capability claim.
- Distinguish an unavailable passive Threads view from unsupported thread-history retrieval, malformed permalink support, and explicit navigation behavior.
- An `UNSUPPORTED_CAPABILITY` result is evidence only for the specific capability and path tested.
- UNKNOWN must remain UNKNOWN. An empty unread list is not proof of READ.
- A pre-existing reaction is not evidence that Sphinx performed an ADD.
- Do not run a watcher, navigate the live browser, open inactive DMs, or change read state during this read-only phase.
- If a read-only call returns a definitive error or ambiguous result, record it accurately and do not repeat calls pointlessly.

Do not perform any live mutation in this run. Live send, thread reply, reaction ADD, and reaction REMOVE must each be reported as NOT RUN — no exact live mutation approval is included in this prompt.

## Required final report

Provide a factual report with these sections.

### 1. Execution identity

- Repository and branch.
- Exact tested commit SHA.
- Test environment description.
- Confirmation that offline tests used fake provider/browser boundaries and did not contact Slack.
- Confirmation that live checks used only workspace `T0CJ373PAR1`.

### 2. Offline E2E results

Create a table with one row for each scenario group A–L and include:

- scenario group and concrete behavior tested;
- exact test class and method(s);
- public MCP tool(s) invoked;
- whether execution occurred;
- outcome: PASS, FAIL, BLOCKED, NOT RUN, or NOT VERIFIED;
- concise evidence, including relevant assertion/provider/audit result.

In addition to the A–L scenario table, create a second table with exactly 13 rows — one for each `ConnectorCapability` value from group K. For each capability report its mapped public MCP tool/field, exact call or evidence source, whether the operation was actually invoked, runtime result (including explicit unsupported/UNKNOWN/PARTIAL), observed side effects, and PASS/FAIL/BLOCKED/NOT VERIFIED. Do not mark a capability PASS solely because its enum value or tool name is present.

Create a separate feature-flag table for every flag in group L. Record the supplied false/missing config input, loaded effective value, runtime/tool-discovery result, operation attempt and safety-gate outcome. Include the two automation types separately. Any flag not tested must be NOT RUN.

Include exact commands, totals for passed/failed/skipped/not-run, build status, failure details, artifacts/reports, modified files, and commit SHAs.

### 3. Live read-only results

For each scenario/call include:

- tool name;
- minimal safe arguments;
- relevant response fields (canonical IDs, kind, status, match reason, read state);
- outcome and exact observed error, if any.

Include total live MCP calls. Do not expose message bodies, secrets, cookies, raw DOM, or unrelated personal data.

### 4. Live mutation status

Explicitly list these as NOT RUN:

- top-level message send;
- thread reply;
- reaction ADD;
- reaction REMOVE.

Do not imply they were tested live.

### 5. Defects and code changes

For each defect found, describe the observed failing public MCP behavior, root cause supported by evidence, minimal correction, regression test, and verification result. If no code changes were needed, say so. If a test is missing, report it as missing; do not silently omit it.

### 6. Overall acceptance

Report three independent conclusions:

- Offline deterministic E2E: PASS / PARTIAL / FAIL.
- Live read-only Sphinx Lab checks: PASS / PARTIAL / FAIL / BLOCKED.
- Live mutation acceptance: NOT RUN.

The overall result must be **NOT FULLY ACCEPTED** unless all mandatory offline scenarios pass and any live acceptance explicitly required by the operator has actually been executed and verified. Do not call MCP connectivity, tool registration, a read-only smoke test, test compilation, or a list of existing test classes a full E2E pass.

## Final operating instruction

Complete every mandatory offline E2E scenario group A–L first. Do not stop after checking that MCP is connected. Do not ask the operator to consult another file or issue. Do not claim completion without executed public-boundary tests and concrete evidence. If execution is blocked, state the precise blocker, preserve the uncompleted scenarios as NOT RUN, and provide all results that were successfully obtained.
