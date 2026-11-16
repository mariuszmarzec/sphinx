# SDD implementation status

**Approved specification SHA:** `c72d2d980ead342c2fb363aa97d81840a6307ea4`  
**Specification:** [messaging-platform.md](specs/messaging-platform.md)  
**Tracker:** [Issue #3](https://github.com/mariuszmarzec/sphinx/issues/3)  
**Registry owner:** SDD delivery; each implementation PR must update its rows.  
**Last reviewed:** 2026-11-17

This registry is deliberately conservative. A requirement is not `implemented` merely because code exists, and is not `verified` without passing, linked evidence. The initial state of every requirement is `planned`.

## Status vocabulary

- `planned` — no implementation PR has been accepted for the requirement.
- `in_progress` — an implementation PR is open and contains the relevant change.
- `implemented` — the change is merged, but verification evidence is incomplete.
- `verified` — merged implementation plus passing, relevant verification evidence is linked.
- `blocked` — a concrete external prerequisite prevents progress; explain it in the evidence/notes column.

## Requirement register

| Requirement | Source issue | Implementation task / PR | Approved spec SHA | Code references | Acceptance criteria to close | Verification evidence | Status |
| --- | --- | --- | --- | --- | --- | --- | --- |
| REQ-PLAT-001 — provider-neutral messaging domain | [#7](https://github.com/mariuszmarzec/sphinx/issues/7) | Task: #7; PR #24 (open) | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | `core/domain/.../Messaging.kt`: provider/workspace/user refs, scoped conversations/messages/threads, normalized message, mention/attachment/mutation metadata | Provider-neutral typed references and normalized messages; no Slack/Playwright dependency in domain/application; two-provider mapping tests | PR #24 adds `MessagingDomainTest` mapping and metadata cases; Build pending | in_progress |
| REQ-PLAT-002 — connector capabilities | [#7](https://github.com/mariuszmarzec/sphinx/issues/7) | Task: #7; PR #24 (open) | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | `core/domain/.../Messaging.kt`: capability set, descriptor, typed connector errors/results; `core/application/.../MessagingPorts.kt`: `MessagingConnector` | Explicit capabilities; typed unsupported outcomes; fake-provider contract tests; MCP depends on ports | PR #24 adds `MessagingConnectorContractTest`; Build pending | in_progress |
| REQ-MCP-001 — local MCP server | [#14](https://github.com/mariuszmarzec/sphinx/issues/14) | Task: #14; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Streamable HTTP lifecycle; loopback-only binding; Host/Origin validation; local auth model; on-demand calls independent of polling | Pending | planned |
| REQ-MCP-002 — recent messages addressed to operator | [#8](https://github.com/mariuszmarzec/sphinx/issues/8) | Task: #8; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Correct DM/group-DM/mention/thread/@here scope; own-message exclusion; filters; stable pagination; freshness and session state | Pending | planned |
| REQ-MCP-003 — conversation history and threads | [#8](https://github.com/mariuszmarzec/sphinx/issues/8) | Task: #8; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Bounded stable history paging; linked thread replies; distinguish unavailable from empty; typed unsupported outcomes | Pending | planned |
| REQ-MCP-004 — resolve recipients and channels | [#8](https://github.com/mariuszmarzec/sphinx/issues/8) | Task: #8; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Workspace-scoped stable-ID resolution; ambiguous matches return candidates; canonical destination; names never authorize | Pending | planned |
| REQ-MCP-005 — manual send with explicit confirmation | [#10](https://github.com/mariuszmarzec/sphinx/issues/10) | Task: #10; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Prepare has no side effect; UI shows exact payload; UI-only single-use confirmation; 5-minute expiry; recheck allowlist | Pending | planned |
| REQ-SEC-001 — shared regex outbound allowlist | [#9](https://github.com/mariuszmarzec/sphinx/issues/9) | Task: #9; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | All sends use shared policy; full canonical-address match; empty/missing rules deny; no connector bypass | Pending | planned |
| REQ-SEC-002 — fail-closed regex configuration | [#9](https://github.com/mariuszmarzec/sphinx/issues/9) | Task: #9; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Invalid/mixed rules never permissive; actionable diagnostics; atomic reload; ReDoS-safe engine | Pending | planned |
| REQ-SEC-003 — denial notifications and outbound audit | [#9](https://github.com/mariuszmarzec/sphinx/issues/9) | Task: #9; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Structured OUTBOUND_DENIED; durable operator-visible notification/audit; redacted logs; successful sends auditable | Pending | planned |
| REQ-AUTO-001 — autonomous messages/replies disabled by default | [#18](https://github.com/mariuszmarzec/sphinx/issues/18) | Task: #18; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Independent opt-in switches; absent/false means disabled; prompts cannot enable; no automatic side effects when disabled | Pending | planned |
| REQ-AUTO-002 — autonomous outbound guardrails | [#18](https://github.com/mariuszmarzec/sphinx/issues/18) | Task: #18; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | Shared allowlist; trigger audit; rate limits; idempotency; echo/loop prevention; emergency disable; fail closed | Pending | planned |
| REQ-POLL-001 — background polling | [#11](https://github.com/mariuszmarzec/sphinx/issues/11) | Task: #11; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Pending implementation PR | 60000ms default; 5000–3600000ms bounds; single scan owner; serialized refresh; cursor advances only after persistence | Pending | planned |
| REQ-SLACK-001 — Playwright-only Slack | [#12](https://github.com/mariuszmarzec/sphinx/issues/12) | Task: #12; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Existing intake baseline; future send adapter pending | Playwright UI only; no Slack APIs/OAuth/bot tokens; dedicated profile; explicit session failures; shared outbound policy | Pending | planned |
| REQ-SLACK-002 — real Slack DOM validation | [#12](https://github.com/mariuszmarzec/sphinx/issues/12) | Task: #12; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Existing mock selectors are not real-DOM evidence | Sphinx Lab DOM/accessibility evidence; validated selectors/navigation/threads/attachments; selector failures visible; no false acknowledgements | Pending; blocked on human-owned Slack Lab setup #4 | planned |
| REQ-OPS-001 — health and recoverable inbox | [#15](https://github.com/mariuszmarzec/sphinx/issues/15) | Task: #15; registry PR #21 merged; runbook PR #22 merged; runtime health work pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | `.specification/implementation-status.md`; `docs/operations-runbook.md`; runtime health/UI references pending | Reproducible setup/recovery/troubleshooting documented; provider health/freshness, disconnected-vs-empty state, persistent recovery/retry behavior still require implementation and verification | PR #21 Build passed; PR #22 Build passed (run 43980976499); runtime evidence pending | planned |
| REQ-TEST-001 — isolated verification | [#13](https://github.com/mariuszmarzec/sphinx/issues/13) | Task: #13; PR: pending | `c72d2d980ead342c2fb363aa97d81840a6307ea4` | Existing mock fixture/tests are baseline only | Unit/contract/MCP/mock tests; live Slack E2E on isolated runner only; linked CI evidence; no verification without passing evidence | Pending | planned |

## Delivery notes

- Specification PR #20 was approved and merged at the pinned SHA above. This registry must not be used to authorize work against a different specification revision.
- Baseline code and mock Playwright tests predate this implementation register. They are not evidence that the new requirements are complete.
- Slack Lab setup is human-owned in [issue #4](https://github.com/mariuszmarzec/sphinx/issues/4). Until real workspace/member IDs and scenarios are provided, real-DOM validation and live Slack E2E remain blocked; do not invent selectors or test evidence.
- Live Slack E2E must run only in a dedicated isolated environment, never on the operator's machine where Manul is installed.
- Slack remains Playwright-only. No Slack Web API, Events API, Socket Mode, OAuth app or bot token. Teams remains future work; only provider-neutral extension points are in scope.
- Missing/empty outbound allowlist denies all. Automatic messages and automatic replies remain independently disabled by default.
- PR #21 merged the initial registry; PR #22 merged the verified setup/recovery/troubleshooting runbook. These documentation deliveries do not by themselves satisfy runtime health/recoverability acceptance criteria.
- PR #24 is open for #7 against the pinned specification SHA. It adds the provider-neutral domain/connector contract and fake-provider tests; REQ-PLAT-001/002 are `in_progress` pending CI, review, merge and post-merge verification.
- Each implementation PR must update the relevant rows with exact source paths/symbols, test names, CI run URL, merge commit and evidence. Only then may status advance.
