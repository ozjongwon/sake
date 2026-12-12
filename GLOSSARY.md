# Glossary — Agent Harness (sake)

Terms used across the codebase, issues, tests, and ADRs. Use these terms exactly; do not drift to synonyms.

## Core runtime

**Agent Harness**
The runtime that wraps an LLM and turns it into an agent: `Core Loop + Context (+ Context Manager) + Tools (+ Tool Dispatcher) + Event Bus`. The Memory Store is a storage layer used by Context and Tools. Guardrails, Permissions, Confidentiality tracking, Observability, Sandbox, and Taint tracking are cross-cutting controls, not components.

**Core Loop**
Orchestrates one agent run and is the sole writer of Context and RunState. Enforces stop conditions, processes at most one tool call per model turn, and commits the final answer only after all required tool operations reach a known state.

**Context**
Stored state: conversation items, tool results, retrieved memory, each carrying trust, taint, sensitivity, and provenance. An LLM request is a snapshot derived from Context.

**Context Manager**
Builds LLM requests from Context: stable prefix, history, tail-injected volatile state, compaction, threshold-triggered.

**Tool Dispatcher**
Validates, canonicalizes, authorizes, and executes tool calls inside the sandbox. Runs the output pipeline (validate → redact → scan → label → cap/offload).

**Event Bus**
A side channel (not the data path) for observers: UI, telemetry, exporters, interceptors. Observers are async and isolated; their failure must not affect the run.

**Memory Store**
Persistence layer for memory records, with query-time authorization and sensitivity filtering.

## Trust, taint, sensitivity

**Trust level**
`TRUSTED | USER | ASSISTANT | UNTRUSTED`. System prompt and tool definitions are TRUSTED. User messages are USER. Tool results and retrieved memory are UNTRUSTED.

**Taint**
Integrity/untrusted influence. Monotonic: derived items inherit the union of their sources' taint. Never declassified by summarization or the LLM.

**Sensitivity**
`PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII`. Monotonic: a derived item's sensitivity is at least the max of its inputs unless explicitly declassified under CF-4. Default for new items: INTERNAL.

**Provenance**
`source_type, source_id, principal, tenant, retrieved_at, content_hash, derived_from[], policy_version`. Assigned by harness code, never by the LLM.

**Harness-computed**
A value whose *information* originates in harness-owned state under a fixed schema — RunState counters (`iteration`, `budget_remaining`), `mode`, `policy_version`, `pack_set_digest`, a deployment-chosen label — as opposed to a value carried in from outside (tool output, provider text, workspace files, user input). Only harness-computed values may render as `TRUSTED` in the request tail, and only with policy approval (`DP-5`). The test is where the information came from, not whether the text looks safe: a summary the harness produces *from* untrusted inputs is derived and stays tainted (`TF-3`), so it is not harness-computed in this sense. `context-manager/harness-tail-entry` is the only constructor that mints a trusted tail entry; a context provider's `:harness-computed?` flag is a request, not a verdict.

**ContextItem**
`{ id, role, content, trust, taint_sources, sensitivity, provenance }`.

**RunState**
`{ run_id, parent_run_id?, principal, tenant, mode, status, iteration, budget_remaining, consecutive_violations/errors, active_tool_narrowing_stack[], checkpoint_id? }`.

## Tool model

**ToolCall / ToolResult**
ToolCall declares schema, risk (`READ_ONLY < WRITE < DESTRUCTIVE < EXTERNAL_EFFECT`), side-effecting flag, scopes, timeout, idempotency support. ToolResult carries status (`succeeded|failed|unknown`), redacted content, sensitivity, trust, provenance.

**Decision**
`Allow | Ask | Deny`. Deny for hard policy/confidentiality is not overridable by any mode.

**flow_into**
Best-effort lineage: which tainted context items influence each tool-call argument. Returns sources or `{UNTRACEABLE}`. UNTRACEABLE triggers the conservative PM-2 fallback when Context is tainted.

**Idempotency key**
`H(principal, tenant, run_id, normalized_call)`. Deterministic; used for operation-state reconciliation.

**Operating mode**
`Plan` (read-only) | `Edit` (default) | `Bypass` (contained sandbox effects only). Bypass never overrides Deny, hard guardrails, or confidentiality egress blocks.

## Phases and stages

**Phase**
`P0` (Stages 1–2) | `P1` (Stages 3–4) | `P2` (Stage 5) | `P3` (Stage 6). A requirement tagged `Pn` must be implemented in a stage of phase `Pn`.

**Stage**
One of six incremental builds. Stage 1 = Core loop, sandbox, baseline taint/guardrails (P0).

**Gate test**
A test in a stage's gate; a stage is complete only when all gate tests pass and its Definition of Done is demonstrated. Later stages re-run earlier gate tests as regression.

## Domain extension

**Domain Pack**
Adds capability through extension hooks; narrows kernel behavior but never widens or bypasses kernel invariants.

**Handoff note**
`goal, constraints, completed_steps, modified_files, pending_operations, unresolved_errors, next_actions, source_refs, max_sensitivity`. Produced by compaction; reused by Stage 4 recovery and Stage 5 sub-agent handoff.

**Offload store**
Run-scoped scratch directory inside the sandbox filesystem scope. Only redacted content is ever written there.
