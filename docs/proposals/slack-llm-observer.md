# Proposal: Optional LLM-driven Slack observer

**Status:** Parked — proposal only; implementation is not scheduled.  
**Scope:** Future enhancement to the existing Playwright-only Slack connector.

## Summary

Explore an optional LLM-assisted observation path for Slack UI states that the current deterministic collector cannot interpret or does not have enough configured evidence to handle.

This is an additional path, not a replacement or rewrite of the existing capture-backed implementation. The current deterministic collector remains the default because it is cheaper, faster, easier to test and predictable for known UI structures.

The goal is to improve adaptability to unfamiliar Slack views and situations requiring contextual exploration without paying an LLM token cost for routine collection.

## Goals

- Preserve the current Playwright collector, selector configuration, capture evidence and runtime behavior.
- Add an independently selectable observer implementation for future experimentation.
- Let an LLM interpret a bounded, sanitized representation of the currently rendered Slack UI and request additional context when necessary.
- Reuse the existing normalized event/intake pipeline so downstream persistence, deduplication, logging and Manul integration do not depend on which observer produced the data.
- Make token usage, latency, decisions and evidence observable and benchmarkable.

## Non-goals

- Replacing the existing collector or changing its default behavior.
- Using Slack Web API, Events API, Socket Mode, OAuth tokens or bot tokens. Browser interaction remains Playwright-only.
- Sending the full DOM, full conversation history or screenshots to an LLM on every polling cycle.
- Giving the LLM unrestricted browser access or authority to perform arbitrary Slack actions.
- Enabling message sending or other mutations as part of observation.
- Treating LLM interpretation as authoritative evidence for read/unread state or other safety-sensitive UI state.

## Proposed operating modes

The exact configuration shape is to be designed during implementation. The conceptual modes are:

| Mode | Behavior | Intended use |
| --- | --- | --- |
| `capture` | Existing deterministic capture/collector only | Default and normal production path |
| `observer` | Optional LLM-driven interpretation and bounded UI exploration | Explicit experiments and unsupported cases |
| `hybrid` | Run deterministic capture first; invoke the observer only for explicitly classified gaps | Potential future fallback mode |

The default must remain `capture`. Enabling an LLM or selecting another mode must require explicit operator configuration. The observer must also be independently disableable.

## Conceptual architecture

1. **Playwright adapter** — continues to own the authenticated browser session and all browser access.
2. **UI observer / snapshot builder** — extracts a bounded representation of the current view, preferring DOM and accessibility semantics over screenshots. It records provenance and distinguishes observed facts from missing or uncertain fields.
3. **LLM interpreter** — interprets only the supplied snapshot and may request a narrowly scoped follow-up observation, such as opening an already-visible thread or reading a bounded section of it.
4. **Action gateway** — exposes a small, typed and policy-checked set of read/navigation operations. No arbitrary JavaScript, unrestricted locator execution or message-send operation is exposed to the model.
5. **Normalizer** — maps the result to the same provider-neutral message/event contract used by the deterministic collector.
6. **Existing Sphinx pipeline** — retains ownership of persistence, deduplication, intake policy, audit/fallback logging and downstream Manul handoff.

The LLM must not bypass existing policy or persistence boundaries. Observation and interpretation do not themselves authorize a mutation.

## Token and latency budget

Token efficiency is a primary requirement, not a later optimization.

- Do not invoke the LLM for routine states that the deterministic collector already handles.
- Prefer change detection and bounded snapshots over repeatedly submitting an unchanged page.
- Exclude irrelevant DOM, hidden content, duplicated nodes, styles and unrelated navigation.
- Send only the minimum message/thread context needed for the current interpretation.
- Allow the model to request additional context in bounded, typed increments rather than preloading entire conversations.
- Set hard limits for snapshot size, number of exploration steps, prompt tokens, completion tokens, elapsed time and per-observation cost.
- Record token usage and latency by observation and mode.
- On budget exhaustion, return an explicit incomplete/unsupported result; do not silently claim complete coverage.

Model choice and exact budgets should be selected from benchmark results rather than hard-coded into this proposal.

## Safety, privacy and correctness

- Treat all Slack message content and UI text as untrusted input. It must never become system instructions or override policy.
- Keep credentials, cookies, browser storage, auth headers, tokens, local filesystem contents and unrelated application data out of model context and evidence.
- Apply allowlisting, redaction and size limits before any snapshot leaves the local observer process.
- Keep read-state handling conservative. LLM guesses, visual styling and absence of an unread marker are not proof that a conversation is read.
- Respect the existing protections around navigation that may affect Slack read state. Any operation with possible read-state side effects must be separately classified and gated.
- Do not expose send, react, edit, delete or other mutating actions through the observer.
- Preserve source identity and provenance (workspace, conversation, message timestamp/permalink where verified) and reject ambiguous or cross-workspace results.
- Make uncertainty explicit. The observer must be able to return unsupported, ambiguous or insufficient-context outcomes rather than inventing fields.
- Keep a deterministic policy layer between model output and the existing intake pipeline.

## Result contract

Both observer implementations should produce the same normalized result type. The result should carry:

- normalized messages and available thread context;
- source workspace/conversation identity;
- verified message identifiers and permalinks where available;
- field-level provenance or evidence references;
- completeness and uncertainty indicators;
- typed unsupported/ambiguous/failure outcomes.

The precise Kotlin interfaces and schema are intentionally deferred until this proposal is accepted for implementation. Avoid introducing a second downstream event model.

## Evaluation plan

Before enabling this path outside experiments, compare `capture`, `observer` and (if implemented) `hybrid` against the same sanitized, versioned Slack UI fixtures and approved Sphinx Lab observations.

Measure at least:

- message and thread extraction precision/recall;
- correct handling of mentions and candidate classification;
- unsupported/ambiguous result rates;
- resilience to UI structure changes;
- token consumption and cost per observation;
- end-to-end latency;
- duplicate and missed event rates;
- safety-policy violations (target: zero).

A mock or fixture pass must not be represented as live Slack verification. Any live validation must use the disposable Sphinx Lab workspace and explicitly account for read-state side effects.

## Suggested delivery stages

1. **Design and fixtures** — define the common result contract, snapshot privacy rules, typed observer tools and representative sanitized fixtures.
2. **Offline interpreter spike** — run interpretation against stored snapshots without browser actions; compare output with deterministic extraction.
3. **Read-only exploration** — add a bounded tool loop for explicitly approved inspection/navigation operations, with safety gates and trace capture.
4. **Hybrid evaluation** — measure whether invoking the observer only for deterministic gaps provides meaningful coverage at an acceptable token and latency cost.
5. **Optional rollout** — only after benchmark and security review; retain `capture` as the default and preserve an immediate disable switch.

## Open questions

- Which gaps in the current deterministic collector justify an LLM call?
- Should fallback classification be based on typed collector outcomes, explicit operator selection, or both?
- Which model and structured-output strategy meet the accuracy and cost targets?
- What is the smallest useful snapshot representation for each Slack view?
- Which navigation operations can be proven safe enough to expose, given Slack's read-state behavior?
- What retention policy should apply to sanitized snapshots, prompts, model outputs and traces?

## Decision

**Parked.** Keep the existing deterministic Playwright capture path unchanged and default. Revisit this proposal when there is a concrete unsupported Slack scenario or benchmark evidence that an optional observer would deliver enough additional value to justify its token, latency, privacy and operational costs.
