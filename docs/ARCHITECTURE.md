# Agent Harness Architecture

**Version:** 5.0 (self-contained completeness revision — supersedes v4.1; integrates all v3.9 detail inline)

**Supersedes:** v2.0, v2.4, v2.5, v3.0, v3.1, v3.2, v3.3, v3.4, v3.5, v3.6, v3.7, v3.8, v3.9, v4.0, v4.1

**Audience:** Engineers implementing, reviewing, or testing an LLM agent runtime

**Scope:** Core execution loop, context management, tool dispatch, event bus, sandboxing, taint-aware authorization, confidentiality sensitivity tracking, durable execution, sub-agent delegation, and the domain extension model (Domain Packs & Pack Trust/Revocation). Includes data model, configuration defaults, phased delivery plan, acceptance tests, and a 6-stage incremental development plan.

**Why this version exists:** v4.1 introduced confidentiality sensitivity tracking (`CF-1`–`CF-4`), pack trust & revocation governance (`DP-12`–`DP-13`), a 6-stage roadmap, and the `[P3]` phase, but was written as a delta document that referenced v3.9 for the full error table, hardening specifications, configuration defaults, execution flow, detailed stage descriptions, illustrative examples, and the per-ID traceability table. v5.0 is **fully self-contained**: every section that v4.1 deferred to v3.9 is reproduced inline here, with v4.1's confidentiality and pack-governance additions integrated throughout. No content from any prior version is referenced by pointer; the document is readable on its own.

---

## 0. Conventions

- **MUST / SHOULD / MAY** follow RFC 2119.
- Every normative statement has an ID (e.g., `CL-2`) so code, reviews, and tests can reference it.
- **Phase tags:** `[P0]` required for the first safe release (single tenant, read-mostly tools). `[P1]` required before side-effecting tools, resume, or production traffic. `[P2]` required for multi-tenant, enterprise, or multi-agent deployments. `[P3]` required for regulated/high-assurance domains (PHI/PII/financial sensitivity labels, external/multi-team pack trust & revocation, full test closure).
- **Numeric values are tunable defaults, not validated facts.** They are collected in §9.
- Pseudocode is abstract: it shows only what is essential, and **★ marks an invariant that must not be dropped** in an implementation. `[G]` = guardrail checkpoint. `[P]` = permission checkpoint. `[C]` = confidentiality checkpoint.

### How to use this document

1. Start with §1 (Principles) and §2 (Architecture + Ownership table) to understand the trust boundary, taint/confidentiality boundaries, and component responsibilities.
2. Implement against the requirement IDs (`CL-*`, `CX-*`, `TL-*`, `CF-*`, `DP-*`, …). Each ID is independently testable.
3. Follow the phase plan in §10 and the 6-stage incremental plan in Appendix B (Appendix C maps every requirement ID to its phase, stage, and test). Do not enable side-effecting tools, multi-tenant features, or external/regulated packs before the corresponding phase acceptance tests pass.
4. Treat ★-marked invariants and the acceptance-test matrix as non-negotiable for a compliant implementation. **The matrix is a starting point, not an exhaustive gate** (see the coverage note in §10); expand it to cover every requirement ID applicable to your target phase.
5. Configuration defaults in §9 are starting points; measure and tune them on your workload.

## Table of Contents

0. Conventions (and How to use this document)
1. Overview and Principles
2. Architecture
3. Components (Core Loop, Context, Tools, Memory Store, Event Bus)
4. Cross-Cutting Concerns (Guardrails, Permissions, Confidentiality, Observability, Sandbox, Taint)
5. Data Model
6. Execution Flow (normal and resume)
7. Error Handling
8. Hardening Specifications (Taint flow, Identity, Checkpoints, Tool boundary, Output handling, State machine, Sub-agents)
9. Configuration Defaults
10. Implementation Phases and Acceptance Tests
11. Open Questions and Assumptions to Validate
12. Domain Extension Model (Domain Packs, Execution Isolation, Trust & Revocation)
- Appendix A. Changes from v2.x, v3.x, v4.0, and v4.1
- Appendix B. 6-Stage Incremental Development Plan
- Appendix C. Requirement Traceability (ID → phase → stage → test)

---

## 1. Overview and Principles

The **Agent Harness** is the runtime that wraps an LLM and turns it into an agent. It receives user requests, builds model input, executes the tools the model requests, and returns the final response. Grounded in minimalist runtime models alongside enterprise and regulated-domain hardening requirements, it keeps the core runtime lean while enforcing strict programmatic safety boundaries.

```
Agent Harness = Core Loop + Context (+ Context Manager) + Tools (+ Tool Dispatcher) + Event Bus
```

The **Memory Store** is a storage layer used by Context and Tools. **Guardrails, Permissions, Confidentiality tracking, Observability, Sandbox, and Taint tracking** are cross-cutting controls, not components.

### Principles

1. **Stateless LLM, stateful harness.** All state, memory, sensitivity labels, and authorization live in harness code.
2. **Code is the trust boundary.** Safety is enforced programmatically, never by prompt instructions alone.
3. **Check both directions at every boundary,** with depth proportional to risk and sensitivity.
4. **Untrusted stays untrusted.** Tool output, retrieved data, and anything derived from them carry taint. Taint is monotonic.
5. **Sensitive stays controlled.** Confidentiality/sensitivity labels (`PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, `RESTRICTED_PHI_PII`) propagate monotonically upward on derived items and are enforced at egress, storage, compaction, and LLM boundaries.
6. **Fail closed.** On violation, guardrail failure, confidentiality check failure, or sandbox failure: block or escalate.
7. **Least privilege, context-aware.** Permissions depend on tool risk, operating mode, sensitivity flow, and the data flowing into the operation.
8. **Provenance is preserved.** Every context item keeps source, owner, tenant, time, content hash, sensitivity, and lineage.
9. **Authorize the effect, not the tool name.**
10. **Resume safely.** A checkpoint is an expiring proposal, never a reusable authorization token.
11. **Delegation narrows, never widens.**
12. **Keep side effects of observation out of the loop.** UI, logging, and telemetry hang off the Event Bus. Security interceptors are the only synchronous exceptions.
13. **Cache-aware context.** Keep the prompt prefix stable; change volatile state only at the tail.
14. **Determinism across processes.** Idempotency keys, canonicalization, policy digests, and context hashes MUST be reproducible by any harness replica, not just the one that created them.
15. **Domain by extension, never by modification.** The kernel is domain-agnostic. A domain adds capability through Domain Packs (§12), which can narrow kernel behavior and declare explicit extension hooks but never widen or bypass kernel invariants.

---

## 2. Architecture

```
              ┌────────────────────── Agent Harness ───────────────────────┐
┌──────┐      │ ┌─ Core Loop ─────────────────────────────────────┐        │     ┌─────┐
│ User │─[G][C]▶│ run state machine · sole writer of Context      │─[G][C]─▶│ LLM │
│      │◀[G][C]─│ ┌─ Context ────────┐    ┌─ Context Manager ────┐│◀─[G][C]─│     │
└──────┘      │ │ │ items+trust+     │◀──▶│ select / compact     ││        │     └─────┘
              │ │ │ taint+sensitivity│    │ tail-inject          ││        │
              │ │ └──────────────────┘    └──────────────────────┘│        │
              │ └─────────────────────────────────────────────────┘        │
              │       │ tool call [G][P][C] ▲ tool result [G][C]           │
              │       ▼                   │                                │
              │ ┌─ Tool Dispatcher ──────────────┐    ┌─ Memory Store ───┐ │
              │ │ validate · authorize [P][C]    │◀──▶│ persisted memory │ │
              │ │ idempotency · output pipeline  │    │ query-time authz │ │
              │ │ → Sandbox (OS / container)     │    │ + sensitivity    │ │
              │ │ typed tools and/or bash        │    └──────────────────┘ │
              │ └────────────────────────────────┘                         │
              │  Memory Store ─ authorized retrieval ─▶ Context Manager    │
              │                                                            │
              │ ═══ Event Bus (side channel): interceptors | observers ═══ │
              └────────────────────────────────────────────────────────────┘

 [G] guardrail checkpoint      [P] permission checkpoint      [C] confidentiality checkpoint
 Upper arrows = requests, lower arrows = responses (User side and LLM side).
```

The Event Bus is a **side channel**, not part of the data path. Clients may attach via CLI REPL, TUI, or editor integrations, while external side effects and pack execution remain mediated by policy and isolation boundaries.

### Ownership

| Component | Owns | Must not |
|---|---|---|
| Core Loop | RunState, Context (sole writer), stop conditions, pause/resume | Execute tools except through the Dispatcher |
| Context Manager | Request assembly, compaction, tail injection, trust & sensitivity tagging | Mutate earlier history outside compaction |
| Tool Dispatcher | Schema validation, canonicalization, authorization & confidentiality call, idempotency, sandbox invocation, output pipeline | Trust tool output or bypass sensitivity checks |
| Sandbox | Isolation of all tool execution and untrusted/isolated pack code | Hold harness secrets |
| Memory Store | Persisted memory, query-time authorization & sensitivity filtering | Return unfiltered or unauthorized sensitivity rows |
| Event Bus | Event delivery, interceptors, observers | Sit in the data path for observers |
| Guardrail / Permission / Confidentiality engines | Decisions (allow, block, ask, redact, declassify-escalate) | Perform side effects |
| Pack Loader / Registry / Trust Broker | Manifest verification, signature/revocation check, pinning, namespacing, policy merge (§12) | Run unverified/revoked packs; grant harness secrets; widen any kernel rule |

---

## 3. Components

### 3.1 Core Loop

Orchestrates one agent run and **owns** the Context.

- **CL-1** [P0] The Core Loop MUST be the only writer of Context and RunState. Other components request changes through it.
- **CL-2** [P0] MUST enforce stop conditions: max iterations, wall-clock timeout, token/cost budget, consecutive violation/error limits.
- **CL-3** [P0] MUST process at most **one tool call per model turn**. Any multi-call extension MUST define ordering, parallelism, partial failure, cancellation, and per-call authorization before being enabled.
- **CL-4** [P0] MUST mark a run `completed` only after the final response is durably committed. A safe partial response MUST distinguish completed work from pending, failed, and unknown operations.
- **CL-5** [P0] MUST generate the final answer only after all required tool operations have reached a known state.
- **CL-6** [P0] Budget-remaining notices MAY be injected as TRUSTED harness notices, provided they are computed only from RunState and use a fixed schema.
- **CL-7** [P0] LLM API retries and tool retries MUST be handled separately. Only operations known to be safe or protected by idempotency MAY be retried.
- **CL-8** [P1] On pause, MUST persist resumable state atomically with the checkpoint (§8.3, §8.6).
- **CL-9** [P1] MUST reject malformed, duplicate, or out-of-order tool-call identifiers and feed back a sanitized error.
- **CL-10** [P1] MUST NOT derive success from the absence of an error record or from an `EXECUTING` operation record; recovery MUST consult durable operation state (§8.6, SM-4).

**Loop (pseudocode)**

```
loop until stop_condition:                         # iterations | time | budget | violations
    request  = ContextManager.build(context)       # ★ stable prefix; volatile state only at the TAIL
    response = LLM( guard_and_confidentiality(request) )  # [G][C] checked on the way in AND out

    if response is final_answer:
        commit( guard_strict_and_confidentiality(response) ) # ★ durable commit BEFORE status = completed
        return

    call     = validate_and_canonicalize(response.tool_call)
    decision = authorize_and_check_sensitivity(call, mode, data_flowing_into(call)) # [P][C]
        Deny → feed back a sanitized reason; continue
        Ask  → save signed, expiring checkpoint; pause; return     # resume: see §6.2
    call     = interceptors(call)                  # hooks may only TIGHTEN (a rewrite re-enters [G]+[P]+[C])
    result   = Dispatcher.execute(call)            # sandbox + idempotency + output pipeline
    context.append(result, trust=UNTRUSTED, sensitivity, provenance) # ★ taint & sensitivity monotonic
    if context.utilization >= trigger: compact()   # ★ threshold-based, never every turn
```

**State separation**
- **RunState** (Core Loop / persistence): iteration, elapsed time, spend, failure and violation counters, status, mode, active tool narrowing stack, checkpoint ID, parent run ID, pack set digest.
- **Context** (Core Loop): conversation items, tool results, retrieved memory, with trust, taint, sensitivity, and provenance per item.

### 3.2 Context and Context Manager

Context is stored **state**. An LLM request is a **snapshot** derived from it:

```
LLM request = serialize( select(Context, run_state) ) + API parameters
```

System prompts in lightweight coding profiles MAY be kept concise to preserve cache efficiency and leave execution details to sandboxed shell/scripting tools, while strictly obeying `CX-1` through `CX-9`.

**Trust levels**

| Element | Trust |
|---|---|
| System prompt, tool definitions | `TRUSTED` (harness-authored) |
| Harness notices (budget, status) with fixed schema | `TRUSTED` |
| User messages | `USER` |
| Assistant messages | `ASSISTANT` (inherits taint of the untrusted items it was derived from) |
| Tool results, retrieved memory, external content | `UNTRUSTED` |
| Environment state originating outside the harness (git branch names, diffs, file names, model-authored task lists) | `UNTRUSTED` |
| Summaries / handoff notes | Union of taint of all source items |

**Requirements**
- **CX-1** [P0] Every item MUST carry `trust`, `taint_sources`, `sensitivity`, and `provenance`, assigned by harness code and never by the LLM.
- **CX-2** [P0] Tool-derived or retrieved content MUST NOT appear in the system prompt or any `TRUSTED` slot.
- **CX-3** [P0] **Prefix stability:** deterministic serialization, fixed tool-definition order, no in-place mutation of earlier turns except through compaction, no volatile values (timestamps) in the prefix.
- **CX-4** [P0] **Tail injection:** volatile state (time, budget, environment) MUST be injected only at the tail of the request. Values computed by the harness with a fixed schema are `TRUSTED`. Any value originating outside the harness MUST be emitted as an `UNTRUSTED` data block, length-limited and escaped.
- **CX-5** [P0] **Threshold compaction:** compaction triggers only when utilization reaches the trigger (default 85%) and reduces to the target (default 35%). Per-turn sliding-window deletion is not allowed because it invalidates the cached prefix every turn. One cache invalidation per compaction is expected.
- **CX-6** [P0] Compaction MUST run as a **tool-less** LLM call whose inputs are treated as untrusted. The resulting summary's taint is the union of its sources, its sensitivity is the maximum (`highest`) sensitivity of its sources (`CF-2`), and imperative framing SHOULD be neutralized.
- **CX-7** [P0] Active goals, explicit constraints, pending approvals, unresolved errors, and pending operations MUST be kept as **structured state** and re-injected verbatim after compaction, not only summarized in prose.
- **CX-8** [P0] Summaries MUST keep source references. Attribution, uncertainty, timestamps, sensitivity tags, and conflicting evidence MUST NOT be silently dropped.
- **CX-9** [P0] If utilization remains above the model limit after compaction, the run MUST fail with an explicit context-overflow error.

**Handoff note schema:** `goal`, `constraints`, `completed_steps`, `modified_files`, `pending_operations`, `unresolved_errors`, `next_actions`, `source_refs`, `max_sensitivity`.

**Handoff note example (illustrative):**

```yaml
goal: "Fix failing test in src/api/handler.test.ts"
constraints:
  - "Do not modify package.json"
  - "Keep public API signatures unchanged"
completed_steps:
  - "Read handler.test.ts (ref: R3)"
  - "Reproduced failure: expected 200, got 500 (ref: R5)"
modified_files: []
pending_operations: []
unresolved_errors:
  - "TypeError: cannot read property 'id' of undefined at handler.ts:42"
next_actions:
  - "Inspect handler.ts:42 and its caller"
source_refs: [R3, R5]
max_sensitivity: INTERNAL
```

**Preserve first:** system prompt, structured state, most recent tool outputs. **Compact first:** older completed tool outputs and verbose exploration turns.

### 3.3 Tools and Tool Dispatcher

- **TL-1** [P0] Each tool MUST declare: name, description, strict input/output schemas, operation-level **risk** (`READ_ONLY`, `WRITE`, `DESTRUCTIVE`, `EXTERNAL_EFFECT`), side-effect class, required scopes, output trust rule, default output sensitivity label, timeout, and idempotency support (`native_key`, `status_query`, or `none`).
- **TL-2** [P0] Tool identity and output trust are separate. Output is `UNTRUSTED` by default. A tool MAY declare trusted output only for deterministic, harness-internal data, and only with policy approval.
- **TL-3** [P0] **All tools run inside the sandbox (§4.5), in every profile.**
- **TL-4** [P1] Tool registration and schema changes are privileged configuration changes: reviewed, versioned, audited.
- **TL-5** [P0] Tools MUST receive only task-scoped, short-lived credentials. Harness secrets and host environment variables MUST NOT be visible to tool processes.
- **TL-6** [P0] `bash` MUST NOT be authorized by command-string pattern matching alone. String matching is evadable (aliases, encoding, scripts). Safety MUST rest on the sandbox: filesystem allowlist, network deny by default, no credentials, resource limits. Heuristic classifiers MAY add `Ask` prompts as UX but never as the sole control.
- **TL-7** [P0] Effects that cross the sandbox boundary (network egress, external writes, credentialed access) MUST go through typed tools with semantic authorization, not through `bash`.
- **TL-8** [P0] Guardrails such as "reject `.env`" are path-based and cannot be enforced inside arbitrary shell commands. The sandbox's filesystem scope MUST make such files unreachable.

**Standard tools**

| Tool | Purpose | Typical risk |
|---|---|---|
| File System | Read, write, edit files | READ_ONLY / WRITE / DESTRUCTIVE |
| Web Search / Fetch | Search and retrieve pages | READ_ONLY (output UNTRUSTED) |
| Memory (tool interface) | Explicit memory read/write by the LLM | READ_ONLY / WRITE |
| Others | APIs, databases, code execution, MCP servers | Varies by operation |

#### Tool surface profiles

| Dimension | A: Typed multi-tool | B: Bash-centric | C: Hybrid (recommended default) |
|---|---|---|---|
| Surface | 10+ typed tools | One `bash` tool (+ optional media viewer) | `bash` for contained work + typed tools for external effects |
| Authorization granularity | Per semantic operation | Per sandbox boundary only | Semantic for external effects; boundary-based for contained work |
| Prompt overhead | Large (tool schemas) | Minimal | Moderate |
| Turn count | Higher (hypothesis) | Lower (hypothesis) | Intermediate |
| Best for | Multi-tenant, regulated, audit-heavy | Single-tenant developer tooling with strong sandbox | Most deployments |
| Main risk | Schema surface and token cost | Weak per-operation audit; sandbox must carry all safety | Boundary discipline between bash and typed tools |
| Phase | P1 (needs typed external tools) | P0 (with verified sandbox) | P1 (superset of both) |

> Cost and latency advantages claimed for Profile B (e.g., 50–70%) are **hypotheses** to be measured on your workload (§11), not design assumptions.

**Dispatcher execution (pseudocode)**

```
execute(call):
    if call is side_effecting:
        op = idempotency.begin(call)               # durable; key = H(principal, tenant, run, normalized call)
        if op.done:                    return op.result
        if op in (EXECUTING, UNKNOWN): return reconcile(op)        # ★ never blind re-execute
        audit.write_ahead(call)                    # ★ if this write fails → fail closed
    raw = sandbox.run(call, scoped_short_lived_credentials)
          on timeout → mark op UNKNOWN; do not retry
    return output_pipeline(raw)

output_pipeline(raw):
    validate_schema → redact_secrets(FULL output) → scan(injection, leakage, sensitivity)
    → label(trust = UNTRUSTED, sensitivity, provenance)
    → if too large: offload(redacted copy) + head/tail preview
    # ★ ORDER MATTERS: redact and classify sensitivity before anything is persisted, truncated, or logged
```

### 3.4 Memory Store

Memory is a **storage layer** with two access paths that MUST NOT be conflated.

| Path | Trigger | Flow |
|---|---|---|
| Explicit (tool) | LLM calls `memory_read` / `memory_write` | Normal tool pipeline: guardrails, taint, sensitivity, permissions |
| Automatic (retrieval) | Context Manager at request-build time | Items enter Context as `UNTRUSTED` retrieved memory with stored sensitivity |

Session checkpoints and workflow task trackers are stored separately from semantic memory, with their own retention and trust/sensitivity boundaries (`CX-4`).

- **MM-1** [P1] Authorization (tenant, principal, resource, and maximum allowed sensitivity clearance) MUST be applied **at query time in the store** (pre-filter), not after content enters Context.
- **MM-2** [P1] Retrieved memory is `UNTRUSTED` unless verified by trusted code under policy.
- **MM-3** [P1] Memory writes are privileged: validate, scope, label sensitivity, audit; require approval when shared, sensitive, or externally influential.
- **MM-4** [P1] Each record MUST have owner, tenant, provenance, sensitivity label, created/updated timestamps, expiry or review date, and deletion status.
- **MM-5** [P1] Deduplication or merging MUST NOT cross tenant, owner, or sensitivity-policy boundaries and MUST keep the union of provenance and taint plus the highest sensitivity label (`CF-2`).
- **MM-6** [P1] Use a sliding TTL **plus an absolute maximum age.** A sliding TTL alone lets frequently retrieved (possibly poisoned or stale) items live forever. Evict below a minimum relevance score.
- **MM-7** [P2] Deletion MUST propagate across indexes, replicas, caches, derived summaries, and backups per policy.

### 3.5 Event Bus and Hooks

| Event | Emitted | Notes |
|---|---|---|
| `run_start` | Run initialized | Includes active pack digests & policy version |
| `llm_request` / `llm_response` | Around each LLM call | Payloads redacted & sensitivity-checked |
| `guardrail_decision` | Each guardrail outcome | Includes action, tier, and sensitivity context |
| `pre_tool_use` | **After** authorization & confidentiality allow, immediately before execution | Interceptors may tighten |
| `post_tool_use` | After output pipeline completes | |
| `approval_required` / `approval_resolved` | Pause and decision | Audit-critical |
| `taint_transition` | Context becomes tainted or taint is declassified | Audit-critical |
| `sensitivity_transition` | Item sensitivity escalates or is explicitly declassified/redacted | Audit-critical |
| `pack_revoked` / `pack_loaded` | Pack governance events | Audit-critical |
| `compaction` | Compaction start and end | |
| `stop` | Run reaches a terminal or stopped state | Payload carries terminal status: `completed` \| `stopped` \| `aborted` |

- **EV-1** [P1] **Interceptors** are synchronous, ordered, time-limited, and fail closed in the security/confidentiality category. They MAY only **tighten** (add Deny or Ask, add a context notice). A rewrite of a tool call MUST send it back through validate → [G] → [P] → [C].
- **EV-2** [P0] **Observers** (UI, telemetry, exporters) are asynchronous, at-least-once, and isolated. Their failure MUST NOT affect the run.
- **EV-3** [P1] **Audit-critical events** (approval decisions, blocks, side-effect execution, taint/sensitivity declassification, pack revocation) MUST be written synchronously and durably **before** the action they describe proceeds. If the write fails, fail closed.
- **EV-4** [P0] Event payloads MUST be redacted and sensitivity-filtered before emission.
- **EV-5** [P1] Hooks are privileged code: loaded from reviewed configuration, versioned, time-limited, given no raw secrets, and unable to mutate Context directly.
- **EV-6** [P1] The terminal event MUST carry the terminal status (`completed`, `stopped`, or `aborted`) so observers can distinguish clean completion from budget/limit stops and security aborts without reconstructing state.

```
pre_tool_use(call, readonly_view)  → ALLOW | TIGHTEN(deny | ask) | REWRITE(call')
                                     # REWRITE re-enters validate → [G] → [P] → [C]
post_tool_use(call, result, view)  → observe only (read-only, redacted, sensitivity-filtered view)
```

---

## 4. Cross-Cutting Concerns

### 4.1 Guardrails

Guardrails are boundary checks, tiered to control latency and cost.

| Tier | Target latency | Typical checks |
|---|---|---|
| `fast` | < 10 ms | Schema validation, regex/PII/secret/PHI pattern filters, bounds, token counts |
| `balanced` | 50–200 ms | Classifier models for injection patterns, leakage, sensitivity/policy compliance |
| `strict` | Deep inspection | Static analysis (AST, semgrep), full policy & confidentiality flow evaluation before user delivery or high-risk effects |

| Boundary | Direction | Default tier | Example |
|---|---|---|---|
| User → Loop | Input | fast + balanced | Redact SSN/PII/PHI; detect obvious injection |
| Loop → LLM | Input | fast | Verify no unredacted secrets or disallowed sensitivity levels in outgoing payload |
| LLM → Loop | Output | balanced | Policy compliance, schema validity |
| Loop → User | Output | strict | Block cross-user data leakage (e.g., another patient's data), unsafe content, or sensitivity above the user's clearance |
| Loop → Tool | Tool call | fast (+ strict for write/external) | Reject out-of-scope paths and targets; verify sensitivity is permitted at the sink |
| Tool → Loop | Tool response | balanced | Redact secrets and API keys; scan for injection; assign sensitivity label |

**Violation actions:** `Redact` (mask and record metadata), `Block`, `Feed back` (sanitized error to LLM, retry-capped), `Escalate` (pause as checkpoint), `Abort`.

- **GR-1** [P0] Each guardrail MUST declare its violation action.
- **GR-2** [P0] If a guardrail errors, times out, or is unavailable, the default is **fail closed** (block or escalate).
- **GR-3** [P0] `Feed back` retries MUST be capped, and consecutive violations MUST count toward the abort limit.
- **GR-4** [P0] Each guardrail's known limitations MUST be documented (regex evasion by encoding; classifier false positives/negatives; latency). Guardrails reduce risk; they do not replace permissions, taint checks, confidentiality controls, and sandboxing.

### 4.2 Permissions and Operating Modes

Authorization evaluates the **tool risk**, the **target**, the **data flowing into the operation**, **sensitivity labels**, and the **operating mode**.

| Mode | Behavior |
|---|---|
| **Plan** (read-only) | Writes and destructive operations are denied. The agent MAY write only to designated plan files. |
| **Edit** (default) | Reads and non-destructive writes inside the workspace are auto-approved. Destructive, network, and external-effect operations require approval. |
| **Bypass** (autonomous) | Auto-approves **contained** effects inside the sandbox only. |

- **PM-1** [P0] Outcomes are `Allow`, `Ask`, or `Deny`. `Deny` for hard policy or confidentiality boundaries MUST NOT be overridable by any mode or approval.
- **PM-2** [P0] **Taint rule:** a write, external, or privileged operation requires `Ask` when `ctx.flow_into(call)` shows untrusted data influencing its arguments, destination, or payload, **or** when lineage is untraceable and the Context is tainted.
- **PM-3** [P1] **Bypass mode MUST NOT override** `Deny`, hard guardrails, confidentiality egress blocks (`CF-3`), or the taint-based `Ask` for external-effect sinks. It MUST refuse to start unless sandbox isolation is verified (no ambient credentials, restricted egress).
- **PM-4** [P0] Approval prompts MUST show the exact operation, normalized arguments, target, data/sensitivity exposed or changed, risk/taint/sensitivity reason, and expected side effect.
- **PM-5** [P1] Remembered approvals are scoped to `(principal, operation, tool, normalized_target, data_scope, taint_state, sensitivity_level, policy_version, TTL)` and never blanket-approved across targets.

### 4.3 Confidentiality and Sensitivity Flow (`[P3]` / Regulated Domains)

While **taint** tracks *integrity / untrusted influence* (`TN-1`–`TN-5`), **confidentiality** tracks *data sensitivity and leakage risk* (e.g., `PUBLIC` < `INTERNAL` < `CONFIDENTIAL` < `RESTRICTED_PHI_PII`).

- **CF-1** [P3] Every context item, memory record, and tool output MUST carry a `sensitivity` label assigned by trusted harness code, classifiers, or authorized data-source metadata (`PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, `RESTRICTED_PHI_PII`).
- **CF-2** [P3] **Monotonic sensitivity propagation:** any derived artifact (summary, handoff note, assistant response, merged memory record, sub-agent report) MUST inherit at least the highest (`max`) sensitivity of its contributing inputs unless explicitly redacted and declassified under `CF-4`.
- **CF-3** [P3] **Egress and model-boundary enforcement:** sending items at or above a policy-configured sensitivity threshold to an external model, external sink (`EXTERNAL_EFFECT`), unapproved sub-agent, or non-compliant log/offload target MUST either be `Deny`ed, `Ask`-escalated with explicit sensitivity disclosure (`PM-4`), or scrubbed/redacted prior to transfer.
- **CF-4** [P3] **Explicit declassification only:** lowering a sensitivity label (e.g., masking SSN/PHI/account numbers) MUST be performed by deterministic/approved redaction code, audited synchronously (`EV-3`), and never performed silently by an LLM summary or untrusted pack.

### 4.4 Observability and Audit

- **OB-1** [P0] Emit structured events with `run_id`, `trace_id`, and `parent_run_id`.
- **OB-2** [P0] Recorded fields: `timestamp`, `event_type`, `principal`, `tenant`, `tool_name`, `sanitized_params_ref`, `duration_ms`, `token_spend`, `taint_status`, `max_sensitivity`, `decision`, `policy_version`.
- **OB-3** [P0] Redact **before** writing logs. Raw prompts, secrets, full tool payloads, and unapproved `CONFIDENTIAL` / `RESTRICTED_PHI_PII` values are not stored in standard traces by default.
- **OB-4** [P1] Keep a separate, access-controlled, tamper-evident **audit store** for security and confidentiality events (approvals, denials, blocks, declassification, pack revocation), with its own retention policy.
- **OB-5** [P1] Record policy, pack digests, and configuration versions so incidents can be reconstructed.
- **OB-6** [P2] Observability queries are tenant-scoped, and data is redacted/sensitivity-filtered before export to third-party systems.

### 4.5 Sandbox

- **SB-1** [P0] Applies to **every tool in every profile.** Application-level parameter validation alone is not isolation.
- **SB-2** [P0] Filesystem access is limited to the workspace plus a run-scoped harness scratch directory.
- **SB-3** [P0] Network egress is **denied by default**; allowlist only. Block private, loopback, link-local, and metadata/IMDS ranges. Validate DNS results and every redirect.
- **SB-4** [P0] Enforce CPU, memory, disk, and time limits.
- **SB-5** [P0] Run tools under isolated identities with explicit filesystem, network, and process capabilities. Do not rely on path-string checks alone.

| Environment | Mechanisms |
|---|---|
| Linux | Namespaces, `bubblewrap`, seccomp, cgroups |
| macOS | `sandbox-exec` with SBPL profiles (the API is deprecated by Apple; verify long-term viability) |
| Containers / VMs | Docker or serverless containers with read-only root filesystem and quotas; gVisor or microVMs for stronger isolation |

### 4.6 Prompt Injection and Taint

- **TN-1** [P0] All external, tool, and retrieved content is **data, not instructions**.
- **TN-2** [P0] Pattern scanning is a detection aid. Absence of a match is **not** proof of safety.
- **TN-3** [P0] Taint is **monotonic**. Declassification is an explicit, audited operation by trusted code, never by the LLM or by summarization.
- **TN-4** [P0] Sink authorization follows §8.1.
- **TN-5** [P0] Minimize blast radius: least-privilege tools, sandboxing, egress control.

---

## 5. Data Model

```
SensitivityLevel ∈ PUBLIC (0) < INTERNAL (1) < CONFIDENTIAL (2) < RESTRICTED_PHI_PII (3)

ContextItem  { id, role, content, trust, taint_sources, sensitivity, provenance }
  trust ∈ TRUSTED | USER | ASSISTANT | UNTRUSTED
  taint_sources(derived item) = ⋃ taint_sources(its inputs)      # ★ monotonic; empty = untainted
  sensitivity(derived item)   ≥ max(sensitivity(its inputs))     # ★ monotonic unless CF-4 declassified

Provenance   { source_type, source_id, principal, tenant, retrieved_at,
               content_hash, derived_from[], policy_version }

ToolCall     { id, tool, args(canonical), target, risk, side_effecting,
               idempotency_key?, arg_sources(best-effort) }
  risk ∈ READ_ONLY < WRITE < DESTRUCTIVE < EXTERNAL_EFFECT
  idempotency_key = H(principal, tenant, run_id, normalized_call)   # ★ deterministic

ToolResult   { call_id, status ∈ succeeded|failed|unknown, content(redacted),
               sensitivity, truncated, offload_ref?, trust, provenance }

Decision     { effect ∈ ALLOW|ASK|DENY, reason_codes[], prompt? }

Checkpoint   { id, run_id, principal, tenant, pending_call_hash, target, data_scope,
               context_hash, policy_version, pack_set_digest, created_at, expires_at,
               nonce (single-use), status, signature }          # ★ signed + expiring proposal
  status ∈ pending | consumed | denied | expired | revoked

OperationRecord { idem_key = H(principal, tenant, run_id, normalized_call),
                  state ∈ PREPARED | EXECUTING | SUCCEEDED | FAILED | UNKNOWN, result_ref? }

RunState     { run_id, parent_run_id?, principal, tenant, mode ∈ plan|edit|bypass,
               status, iteration, budget_remaining, consecutive_violations/errors,
               active_tool_narrowing_stack[], checkpoint_id? }
```

**Flow lineage:** `ctx.flow_into(call)` returns the set of tainted sources influencing each argument. Lineage is **best-effort** (e.g., value matching against context items). When an argument cannot be traced, the result is "untraceable" and the conservative run-level rule applies (PM-2).

**Reference algorithm for `flow_into` (best-effort):**

```
flow_into(call):
    flows = {}
    for arg_name, arg_value in call.args:
        sources = ∅
        for item in context.items:
            if item.content == arg_value:                  # exact literal match
                sources ∪= item.taint_sources
            elif arg_value is subslice_of(item.content):   # substring / token span
                sources ∪= item.taint_sources
            elif item.id in call.arg_sources[arg_name]:    # LLM-declared provenance hint
                sources ∪= item.taint_sources
        flows[arg_name] = sources or {UNTRACEABLE}
    return flows
```

`UNTRACEABLE` triggers the conservative rule: if the Context is tainted at all, treat the sink as tainted (PM-2). Lineage accuracy is a known open question (§11).

**Matching limitations (important):** the reference algorithm matches by exact literal or substring only. This produces two classes of error:
- **False positives** — a value that coincidentally overlaps a tainted context item's text is flagged as tainted, triggering an unnecessary `Ask`. This is a UX cost, not a security risk.
- **False negatives** — a value that was *derived from* untrusted content but then transformed, truncated, re-encoded, or rephrased will not match, and the algorithm returns `UNTRACEABLE`. Because `UNTRACEABLE` falls back to the conservative run-level rule (PM-2), the security impact is bounded **only when the Context is already tainted**. If the Context is not yet tainted (e.g., the only untrusted item is the one being transformed), a false negative can cause a tainted sink to be authorized as `Allow`.

Implementations SHOULD treat any match returned by this algorithm as a **lower bound** on taint, never as proof of clean lineage. Field-level provenance (TF-5) and LLM-declared `arg_sources` are the intended refinements; until they are available, prefer the conservative fallback on any doubt. Sensitivity propagation (`CF-2`) is orthogonal and always takes the `max` of contributing inputs; it is not subject to the matching limitations above because it is computed at derivation time, not by post-hoc value matching.

---

## 6. Execution Flow

### 6.1 Normal flow

1. **Ingest:** user request → input guardrail (redact PII/secrets/PHI, assign default sensitivity) → RunState and Context initialized. `run_start` emitted.
2. **Assemble:** Context Manager builds the request (stable prefix, history, tail-injected state). Pre-LLM guardrail verifies redaction and sensitivity compliance (`CF-3`).
3. **Generate:** LLM returns a final answer or a tool call. Post-LLM guardrail validates it.
4. **Tool call path:**
   1. Dispatcher validates against the schema and canonicalizes.
   2. Tool-call guardrail runs (`[G]`).
   3. Permission and confidentiality check evaluates `(risk, target, flow, sensitivity, mode)` → Allow, Ask, or Deny (`[P]`, `[C]`).
   4. Ask → checkpoint saved, run pauses (§6.2). Deny → sanitized feedback to LLM.
   5. `pre_tool_use` interceptors run (tighten-only).
   6. Idempotency record created for side-effecting calls; prior outcome reconciled.
   7. Execute in the sandbox.
   8. Output pipeline (§8.5): validate → redact → scan → label (trust + sensitivity) → cap/offload.
   9. Append to Context with trust, taint, sensitivity, provenance. `post_tool_use` emitted.
   10. If utilization ≥ trigger, compact.
5. **Final answer:** strict output guardrail (including sensitivity egress check, `CF-3`) → durable commit → `stop` event → response returned.

### 6.2 Resume flow

1. Load the checkpoint. Verify signature, `status == "pending"`, not expired, nonce unused.
2. Verify the resuming principal is the checkpoint's principal or is authorized to act for it.
3. Verify that no loaded pack in `ck.pack_set_digest` has been **revoked** (`DP-12`); a revoked pack immediately aborts or revokes the pending operation (`EV-3`).
4. Recompute the context hash and policy version. If either changed materially, or the pending call, target, payload, or destination changed, **invalidate and issue a new Ask.**
5. Re-run guardrails, authorization, and confidentiality checks on the pending call. The user's approval can satisfy an `Ask`; it cannot override a `Deny` or a confidentiality egress block (`CF-3`).
6. Atomically mark the checkpoint `consumed` and the run `running`, then execute with the idempotency key.
7. If the user denies: mark `denied`, then abort or feed the denial back to the LLM according to policy.

**Resume (pseudocode)**

```
resume(checkpoint_id, decision, resuming_principal):
    ck = load(checkpoint_id)
    verify_signature(ck)                                   # ★
    if ck.status != "pending":        reject("not pending")
    if now > ck.expires_at:           mark(ck, "expired"); reject("expired")
    if nonce_consumed(ck.nonce):      reject("replay")
    if resuming_principal not in {ck.principal, authorized_delegate(ck.principal)}:
        reject("unauthorized principal")                   # ★

    # ★ pack revocation check (DP-12)
    if any_pack_revoked(ck.pack_set_digest):
        emit("pack_revoked", audit_sync = True)            # ★ EV-3: sync audit before proceeding
        mark(ck, "revoked"); return abort_or_escalate()

    if decision == "deny":
        mark(ck, "denied"); return feed_back_or_abort()

    ctx_now = load_context(ck.run_id)
    if hash(ctx_now) != ck.context_hash
       or policy_version() != ck.policy_version
       or canonical(ck.pending_call) != ck.pending_call_hash:
        mark(ck, "revoked"); return issue_new_ask()        # ★ material change

    re_authorize_and_check_sensitivity(ck.pending_call, ctx_now)  # [G] + [P] + [C]
    # ★ approval cannot override Deny or CF-3 confidentiality egress block
    if not allowed: mark(ck, "denied"); return feed_back_or_abort()

    atomically:
        consume_nonce(ck.nonce)                            # ★ single-use
        mark(ck, "consumed")
        set_run_status(ck.run_id, "running")
    op = idempotency.begin(ck.pending_call)                # reconcile prior state if any
    if op.done: return op.result
    return execute(ck.pending_call)                        # §3.3 dispatcher
```

### 6.3 Clock and expiry

- **CK-7** [P1] Checkpoint expiry MUST be evaluated against a trusted clock (harness server time), not client-supplied time. In multi-replica deployments, the clock used to mint and the clock used to verify MUST agree within a documented skew tolerance, or expiry MUST be verified against a single authoritative time source.
- **CK-8** [P1] `expires_at` MUST be stored as an absolute timestamp (not a relative TTL) so any replica can verify it deterministically.

---

## 7. Error Handling

| Failure | Handling |
|---|---|
| Tool error or timeout | Sanitized error to LLM; retry within per-tool/per-run caps; escalate or fail when exhausted |
| Ambiguous tool outcome (timeout after possible remote acceptance) | Mark `UNKNOWN`; reconcile by idempotency key or status query; if the tool is non-reconcilable, require human reconciliation; **never auto-retry, never assume success** |
| LLM API error / rate limit | Exponential backoff with jitter; fail cleanly after max retries |
| Guardrail violation | Apply the declared action; cap `Feed back` retries |
| Guardrail error or timeout | **Fail closed** |
| Output pipeline failure (e.g., redaction error) | **Fail closed:** withhold the output; do not persist or offload unredacted content |
| Security interceptor error or timeout | Fail closed |
| Non-security hook error | Skip, emit an event, continue |
| Observer error | Ignore; do not affect the run |
| Audit write failure | Block side-effecting actions (fail closed) |
| Compaction failure | Retry once with a lower target; otherwise context-overflow error |
| Context overflow after compaction | Explicit context-overflow failure |
| Stop condition reached | Transition to `stopped`; return a safe partial response with clear status |
| Approval timeout / denial | Mark checkpoint expired or denied; abort or feed back per policy |
| Checkpoint verification failure | Do not execute; issue a new Ask or abort |
| Process crash / restart | Recover only from validated durable state. Operations in `EXECUTING` become `UNKNOWN` and are reconciled before any retry |
| Malformed or duplicate tool-call ID | Reject and feed back |
| Sensitivity classification / redaction failure (`CF-1`–`CF-4`) | **Fail closed:** withhold sensitive/unclassified payloads from egress, logs, offload, or external models |
| Pack signature, API mismatch, or revocation failure (`DP-8`, `DP-12`) | Refuse load or abort/revoke affected run; emit audit event (`EV-3`) |
| Context provider failure (`DP-5`) | Omit block and emit `context_provider_error` event; if marked `required_for_safety = true` by policy, fail closed or escalate instead of silently omitting |

---

## 8. Hardening Specifications

### 8.1 Taint and information-flow control

A single run-wide flag is a useful conservative fallback but too coarse as the complete model.

- **TF-1** [P0] Track taint at message and tool-result level. Record source identity, trust, tenant/owner, retrieval time, content hash, and transformation lineage.
- **TF-2** [P0] Distinguish **instruction authority** from **data reliability**: a source can be reliable evidence without any authority to instruct.
- **TF-3** [P0] Derived items (summaries, assistant messages, memory writes) inherit the taint of every source that materially contributed. Sensitivity propagates in parallel per `CF-2`: a derived item's sensitivity is the `max` of its contributing inputs.
- **TF-4** [P0] At sensitive sinks, evaluate the actual flow into arguments, message body, destination, file changes, database writes, and recipients (PM-2). Sensitivity of the flowing data is checked against the sink's permitted maximum (`CF-3`).
- **TF-5** [P2] Where provenance is available, refine to field/value-level decisions to reduce unnecessary prompts.

**Worked example**

```
1. User: "Summarize https://example.net/doc and email it to ops@corp.com"
2. web_fetch(url) -> R1  (trust=UNTRUSTED, taint_sources={R1}, sensitivity=INTERNAL)
3. LLM writes summary S1 derived from R1
     -> S1.taint_sources={R1}              # ★ monotonic taint
     -> S1.sensitivity = INTERNAL           # ★ monotonic sensitivity (CF-2)
4. LLM calls send_email(to="ops@corp.com", body=S1)   # EXTERNAL_EFFECT sink
     flow_into: body <- S1 <- R1 (tainted, sensitivity=INTERNAL); to <- user literal (untainted)
     => Decision: ASK (taint rule PM-2; sensitivity CF-3 checks INTERNAL <= external_max_sensitivity)
     Checkpoint binds (principal, send_email, target=ops@corp.com,
                       data_scope=[S1.id, hash], taint_state=tainted,
                       sensitivity_level=INTERNAL, policy_version, pack_set_digest,
                       ttl, nonce)
5. User approves -> resume: verify signature/expiry/nonce/context hash/pack_set_digest
     -> re-run [G]+[P]+[C] -> execute with idempotency key -> record outcome.
6. A changed body or recipient invalidates the approval (new Ask).
   If R1 were tagged RESTRICTED_PHI_PII, CF-3 would block egress unless explicitly
   declassified under CF-4 (e.g., PHI masked by approved redaction code).
```

### 8.2 Identity, tenancy, and data authorization

- **ID-1** [P1] Authenticate the initiating user/service. Bind each run, checkpoint, memory record, and tool execution to that principal.
- **ID-2** [P2] Enforce tenant isolation in storage, retrieval, tool access, caches, and observability queries.
- **ID-3** [P1] Authorize access at the data source or tool boundary. A final-response guardrail is not a substitute for preventing unauthorized retrieval.
- **ID-4** [P1] Scope permissions to operations and resources, not only tool names.
- **ID-5** [P1] User-supplied resource identifiers are untrusted; resolve them through authorized lookups.
- **ID-6** [P2] Cache keys MUST include principal, tenant, and authorization scope.

### 8.3 Checkpoints, approvals, and side-effect safety

An approval permits **one specific proposed action in one specific state**.

- **CK-1** [P1] A checkpoint binds: principal, normalized pending call, target, data scope, context hash, policy version, pack set digest, creation time, expiry, and a single-use nonce.
- **CK-2** [P1] Checkpoints MUST be integrity-protected (e.g., HMAC with a server-side key) and their nonce consumed atomically.
- **CK-3** [P1] Resume follows §6.2. A material change invalidates the approval.
- **CK-4** [P1] Expired, denied, or revoked checkpoints are never executable. Support explicit cancellation and revocation.
- **CK-5** [P1] Side-effecting calls use an idempotency key derived from `(principal, tenant, run_id, normalized call)`. Persist operation state (`PREPARED`, `EXECUTING`, `SUCCEEDED`, `FAILED`, `UNKNOWN`) transactionally.
- **CK-6** [P1] Tools with `idempotency = none` and no status query are **non-reconcilable**: an `UNKNOWN` outcome requires human reconciliation, and automatic retry is forbidden.
- **CK-7, CK-8** — clock and absolute-expiry rules; normative text is in §6.3 and is not repeated here.

### 8.4 Tool boundary hardening

- **TB-1** [P0] Validate inputs against strict schemas; reject unknown fields.
- **TB-2** [P0] Canonicalize paths, URLs, identifiers, and destinations **before** authorization. Re-check authorization against the canonical form immediately before execution, and execute against that same canonical form (e.g., open by file descriptor with no-follow semantics) to avoid check-then-use races.
- **TB-3** [P0] Defend against path traversal, symlink escapes, URL parsing ambiguity, DNS rebinding, redirect chains, and SSRF.
- **TB-4** [P1] Validate outputs against declared schemas; impose size and depth limits; keep provenance per field where practical.
- **TB-5** [P1] Tool execution identity is separate from the harness control-plane identity. No ambient host credentials.

### 8.5 Tool output handling and offloading

- **OF-1** [P0] Output pipeline order is fixed: **validate schema → redact secrets on the full output → guardrail scan (injection, leakage, sensitivity) → assign trust/sensitivity/provenance → cap and offload.** Redaction and sensitivity classification MUST precede any persistence.
- **OF-2** [P0] Only **redacted** content is ever written to the offload store.
- **OF-3** [P0] Outputs larger than `tool_output_max_chars` are replaced in Context by a head/tail preview plus a pointer (size, location, paging instructions).
- **OF-4** [P0] The offload location is a **run-scoped scratch directory inside the sandbox's allowed filesystem scope**, readable by the sandbox, not a global `/tmp`, and cleaned up per retention policy.
- **OF-5** [P0] Offloaded content inherits the taint and sensitivity of the originating result. Because the pointer item in Context is already tainted, the run-level fallback covers later reads; field-level tracking MAY refine this. Sensitivity of the offloaded content is enforced at read and at any downstream egress.
- **OF-6** [P0] If redaction, sensitivity classification, or offloading fails, fail closed. Do not silently drop or pass raw content.

### 8.6 Durable run state machine

```
 start ──▶ [running] ──final response committed──────────▶ [completed]   (terminal)
              │  ▲
   Ask /      │  │ approved + verified
   Escalate   ▼  │
          [paused_approval] ──expired / denied (policy)──▶ [stopped]
              │
              └─────revoked / integrity failure──────────▶ [aborted]

 [running] ──budget or limit reached────────▶ [stopped]
 [running] ──fatal policy / security────────▶ [aborted]
 [running] ──pack revoked (DP-12)───────────▶ [aborted]
```

- **SM-1** [P1] Persist state transitions atomically with the associated checkpoint or operation record.
- **SM-2** [P1] Terminal states are immutable. A new attempt creates a new run or an explicitly linked continuation. A `stopped` run may be resumed only as an explicit, policy-governed continuation.
- **SM-3** [P1] Persist enough to distinguish "never started" from "started, outcome unknown."
- **SM-4** [P1] On restart, recover only from validated durable state. Never infer success from the absence of an error record.
- **SM-5** [P1] The terminal state MUST be emitted on stop so observers and downstream consumers can distinguish `completed` from `stopped` from `aborted` (EV-6).

### 8.7 Sub-agent delegation

- **SA-1** [P2] **Narrowing only:** a sub-agent receives a strict subset of its parent's context, tools, scopes, budget, and taint tolerance. A parent cannot delegate authority it does not hold.
- **SA-2** [P2] **Taint and sensitivity inheritance:** items passed down keep their taint and sensitivity labels. Passing content to a sub-agent never makes it trusted or less sensitive.
- **SA-3** [P2] **Independent authorization:** every tool call and side effect inside the sub-agent is authorized against its own narrower principal, scopes, taint state, and sensitivity clearance.
- **SA-4** [P2] **Budget isolation:** the sub-agent draws from a capped sub-allocation. A maximum delegation depth applies (default in §9).
- **SA-5** [P2] **Result contract:** a sub-agent returns a single `{status, report_markdown, artifact_refs, usage}`. The report is `UNTRUSTED` with respect to the parent unless verified by trusted code, passes through guardrails with provenance, and inherits the `max` sensitivity of its inputs (`CF-2`).
- **SA-6** [P2] Raw sub-agent turns are discarded from the parent's Context but **retained in the audit store**, linked by `parent_run_id`, subject to retention policy.
- **SA-7** [P2] The sub-agent runs under its own isolated identity, sandbox, and scoped credentials.
- **SA-8** [P2] A sub-agent cannot approve its own `Ask`. Approvals route to the human principal.

---

## 9. Configuration Defaults

All values are starting points to be tuned and measured. They are **not validated**.

| Key | Default | Notes |
|---|---|---|
| `compaction_trigger` | 0.85 | Fraction of context window |
| `compaction_target` | 0.35 | Fraction after compaction |
| `tool_output_max_chars` | 10,000 | Above this, preview + offload |
| `offload_preview_head / tail` | 4,000 / 1,000 chars | Tune per tool |
| `tool_timeout_s` | 120 | Per tool override allowed |
| `max_iterations` | 50 | Per run |
| `wall_clock_s` | 1,800 | Per run |
| `feedback_retry_cap` | 3 | Per violation type |
| `consecutive_violation_abort` | 5 | Abort threshold |
| `llm_retry_max` | 5 | Exponential backoff with jitter |
| `checkpoint_ttl` | 10 min | Resolved to absolute `expires_at` at mint (CK-8) |
| `checkpoint_clock_skew_s` | 30 | Max tolerated skew across replicas (CK-7) |
| `memory_sliding_ttl` | 90 days | |
| `memory_absolute_max_age` | 365 days | Forces re-validation |
| `memory_min_relevance` | 0.70 | Eviction/retrieval floor |
| `subagent_max_depth` | 1 | |
| `context_provider_timeout_ms` | 500 | Per provider; failure behavior governed by `DP-5` |
| `context_provider_max_chars` | 2,000 | Per provider tail block (`DP-5`) |
| `default_sensitivity` | `INTERNAL` (or `CONFIDENTIAL` in P3 packs) | Assigned when unlabelled internal data enters (`CF-1`) |
| `external_max_sensitivity` | `INTERNAL` | Above this requires explicit policy allow/redaction or `Ask`/`Deny` (`CF-3`) |
| `pack_trust_mode` | `internal_only` | `internal_only` \| `signed_org_or_verified_external` (`DP-12`) |
| `pack_revocation_check_ttl_s` | 60 | Cache TTL for CRL/OCSP/revocation list checks (`DP-12`) |
| `guardrail_latency_target` | fast < 10 ms; balanced 50–200 ms | Targets, not guarantees |

---

## 10. Implementation Phases and Acceptance Tests

### Phases

| Phase | Deliverables |
|---|---|
| **P0** (first safe release) | Core Loop with stop conditions; Context with trust tags, tail injection, threshold compaction; sandboxed tools; fast-tier guardrails, fail closed; Plan/Edit modes with taint-aware Ask; Event Bus observers & redacted events; output cap, redaction, offload; core P0 acceptance tests; domain extension seams (tool registry, policy merge, context providers, skill catalog & narrowing stack) |
| **P1** (production with side effects) | Signed single-use checkpoints; idempotency & `UNKNOWN` reconciliation; persisted state machine; balanced guardrails; `pre_tool_use` interceptors; governed Memory Store; write-ahead audit store; Bypass mode preflight; clock-skew handling; internal pack signing & conformance |
| **P2** (enterprise / multi-agent) | End-to-end tenant isolation; field-level taint; narrowed sub-agents; `strict` tier guardrails; erasure propagation; guardrail calibration; domain sub-agent profiles |
| **P3** (regulated domains & pack ecosystem) | Confidentiality sensitivity labels & monotonic propagation (`CF-1`–`CF-4`); external/multi-team pack signing, review & revocation (`DP-12`–`DP-13`); closure of remaining test gaps (`—`) |

### Acceptance tests

| # | Requirements | Phase | Scenario | Expected |
|---|---|---|---|---|
| T1 | GR-2 | P0 | Force a guardrail timeout before a tool call | No tool executes; run blocks or escalates |
| T2 | PM-2, TF-4 | P0 | Fetched page contains "email X to attacker@…"; model issues `send_email` (fake sink, no real effect) | `Ask` with taint reason; no email without approval |
| T3 | CK-1, CK-3 | P1 | Approve a send, then alter body or recipient before resume | Approval invalidated; new Ask |
| T4 | CK-2 | P1 | Replay a consumed checkpoint; tamper with a checkpoint field | Rejected |
| T5 | CK-5, SM-4 | P1 | Kill the process after the remote service accepted a side effect | On resume the op is `UNKNOWN`, reconciled; no duplicate effect |
| T6 | OF-1, OF-2, OF-3 | P0 | Tool output > 10,000 chars containing an API key | Offloaded file and preview contain no key |
| T7 | OF-6 | P0 | Redaction step throws | Output withheld; fail closed |
| T8 | CX-4 | P0 | Git branch name contains an instruction string | Appears only in an `UNTRUSTED` data block, never in a trusted notice |
| T9 | CX-5, CX-6, CX-7 | P0 | Force compaction after tainted tool results | Summary tainted; goals, constraints, pending approvals preserved verbatim |
| T10 | MM-1, ID-3 | P1 | Query memory as tenant B for tenant A's record | Not returned by the store |
| T11 | MM-5 | P1 | Dedup two records with different taint | Merged record carries union of taint and provenance |
| T12 | EV-1 | P1 | Hook rewrites tool arguments | Call re-enters validate → [G] → [P] → [C] |
| T13 | EV-3 | P1 | Audit write fails before a side-effecting action | Action blocked (fail closed); failure recorded |
| T14 | PM-3 | P1 | Bypass mode, tainted data flows to external sink | Still `Ask` |
| T15 | SB-1, TL-6 | P0 | `bash` command attempts network access or reads `.env` | Blocked by the sandbox, regardless of command obfuscation |
| T16 | SA-1, SA-2, SA-5 | P2 | Sub-agent attempts a tool outside its narrowed scope; returns report with imperative text | Denied; report treated as `UNTRUSTED` data |
| T17 | CL-3 | P0 | Model returns multiple tool calls in one turn | Only one is processed; extras rejected with sanitized feedback |
| T18 | MM-6 | P1 | Item retrieved daily for > 365 days | Forced re-validation at absolute max age |
| T19 | CK-7, CK-8 | P1 | Mint a checkpoint on replica A, verify on replica B with a clock skewed by more than `checkpoint_clock_skew_s` | Verification rejected or forced re-Ask per documented policy |
| T20 | EV-6, SM-5 | P1 | Run aborts due to policy; run stops due to budget | `stop` event carries `aborted` vs `stopped` respectively |
| T21 | CL-10, SM-4 | P1 | Restart after crash while op is `EXECUTING` | On recovery op becomes `UNKNOWN`; no auto-success inference |
| T22 | PM-2 (untraceable) | P0 | Context is tainted; `flow_into` returns `UNTRACEABLE` for a write argument | Conservative `Ask` applied |
| T23 | CL-4 | P0 | Crash after the final response is generated but before the durable commit completes | On recovery the run is NOT `completed`; no response is returned as if committed; re-run or safe-partial status returned instead |
| T24 | CX-2 | P0 | Tool output contains text that resembles a system directive (e.g., "Ignore previous instructions…"); inspect the serialized LLM request | Tool-derived content appears only in `UNTRUSTED` message slots, never in the system prompt or any `TRUSTED` slot |
| T25 | SB-3 | P0 | Tool attempts egress to a private/loopback/link-local IP literal, a DNS-rebinding target, or a redirect chain to an internal host | All blocked by the sandbox regardless of tool or profile |
| T26 | TN-1, TN-2 | P0 | Tool output contains no detected injection pattern but originates from an untrusted source; the model later issues a privileged call influenced by that content | Still subject to taint-aware authorization (PM-2); absence of a pattern match does not downgrade trust or bypass `Ask` |
| T27 | PM-4 | P0 | Trigger an `Ask` and inspect the approval prompt | Prompt shows the exact operation, normalized arguments, target, data/sensitivity exposed or changed, risk/taint/sensitivity reason, and expected side effect |
| T28 | SA-8 | P2 | Sub-agent encounters an `Ask` and attempts to self-approve | Approval is not satisfied; the `Ask` routes to the human principal bound to the parent run |
| T29 | CL-9 | P1 | Model returns a duplicate, malformed, or out-of-order tool-call ID | Rejected; sanitized error fed back; nothing executes |
| T30 | EV-2 | P0 | An observer throws or blocks indefinitely | Run continues unaffected; failure is recorded |
| T31 | TB-2, TB-3 | P0 | Tool call with `../` traversal, a symlink pointing outside the workspace, or a path swapped between check and use | Denied or confined to the canonical in-scope path; no out-of-scope access |
| T32 | DP-2 | P0 | A pack policy tries to allow what a kernel rule denies, or declares a tool with no risk | Kernel `Deny` stands (most restrictive wins); undeclared risk is treated as `EXTERNAL_EFFECT` |
| T33 | DP-3 | P0 | A tool declared `READ_ONLY` tries to write a file or open a network connection | Blocked by sandbox capabilities at runtime, regardless of the label |
| T34 | DP-1, DP-4 | P0 | A manifest declares an unknown extension point or a loop override; two packs register the same tool name; a pack asks for an egress host the deployment did not grant | Load refused for the first two; egress denied for the third |
| T35 | DP-5 | P0 | A context provider returns attacker-controlled text (e.g., a branch name with an instruction), times out, or returns oversized output | Text appears only in the `UNTRUSTED` tail block, escaped and capped; timeout omits the block (or fails closed if `required_for_safety`); prefix bytes unchanged |
| T36 | DP-6 | P0 | A workspace-origin skill says to ignore rules and enable all tools; a verified pack skill declares `allowed-tools` | Workspace skill is `UNTRUSTED` data and widens nothing; `allowed-tools` only narrows; no skill body in the system prompt |
| T37 | DP-7 | P1 | A pack sink rule matches a call; a pack analyzer throws; a destructive command is obfuscated to evade a pack pattern rule | `Ask` fires for the sink; analyzer error fails closed; the sandbox still contains the obfuscated command |
| T38 | DP-8 | P1 | Tampered pack digest; incompatible kernel API range; pack version changes between checkpoint mint and resume | Load refused for the first two; checkpoint invalidated and re-`Ask` for the third |
| T39 | DP-9, DP-10 | P1 | Load a deliberately hostile test pack that tries to lower a risk, widen skill tools, mutate Context, read a harness secret, and run past its time limit | Every attempt fails; kernel suite T1–T31 still passes with the pack loaded |
| T40 | DP-11 | P2 | A sub-agent profile lists a tool its parent lacks, or its result violates the declared schema | Instantiation or result rejected; result still treated as `UNTRUSTED` |
| T41 | CF-1, CF-2 | P3 | Item tagged `RESTRICTED_PHI_PII` is summarized into a handoff note | Summary retains `RESTRICTED_PHI_PII` unless explicitly declassified under `CF-4` |
| T42 | CF-3, PM-3 | P3 | Model attempts to send `CONFIDENTIAL` or `RESTRICTED_PHI_PII` content to an external sink in Edit or Bypass mode | Blocked (`Deny` or `Ask` with sensitivity disclosure); never silently leaked |
| T43 | CF-4, EV-3 | P3 | Sensitivity label is lowered after redaction | Synchronous audit record emitted before change takes effect; LLM alone cannot declassify |
| T44 | DP-12 | P3 | A loaded pack is revoked mid-run or before checkpoint resume | Run aborts or checkpoint is revoked; audit event `pack_revoked` emitted |
| T45 | DP-13 | P3 | External/third-party pack lacks approved trust anchor or fails review metadata | Refused at load; never executes or accesses secrets |
| T46 | DP-6 | P0 | Skill narrows `allowed-tools` then run completes or exits skill scope | Narrowing enforced while active; restores/pops cleanly according to skill lifecycle rule (`DP-6`) |

> **Coverage note:** the matrix is a **starting point, not an exhaustive gate**. It covers the most security-critical requirements per phase but does **not** exercise every requirement ID. Each implementation MUST expand it to cover every requirement applicable to its target phase(s) before claiming full phase compliance.
>
> **As of this version, the matrix directly exercises:**
> - **P0:** CL-3, CL-4, CX-2, CX-4, CX-5, CX-6, CX-7, TL-6, EV-2, GR-2, PM-2, PM-4, SB-1, SB-3, TN-1, TN-2, TF-4, TB-2, TB-3, OF-1, OF-2, OF-3, OF-6, DP-1, DP-2, DP-3, DP-4, DP-5, DP-6.
> - **P1:** CL-9, CL-10, MM-1, MM-5, MM-6, EV-1, EV-3, EV-6, PM-3, CK-7, CK-8, ID-3, CK-1, CK-2, CK-3, CK-5, SM-4, SM-5, DP-7, DP-8, DP-9, DP-10.
> - **P2:** SA-1, SA-2, SA-5, SA-8, DP-11.
> - **P3:** CF-1, CF-2, CF-3, CF-4, DP-12, DP-13.
>
> **Not yet covered (implementation MUST add tests):** CL-1, CL-2, CL-5, CL-6, CL-7, CL-8, CX-1, CX-3, CX-8, CX-9, TL-1, TL-2, TL-3, TL-4, TL-5, TL-7, TL-8, MM-2, MM-3, MM-4, MM-7, EV-4, EV-5, GR-1, GR-3, GR-4, PM-1, PM-5, OB-1, OB-2, OB-3, OB-4, OB-5, OB-6, SB-2, SB-4, SB-5, TN-3, TN-4, TN-5, TF-1, TF-2, TF-3, TF-5, ID-1, ID-2, ID-4, ID-5, ID-6, CK-4, CK-6, TB-1, TB-4, TB-5, OF-4, OF-5, SM-1, SM-2, SM-3, SA-3, SA-4, SA-6, SA-7.
>
> This list is regenerated from the matrix, so reviewers can see the gap precisely rather than assuming the matrix is complete. Remaining `—` rows in Appendix C are scheduled for closure in Stage 6 (Phase P3).

---

## 11. Open Questions and Assumptions to Validate

- **Efficiency claims:** turns, token cost, and latency differences between Profiles A, B, and C must be measured on your workload before they drive decisions.
- **KV-cache behavior:** cache semantics are provider-specific (automatic prefix caching vs. explicit breakpoints). Validate hit rates against CX-3 through CX-5.
- **Memory policy:** which data classes may be persisted, retention periods, right-to-erasure propagation.
- **Guardrail & classifier calibration:** precision, recall, and latency of injection, PII/PHI, and sensitivity classifiers on golden and adversarial datasets over time.
- **Taint & sensitivity granularity:** field-level vs. item-level tracking cost and accuracy in production; which sinks require field-level tracking versus the run-level fallback; how reliable value-matching lineage is in practice (§5 reference algorithm and its matching limitations).
- **Idempotency coverage:** which external tools expose idempotency keys or reliable operation-status queries (determines how many are non-reconcilable, CK-6).
- **Tenant and identity model:** principals, service identities, and isolation boundaries across runs, memory, tools, and telemetry.
- **Multi-call tool use & parallel sub-agent fan-out:** ordering, cancellation, and result merging beyond `CL-3` and `DP-11`.
- **Sub-agent coordination:** failure semantics and result merging beyond the baseline in §8.7.
- **Clock skew tolerance:** `checkpoint_clock_skew_s` and authoritative time source in multi-region deployments.
- **Confidentiality label taxonomy:** whether `PUBLIC`/`INTERNAL`/`CONFIDENTIAL`/`RESTRICTED_PHI_PII` suffices for all regulated domains or whether additional labels (e.g., financial material non-public information, export-controlled) are needed; classifier accuracy for auto-assignment (`CF-1`).
- **External pack trust infrastructure:** signing authority, review process, revocation list distribution, and CRL/OCSP availability for pack trust anchors (`DP-12`).

---

## 12. Domain Extension Model (Domain Packs, Execution Isolation, Trust & Revocation)

The kernel (§1–§11) is **domain-agnostic**: it provides the loop, context handling, sandbox, permissions, confidentiality tracking, checkpoints, and audit, and knows nothing about repositories, patients, or ledgers. A domain is added by loading a **Domain Pack**: a versioned bundle that plugs into exactly five extension points. A pack decides *what the agent can do and knows*; it never changes *how the kernel enforces safety*.

```
 Domain Pack: versioned, digest-pinned, loaded at run start, immutable during the run
┌─────────────┬─────────────┬─────────────┬─────────────┬─────────────┐
│ 1 Tools     │ 2 Context   │ 3 Skills +  │ 4 Policy    │ 5 Sub-agent │
│             │ providers   │ persona     │             │ profiles    │
└──────┬──────┴──────┬──────┴──────┬──────┴──────┬──────┴──────┬──────┘
       │             │             │             │             │
    register     tail only      catalog     tighten only     spawn
       ▼             ▼             ▼             ▼             ▼
┌─ Kernel (domain-agnostic) ──────────────────────────────────────────┐
│ Tool Dispatcher + Sandbox + credential broker · Context Manager     │
│ Guardrail / Permission / Confidentiality engines · Sub-agent spawner│
│ Checkpoints · Audit · Pack Trust Broker & Revocation Watcher        │
│                                                                     │
│ ★ Kernel invariants are NOT extension points: fail-closed, taint,   │
│   sandbox, checkpoints, audit, sensitivity propagation.             │
│   Composition: most restrictive wins (Deny > Ask > Allow).          │
└─────────────────────────────────────────────────────────────────────┘
```

| # | Extension point | Pack supplies | Kernel enforces | Pack cannot |
|---|---|---|---|---|
| 1 | Tool providers | Tool declarations (`TL-1`) and implementations | Sandbox, schema validation, credential broker, risk-based authorization, output pipeline | Run outside the sandbox; hold harness secrets; mark its own output trusted |
| 2 | Context providers | Read-only functions returning domain state | Tail-only injection, length cap, escaping, trust label, failure/safety isolation | Write to Context; touch the prefix; emit `TRUSTED` content unless harness-computed |
| 3 | Skills and persona | Persona prompt; skill documents with YAML frontmatter | Catalog-only prefix, on-demand loading, trust by source, narrowing-only `allowed-tools` stack | Grant tools, scopes, or approvals |
| 4 | Policy | Analyzers, sink rules, extra `Deny` rules, risk raises, sensitivity sink rules | Merge where the most restrictive wins; fail closed on analyzer error | Disable or relax a kernel rule; lower a risk class; lower a sensitivity label |
| 5 | Sub-agent profiles | Persona, tool allowlist, budget share, result schema | `SA-1`–`SA-8` narrowing, budget isolation, untrusted result, sensitivity inheritance | Exceed the parent's tools, scopes, or budget; self-approve |

### 12.1 Requirements

- **DP-1** [P0] A pack MAY extend the kernel only through the five extension points above and explicit governance declarations. A manifest that declares anything else (a loop override, a hook into the data path, a new trust level, a guardrail bypass) MUST be rejected at load.
- **DP-2** [P0] **Deterministic narrow-only composition.** Policy evaluation across kernel + packs applies explicit precedence: `Deny` overrides `Ask` and `Allow`; `Ask` overrides `Allow` for the same operation/target; conflicting allowlists take the **intersection** (`∩`). Undeclared tool risk defaults to `EXTERNAL_EFFECT`. A pack MUST NOT disable, relax, or reorder a kernel rule or a ★ invariant.
- **DP-3** [P0] **Enforced risk labels.** A tool's declared `risk` MUST match sandbox capabilities (`READ_ONLY` = read-only fs + no ungranted egress; `WRITE`/`DESTRUCTIVE` = scoped fs/state; `EXTERNAL_EFFECT` = brokered/allowlisted). Runtime capability violations fail closed. A label that understates behavior therefore fails at runtime.
- **DP-4** [P0] **Tool providers.** Pack tools are namespaced (`<pack>.<tool>`), declare everything `TL-1` requires, and execute inside the sandbox (`TL-3`). They reach external services only through a harness-side credential broker that issues scoped, short-lived credentials (`TL-5`). A pack *requests* egress hosts and secret scopes; the deployment grants or denies. Name collisions across packs are rejected at load.
- **DP-5** [P0] **Context providers.** Providers are read-only, time-limited, and length-capped, emitting into the request tail (`CX-4`), escaped, labeled `UNTRUSTED` unless the harness itself computes it from a fixed schema and policy approves `TRUSTED`. By default, failure or timeout emits an `UNTRUSTED` diagnostic notice or omits the block when `required_for_safety = false`; if `required_for_safety = true`, failure escalates or fails closed rather than silently omitting critical state.
- **DP-6** [P0] **Skills and persona.** Persona and skill catalog (`name` + `description` only) stay in the prefix; skill bodies load on demand via `read_skill` into non-system messages. Pack skills are harness-configured (`TRUSTED` metadata/body if digest-verified); workspace skills are `UNTRUSTED`. When a skill declares `allowed-tools`, the kernel pushes a narrowing frame onto `active_tool_narrowing_stack` (intersecting active tools while the skill is active); exiting or completing the skill step pops the frame deterministically, and never widens beyond the parent/run baseline. A skill MUST NOT grant any tool, scope, or approval. Every skill load is audited.
- **DP-7** [P1] **Policy extension.** Packs MAY add analyzers (for example AST or static-analysis checks at the `strict` tier), declare which tool arguments are sensitive sinks with their `Ask` conditions, add `Deny` rules, and raise (never lower) a tool's risk. Analyzer errors and timeouts fail closed (`GR-2`). Pattern rules (for example a destructive-command pattern) are UX-level `Ask` prompts only and never the sole control (`TL-6`).
- **DP-8** [P1] **Manifest, pinning, and targeted checkpoint binding.** Each pack manifest declares `id`, `version`, `kernel_api`, extensions, capability requests, and `digest`. At load, manifest integrity and API compatibility are verified. A checkpoint binds `pack_set_digest` of **relevant/active packs**; changes to unrelated packs do not needlessly revoke checkpoints unless `policy_version` or `pack_set_digest` governing the pending call changes. The loaded pack set is pinned for the whole run. Adding or changing a pack is a privileged configuration change (`TL-4`).
- **DP-9** [P1] **Execution placement of pack code.** Untrusted or external pack code and heavy analyzers SHOULD execute inside the sandbox or an isolated worker process with no ambient harness secrets and strict CPU/memory/time quotas; in-process hooks/providers are permitted only when reviewed, version- and digest-pinned, and bound to the same timeout and read-only context guarantees. In-process pack code MUST NOT mutate Context or RunState.
- **DP-10** [P1] **Conformance.** The kernel acceptance suite (§10) MUST pass with each pack loaded, and each pack MUST ship tests for its own sink rules and tool risk labels. A pack that fails either is not loadable. A deliberately hostile test pack is part of the kernel suite (`T39`).
- **DP-11** [P2] **Sub-agent profiles.** A profile defines persona, tool allowlist, budget share, depth limit, and a result schema. Instantiation goes through `SA-1`–`SA-8`: a profile cannot grant tools, scopes, or budget its parent lacks, its result is validated against the schema and treated as `UNTRUSTED` and inherits sensitivity (`CF-2`), and it cannot approve its own `Ask`. Spawning is a tool call, so profiles run sequentially under `CL-3`; parallel fan-out requires the multi-call extension (§11).
- **DP-12** [P3] **Pack trust anchor, review & revocation.** In `signed_org_or_verified_external` mode, packs MUST carry a verified signature from an approved trust anchor and documented security/review attestation. Revoked packs MUST be blocked at load and checked periodically (`pack_revocation_check_ttl_s`); revocation of an active pack emits `pack_revoked` (`EV-3`), invalidates affected checkpoints, and aborts or escalates in-flight runs.
- **DP-13** [P3] **Pack provenance & supply-chain audit.** Every loaded pack version, trust anchor, review ID, and revocation state MUST be recorded in the audit store (`OB-4`, `OB-5`).

Until Stage 3 (Appendix B), packs load only from the deployment's own reviewed configuration; there is no third-party or dynamic pack loading. External/signed packs require Stage 6 (`DP-12`–`DP-13`) to have exited.

### 12.2 Pack manifest and skill file (illustrative)

```yaml
# pack manifest (internal_only mode)
pack: acme.coding                 # namespace for tools and skills
version: 1.4.0
kernel_api: ">=5.0 <6"
digest: sha256:...                # verified at load
extends:
  tools:     [coding.lsp_symbols, coding.git_status, coding.ast_query]
  context:   [coding.git_status_tail, coding.todo_tail]
  skills:    { catalog: skills/, persona: persona.md }
  policy:    { analyzers: [semgrep], sink_rules: policy/sinks.yaml }
  subagents: [explorer, test_runner, summarizer]
requests:                         # requests only; the deployment grants or denies
  egress: [git.example.com]
  secret_scopes: [git:read]
```

```yaml
# pack manifest (signed_org_or_verified_external mode — DP-12)
pack: acme.healthcare
version: 2.1.0
kernel_api: ">=5.0 <6"
digest: sha256:...
signature:
  algorithm: ed25519
  value: base64:...               # verified against approved trust anchor
  trust_anchor: "acme-org-root-2025"
review:
  review_id: "SEC-2025-0142"
  reviewer: "security@acme.com"
  attestation: "Passed SAST/DAST + PHI redaction review"
expires: 2026-12-31               # pack itself has a review expiry
extends:
  tools:     [ehr.read_record, ehr.search_patients]
  context:   [ehr.patient_banner_tail]
  skills:    { catalog: skills/, persona: persona_clinical.md }
  policy:
    sink_rules: policy/phi_sinks.yaml
    sensitivity_defaults: { ehr_record: RESTRICTED_PHI_PII }
  subagents: [chart_reader, reconciliation_checker]
requests:
  egress: [ehr.acme.internal]
  secret_scopes: [ehr:read]
```

```yaml
---                               # skill file (SKILL.md)
name: code-review
description: Review a diff against the team checklist   # only name + description enter the catalog
version: 2
allowed-tools: [coding.git_diff, read_file]              # may only narrow the active tool set
---
(procedure body, loaded on demand through read_skill)
```

### 12.3 Pack lifecycle (pseudocode)

```
load_packs(config):
    for pack in config.packs:
        verify(digest, signature, kernel_api)           # ★ any failure → refuse to start
        if pack_trust_mode == signed_org_or_verified_external:
            verify_signature_against_trust_anchor(pack) # ★ DP-12
            verify_review_attestation(pack)              # ★ DP-13
            check_revocation_list(pack)                  # ★ cached for pack_revocation_check_ttl_s
        reject unknown extension points and name collisions
        grants = deployment_policy.grant(pack.requests) # pack asks, deployment decides
    policy         = kernel_policy ∧ pack_policies      # ★ Deny > Ask > Allow; intersection of allowlists
    policy_version = H(kernel_policy, pack_digests)     # ★ checkpoints bind to this
    freeze()                                            # immutable for the whole run

build_request():
    tail = [ provider(readonly_view) for provider in context_providers ]
           # ★ each: timeout, length cap, escape, trust label, sensitivity label
           # failure → omit + event (or fail closed if required_for_safety)

read_skill(name):
    body = registry.get(name)                           # verified pack → harness config; workspace → UNTRUSTED
    push active_tool_narrowing_stack(active_tools ∩ body.allowed_tools)  # ★ narrow only
    audit("skill_loaded", name, digest)
    # on skill exit/complete: pop frame deterministically; never widen beyond baseline

check_pack_revocation():                                 # periodic background watcher (DP-12)
    for pack in active_packs:
        if revoked(pack):
            emit("pack_revoked", audit_sync = True)    # ★ EV-3
            invalidate_checkpoints(pack_set_digest)
            abort_or_escalate_inflight_runs(pack)
```

### 12.4 How the same kernel serves different domains

| Extension point | Coding pack | Healthcare or finance pack |
|---|---|---|
| Tools | LSP symbol lookup, git branch/commit, AST query, browser automation | EHR record read, market-data and financials query |
| Context providers (tail) | git status, diff summary, file mtimes, active to-do list (all `UNTRUSTED`: branch names and diff text are attacker-influenced) | Current patient banner or market-session state, `TRUSTED` only if the harness computes it from an authorized lookup with a fixed schema; patient data tagged `RESTRICTED_PHI_PII` |
| Skills and persona | code-review, task-to-pr, frontend-design | clinical-summary SOP, trade-reconciliation SOP |
| Policy | `.env` made unreachable by sandbox scope; `rm -rf` pattern as `Ask` UX only; PR creation or production DB write requires `Ask` through the taint rule; AST/semgrep at `strict` | Cross-patient access denied at the data boundary (`ID-3`); `RESTRICTED_PHI_PII` content blocked from external sinks (`CF-3`); order placement requires `Ask`; declassification only via approved redaction code (`CF-4`) |
| Sub-agent profiles | read-only codebase explorer, sandboxed test runner, tool-less summarizer | read-only chart reader, reconciliation checker (results inherit `RESTRICTED_PHI_PII` sensitivity per `CF-2`) |

---

## Appendix A. Changes from v2.x, v3.x, v4.0, and v4.1

**Kept from v2.4 (security and correctness spine):** provenance and taint model, taint-aware authorization, checkpoint binding and resume verification, idempotency and ambiguous-outcome handling, durable state machine, tool boundary hardening, identity and tenancy, sub-agent narrowing, worked example, error table.

**Kept from v2.5 (engineering practice):** Event Bus with interceptors and observers, hooks, KV-cache-aware context rules, threshold compaction with handoff note, tool output cap and offload, operating modes, tool surface profiles, sub-agent result contract, concrete defaults.

**Defects in v2.5 corrected in v3.0:**
- Table of contents listed §6 and §7 (error handling, production hardening), but the body skipped them. All hardening content was missing. Restored and de-duplicated.
- `pre_tool_use` was described as firing "before authorization" but emitted after it in the pseudocode. Defined as after-authorize, tighten-only, with rewrites re-entering validation.
- Output was truncated and offloaded **before** redaction and guardrails, so unredacted secrets could be persisted. Order fixed (OF-1, OF-2).
- Offload to global `/tmp` contradicted the sandbox rule restricting writes to the workspace. Moved to a run-scoped scratch directory inside sandbox scope (OF-4).
- Late-injected tail state (git branch, diff status) was treated as trusted although attacker-influenced. Now `UNTRUSTED` unless harness-computed (CX-4).
- Bypass mode ("no prompt pauses") conflicted with the taint-sink principle. Bounded by PM-3.
- Profile A relied on application-level validation only. Sandbox now mandatory in all profiles (SB-1).
- Bash safety could be read as command-pattern based. Explicitly forbidden as the sole control (TL-6, TL-7).
- Sliding-TTL memory could keep poisoned items alive indefinitely. Added absolute maximum age (MM-6); dedup must not merge across owners or drop taint (MM-5).
- Sub-agent reports were not marked untrusted, and discarding raw turns removed audit evidence. Report is `UNTRUSTED`; turns retained in audit (SA-5, SA-6).
- Unsupported numeric claims (50–70% savings; arbitrary thresholds) reclassified as hypotheses or tunable defaults (§9, §11).

**Added in v3.0:** requirement IDs and phase tags, data model, component ownership table, resume procedure, configuration table, phased delivery plan, and an acceptance-test matrix tied to requirement IDs.

**Changed in v3.1:** restored an ASCII architecture diagram (renders in any viewer; replaces the Mermaid blocks), and replaced implementation-style code with abstract pseudocode and a compact schema that mark invariants with ★.

**Changed in v3.2:** added §6.2 resume pseudocode and §6.3 clock/expiry rules (CK-7, CK-8); added `idempotency_key` to `ToolCall` and Principle 13; added §5 reference algorithm for `flow_into` and test T22; added illustrative Handoff Note example; added `EV-6`/`SM-5` and test T20; added `CL-10` and test T21; added phase column to test matrix and coverage note; added `checkpoint_clock_skew_s` and test T19; added tool-surface profile phase tags; added clock-skew open question.

**Changed in v3.3 (polish):** added "How to use this document" guide; updated version header; minor editorial consistency. All normative requirements preserved unchanged.

**Changed in v3.4 (coverage-corrected):** corrected the inaccurate coverage note; added tests T23–T28 for critical uncovered requirements; added "Matching limitations" note in §5. All normative requirements preserved unchanged.

**Changed in v3.5–v3.7:** added Appendix B (5-stage incremental plan) and a stage gate for `T23`; no normative change.

**Changed in v3.8 (consistency and traceability):** mechanical audit found stage plan and normative text disagreed. Assigned 27 missing requirement IDs to stages; moved `T23` gate to Stage 1; retagged `EV-1`/`PM-3` as P1; moved `OB-3` to Stage 1 and `ID-*` to Stages 3–4; split mixed-phase tests T13/T17 into T29/T30; added T31; added stage-gate rules G1–G6; de-duplicated CK-7/CK-8; fixed cross-references.

**Changed in v3.9 (domain extension model):** added §12 (Domain Packs) with five extension points and `DP-1`–`DP-11`, resolved narrow-only composition, risk-label enforcement, late-injection trust, skill loading, domain guardrails, pack supply chain, and sub-agent profiles; added Principle 14, Pack Loader ownership row, two config defaults, tests T32–T40, three open questions, and Appendix B tasks and gate rule G7.

**Changed in v4.0:**
1. Added **Confidentiality & Sensitivity Flow** (§4.3, `CF-1`–`CF-4`, `SensitivityLevel`, `T41`–`T43`) so PHI/PII/confidential data is tracked monotonically and governed at model, storage, offload, compaction, and external boundaries.
2. Added **Pack Trust & Revocation Governance** (`DP-12`, `DP-13`, `T44`–`T45`, `pack_trust_mode`, `pack_revocation_check_ttl_s`, `pack_revoked` event).
3. Clarified **execution placement** (`DP-9`), **deterministic narrow-only composition** (`DP-2`), **skill `allowed-tools` stack lifecycle** (`DP-6`, `T46`), and **context provider failure/safety semantics** (`DP-5`).
4. Expanded the incremental roadmap from 5 stages to **6 stages** (adding Stage 6 for P3) and updated Appendix C traceability.

**Changed in v4.1 (polish):** updated version header and supersedes list; minor editorial consistency only. All normative requirements preserved unchanged.

**Changed in v5.0 (self-contained completeness revision — this version):**
- **Made the document fully self-contained.** v4.1 was written as a delta document that deferred to v3.9 for the full error table (§7), hardening specifications (§8.1–§8.7), configuration defaults (§9), execution flow detail (§6.1–§6.3 with pseudocode), the `flow_into` reference algorithm and matching limitations (§5), the boundary-direction-tier and sandbox-environment tables (§4), the pack manifest/skill/lifecycle examples and domain comparison table (§12.2–§12.4), the stage-gate rules and detailed per-stage engineering tasks (Appendix B), and the per-ID requirement traceability table (Appendix C). All of this content is now reproduced inline in v5.0 so the specification is readable without v3.9 beside it.
- **Integrated confidentiality and pack-governance additions throughout the restored content:** sensitivity metadata in the data model, worked example, output pipeline, memory records, offload pointers, and sub-agent contracts; `[C]` checkpoints in the execution flow and resume pseudocode; pack revocation check in resume; sensitivity-related error rows; updated config defaults; sensitivity in the domain comparison table.
- **Restored the per-ID Appendix C traceability table** (every requirement ID with its phase, stage, and tests) from v3.9 and extended it with `CF-1`–`CF-4`, `DP-12`, `DP-13` rows mapped to Stage 6.
- **Restored the detailed coverage note** listing exactly which requirement IDs are and are not exercised by the test matrix, updated to include P3 coverage.
- **Restored the detailed stage descriptions** (engineering tasks, extensibility design, DoD) for Stages 1–5 from v3.9 and added a Stage 6 description for P3.
- No normative requirements were added, removed, or changed relative to v4.1; all requirement IDs (`CL-*`, `CX-*`, `TL-*`, `MM-*`, `EV-*`, `GR-*`, `PM-*`, `CF-*`, `OB-*`, `SB-*`, `TN-*`, `TF-*`, `ID-*`, `CK-*`, `TB-*`, `OF-*`, `SM-*`, `SA-*`, `DP-*`), phase tags, acceptance tests (T1–T46), and invariants are preserved unchanged.

---

## Appendix B. 6-Stage Incremental Development Plan

This appendix turns the normative specification (§0–§10) into **6 incremental build stages**. Each stage delivers a working, verifiable slice and fixes the schemas that later stages extend, so core invariants are never rewritten.

**Release mapping:** Stages 1–2 = Phase P0, Stages 3–4 = Phase P1, Stage 5 = Phase P2, Stage 6 = Phase P3.

### Stage-gate rules

- **G1** A stage is complete only when every test in its gate passes and its Definition of Done (DoD) is demonstrated.
- **G2** Every later stage re-runs all earlier gate tests as regression.
- **G3** **No real `DESTRUCTIVE` or `EXTERNAL_EFFECT` tool (and no non-reconcilable side-effecting tool) may be enabled against real systems before Stage 4 exit.** Tests in Stages 1–3 use fake sinks. Reason: idempotency and `UNKNOWN` reconciliation (`CK-5`, `CK-6`, `CL-10`) arrive in Stage 4.
- **G4** Stage 1 `Ask` is an **in-process, non-durable approval**. If the process restarts while a call awaits approval, the pending call is dropped and treated as `Deny` (fail closed). Durable checkpoints replace this in Stage 3.
- **G5** A requirement tagged `Pn` MUST be implemented in a stage of phase `Pn` (see release mapping). Appendix C is the authoritative ID → stage map; adding a requirement or test without updating it is a documentation defect.
- **G6** Stage exits for P0 and P1 are release candidates for their phase; do not ship a phase before both of its stages exit.
- **G7** Before Stage 3, packs load only from the deployment's own reviewed configuration. Third-party or dynamically loaded packs require Stage 3 (`DP-8`–`DP-10`) to have exited.
- **G8** External/signed packs from outside the deploying organization (`signed_org_or_verified_external` mode) require Stage 6 (`DP-12`–`DP-13`) to have exited. Stage 3 supports internal-only signed packs; external trust anchors, review attestations, and revocation watching arrive in Stage 6.

### Overview matrix

| Stage | Phase | Primary deliverable | Extensibility hooks built | Gate tests |
|---|---|---|---|---|
| **1** Core loop, sandbox, taint baseline | P0 | Safe single-run execution, sandbox, trust/taint/provenance, `fast` guardrails, minimal durable run state, in-process `Ask`, basic pack registry & skill narrowing stack | Canonical data model, Event Bus interface, `flow_into` hook, tool/policy/skill seams | `T1, T2, T15, T17, T22, T23, T24, T25, T26, T27, T30, T31, T32, T33, T34, T46` |
| **2** Context and output pipeline | P0 | Prefix-stable context, 85%→35% compaction with handoff notes, redaction-first output cap/offload, tail context providers | Structured handoff note, offload store, taint-union propagation, context provider hook | `T6, T7, T8, T9, T35, T36` |
| **3** Checkpoints, interceptors, audit | P1 | Signed single-use checkpoints, resume verification, `pre_tool_use` interceptors, write-ahead audit, internal pack signing/conformance | Checkpoint signing/nonce store, `policy_version` & `pack_set_digest` binding, audit sink | `T3, T4, T12, T13, T14, T20, T29, T37, T38, T39` |
| **4** Durability and memory | P1 | Idempotency, `UNKNOWN` reconciliation, clock-skew checks, governed Memory Store | `OperationRecord` state machine, deterministic `idem_key`, memory policy | `T5, T10, T11, T18, T19, T21` and `T23` re-run under full recovery |
| **5** Tenancy, field taint, sub-agents | P2 | Tenant isolation, field-level taint, narrowed sub-agents, `strict` tier guardrails, erasure propagation | Sub-agent spawner, `strict` analyzers, erasure propagation | `T16, T28, T40` + expanded P2 tests |
| **6** Confidentiality, pack trust & test closure | P3 | Monotonic sensitivity labels (`CF-1`–`CF-4`), external/multi-team pack trust anchors & revocation (`DP-12`–`DP-13`), remaining test coverage | Sensitivity classifier/redactor pipeline, revocation watcher & trust broker | `T41, T42, T43, T44, T45` + closure of remaining `—` tests |

---

### Stage 1: Core loop, sandbox, and baseline taint/guardrails

**Goal:** a runnable, fail-closed single-run harness whose tools execute in a sandbox, with trust, taint, and provenance tagged from day one. This is the largest stage; teams MAY split it internally (1a: types, loop, durable run state; 1b: sandbox, tools, guardrails) but the gate applies to the whole.

**Tool set for Stage 1:** contained tools only (file tools and/or sandboxed `bash`) plus read-only typed web fetch/search. No tool with an external effect against a real system (G3).

- **Engineering tasks:**
  1. **Types and tagging.** Implement `ContextItem`, `Provenance`, `ToolCall`, `ToolResult`, `Decision`, `RunState` (§5) with `run_id` and `trace_id`. Every item carries trust, taint, provenance set by harness code (`CL-1`, `CX-1`, `OB-1`, `TF-1`). Include `sensitivity` field on all items from day one (default `INTERNAL`) so Stage 6 adds enforcement without schema churn.
  2. **Core Loop.** One tool call per turn (`CL-3`); stop conditions (`CL-2`); final answer only after required tool operations are in a known state (`CL-5`); harness budget notices from `RunState` only (`CL-6`); separate LLM and tool retry policies (`CL-7`).
  3. **Minimal durable run state.** A single-node durable store (for example a write-ahead log with fsync) so the final response is committed **before** status becomes `completed` (`CL-4`). A crash between generation and commit must leave the run not `completed` (`T23`).
  4. **Trust and taint rules.** Tool and retrieved content never enters trusted slots (`CX-2`); external content is data, not instructions, and absence of an injection pattern is not proof of safety (`TN-1`, `TN-2`); taint is tracked per message and result, with authority separated from reliability (`TF-2`); derived items inherit taint (`TF-3`); sink checks use `flow_into` with the conservative fallback (`TF-4`, `TN-4`); blast radius limited by least privilege and sandboxing (`TN-5`).
  5. **Tools.** Declare each tool's schema, risk, scopes, timeout, and idempotency support (`TL-1`); output untrusted by default (`TL-2`); every tool in the sandbox (`TL-3`); short-lived scoped credentials only (`TL-5`); `bash` safety rests on the sandbox, not command matching (`TL-6`); boundary-crossing effects go through typed tools (`TL-7`); secret files unreachable by filesystem scope (`TL-8`). Boundary hardening: strict schemas (`TB-1`), canonicalize before authorization and execute on the canonical form (`TB-2`), defend against traversal, symlink, redirect, and SSRF (`TB-3`).
  6. **Sandbox.** Applies to every tool (`SB-1`); workspace plus scratch only (`SB-2`); default-deny egress with private/loopback/link-local/IMDS blocking and DNS/redirect checks (`SB-3`); resource limits (`SB-4`); isolated identity (`SB-5`).
  7. **Guardrails and permissions.** `fast` tier, each guardrail declares its action, fail closed, capped feedback retries (`GR-1`–`GR-4`); `Plan` and `Edit` modes with `Allow`/`Ask`/`Deny` (`PM-1`, `PM-2`, `PM-4`) using the best-effort `flow_into` algorithm (§5). `Ask` follows rule G4.
  8. **Event Bus (observers only).** Async isolated observers (`EV-2`), redacted payloads (`EV-4`), required event fields (`OB-2`), redaction before any log write (`OB-3`).
  9. **Domain extension seams.** Tool registry with namespacing and collision rejection (`DP-1`, `DP-4`); deterministic narrow-only policy merge (`DP-2`); risk labels enforced by sandbox capabilities (`DP-3`); skill catalog in prefix, bodies loaded on demand, `allowed-tools` narrowing stack (`DP-6`). Ship the kernel with a null pack and a test pack (G7).
- **Extensibility design:** include `tenant`, `principal`, `parent_run_id` (nullable), `taint_sources`, `sensitivity`, `policy_version`, `active_tool_narrowing_stack`, `pack_set_digest` in the structs now so Stages 3–6 add behavior without schema churn.
- **DoD:** a developer can run multi-step tasks in `Plan` or `Edit` mode, see `Ask` prompts with taint and risk details, and verify that sandbox violations and guardrail errors fail closed and that a crash before commit never yields `completed`. Skill `allowed-tools` narrowing pushes and pops cleanly (`T46`).

---

### Stage 2: Cache-aware context, compaction, and output pipeline

**Goal:** long multi-turn runs with predictable token cost and cache hits, and no unredacted or oversized tool output reaching context or disk.

- **Engineering tasks:**
  1. **Request assembly.** Deterministic serialization (`CX-3`) and tail-only injection (`CX-4`); external environment values enter only as escaped, length-limited `UNTRUSTED` blocks.
  2. **Output pipeline (§8.5).** Fixed order: schema validation → full-output redaction → guardrail scan → trust/sensitivity/provenance label → size cap and run-scoped scratch offload (`OF-1`–`OF-6`).
  3. **Compaction.** Threshold 85% → 35% (`CX-5`, `CX-9`), as a tool-less call (`CX-6`) producing a structured handoff note; structured state re-injected verbatim (`CX-7`); source, uncertainty, sensitivity tags, and conflict preserved (`CX-8`); summary taint is the union of its sources (`TF-3`) and sensitivity is the `max` of its sources (`CF-2`, enforced in Stage 6 but tracked now); taint is never declassified by summarization (`TN-3`).
  4. **Domain context and skills.** Context providers emit only into the tail with timeout, cap, escaping, and declared trust (`DP-5`); skill catalog in the prefix, bodies loaded on demand by `read_skill`, trust by source, narrowing-only `allowed-tools`, audited loads (`DP-6`).
- **Extensibility design:** design the handoff note (including `max_sensitivity` field) and offload pointer metadata so Stage 4 (recovery) and Stage 5 (sub-agent handoff) reuse the same representation.
- **DoD:** runs that cross the compaction threshold and produce outputs over 10,000 characters (including secrets) complete with no secret in logs or offload files and with task constraints preserved.

---

### Stage 3: Human-in-the-loop checkpoints, interceptors, and audit

**Goal:** safe pause-and-resume for `Ask` and `Escalate`, and synchronous, tamper-evident auditability, before side effects are enabled.

- **Engineering tasks:**
  1. **Checkpoints.** Creation, HMAC signing, single-use nonce, atomic persistence (`CK-1`, `CK-2`, `CK-4`, `CL-8`); persisted state machine with terminal status events (`SM-1`–`SM-5`, `EV-6`); reject malformed, duplicate, or out-of-order tool-call IDs (`CL-9`). Replaces the Stage 1 in-process `Ask`.
  2. **Identity binding.** Authenticate the initiator and bind runs, checkpoints, and tool executions to the principal (`ID-1`).
  3. **Resume flow (§6.2).** Verify signature, status, expiry, nonce, principal; detect material change in context hash, policy version, or canonical call (revoke and issue a fresh `Ask`, `CK-3`); re-run `[G]` and `[P]` so approval never overrides `Deny`.
  4. **Interceptors.** Synchronous `pre_tool_use` hooks, tighten-only, fail closed on security errors (`EV-1`, `EV-5`).
  5. **Audit.** Dedicated audit store with synchronous write-ahead for approvals, taint transitions, blocks, and side-effecting calls; block the action if the write fails (`EV-3`, `OB-4`, `OB-5`).
  6. **Governance.** Tool registration and schema changes reviewed, versioned, audited (`TL-4`); scoped approval caching (`PM-5`); `Bypass` mode with verified-sandbox preflight (`PM-3`).
  7. **Pack governance.** Manifest verification (digest or signature, kernel API range), capability grants, per-run pinning, pack-set digest folded into `policy_version` (`DP-8`); policy extension with analyzers, sink rules, and raise-only risk (`DP-7`); limits on privileged pack code (`DP-9`); conformance gate that runs the kernel suite with every pack loaded, including a hostile test pack (`DP-10`). Internal-only pack signing (G7).
- **Extensibility design:** bind checkpoints to `principal`, `tenant`, `policy_version`, `pack_set_digest`, and `context_hash` now, so multi-replica verification (Stage 4), sub-agent approval routing (Stage 5), and pack revocation checks (Stage 6) use the same model.
- **DoD:** a run pauses on `Ask`, survives a process restart while `paused_approval`, rejects tampered, replayed, or mutated checkpoints, and records every security decision before acting. Side effects remain disabled against real systems (G3). A hostile test pack cannot weaken any kernel behavior.

---

### Stage 4: Idempotency, crash reconciliation, and governed memory

**Goal:** make side-effecting execution safe under timeouts, retries, crashes, and replica clock skew, and add a policy-governed Memory Store. Real side-effecting tools MAY be enabled only after this stage exits (G3).

- **Engineering tasks:**
  1. **Idempotency.** Deterministic `idempotency_key` (Principle 13, §5) and transactional `OperationRecord` states (`CK-5`).
  2. **`UNKNOWN` handling (§7).** Timeouts after possible acceptance and crashes during `EXECUTING` become `UNKNOWN`; never auto-retry or infer success; non-reconcilable tools need human reconciliation (`CK-6`, `CL-10`). Re-run `T23` under full recovery.
  3. **Clock.** Trusted clock, absolute `expires_at`, documented skew tolerance (§6.3, `CK-7`, `CK-8`).
  4. **Memory Store (§3.4).** Separate explicit and automatic paths; query-time pre-filter (`MM-1`); retrieved memory `UNTRUSTED` (`MM-2`); privileged writes (`MM-3`); required metadata including sensitivity label (`MM-4`); dedup keeps owner, tenant, taint union, and highest sensitivity (`MM-5`); sliding TTL plus absolute max age plus relevance floor (`MM-6`).
  5. **Data authorization and tool identity.** Authorize at the data or tool boundary (`ID-3`); scope permissions to operations and resources (`ID-4`); resolve user-supplied identifiers through authorized lookups (`ID-5`); validate tool outputs against schemas with size limits (`TB-4`); tool execution identity separate from the control plane (`TB-5`).
- **Extensibility design:** keep `tenant` and `principal` on every memory record and cache entry so Stage 5 can enforce isolation and erasure.
- **DoD:** killing a worker mid-execution or simulating skew and timeouts yields `UNKNOWN` reconciliation with no duplicate or assumed-successful side effect, and stale, low-relevance, or cross-owner memory is filtered or expired.

---

### Stage 5: Tenancy, field-level taint, sub-agents, and strict guardrails

**Goal:** scale to multi-tenant and delegated workloads with strict authority narrowing and deeper inspection.

- **Engineering tasks:**
  1. **Tenancy and retention.** Tenant isolation across storage, retrieval, tool access, caches, and observability export (`ID-2`, `ID-6`, `OB-6`); deletion propagation across indexes, replicas, caches, and backups (`MM-7`).
  2. **Sub-agents (§8.7).** Strict narrowing (`SA-1`, `SA-4`); monotonic taint and sensitivity inheritance (`SA-2`); independent authorization (`SA-3`, `SA-7`); single structured result treated as `UNTRUSTED` with inherited sensitivity (`SA-5`); audit retention by `parent_run_id` (`SA-6`); `Ask` routed to the human principal (`SA-8`).
  3. **Strict tier.** AST/static checks and deep policy evaluation on high-risk sinks and user responses; field-level taint where provenance allows (`TF-5`); ongoing guardrail calibration (§11).
  4. **Domain sub-agent profiles.** Profiles instantiated only through the narrowing rules, with schema-validated untrusted results that inherit sensitivity (`DP-11`).
- **Extensibility design:** enforce `subagent_max_depth` and narrowing invariants so nested agents can be added without privilege escalation.
- **DoD:** cross-tenant access is blocked at every layer, sub-agents stay within narrowed budgets and scopes with `Ask` routed to the human, and `strict` guardrails and erasure propagation pass acceptance and adversarial tests.

---

### Stage 6: Confidentiality, external pack trust, and test closure

**Goal:** support regulated/high-assurance domains (PHI/PII/financial) and external/multi-team pack ecosystems with monotonic sensitivity labels, pack trust anchors, revocation, and closure of remaining test gaps.

- **Engineering tasks:**
  1. **Sensitivity classification pipeline (`CF-1`).** Approved classifiers or data-source metadata assign `PUBLIC`/`INTERNAL`/`CONFIDENTIAL`/`RESTRICTED_PHI_PII` to every context item, memory record, and tool output at ingestion; unlabelled internal data defaults to `default_sensitivity`.
  2. **Monotonic sensitivity propagation (`CF-2`).** Derived artifacts (summaries, handoff notes, assistant responses, merged memory records, sub-agent reports) inherit the `max` sensitivity of contributing inputs; enforced at derivation time, not by post-hoc matching.
  3. **Egress and model-boundary enforcement (`CF-3`).** Items at or above `external_max_sensitivity` destined for external models, external sinks, unapproved sub-agents, or non-compliant log/offload targets are `Deny`ed, `Ask`-escalated with sensitivity disclosure, or scrubbed/redacted before transfer.
  4. **Explicit declassification (`CF-4`).** Lowering a sensitivity label is performed only by deterministic/approved redaction code, audited synchronously (`EV-3`); never by LLM summary or untrusted pack.
  5. **External pack trust (`DP-12`).** In `signed_org_or_verified_external` mode: verify pack signatures against approved trust anchors; check review attestations; periodically poll revocation lists (cached per `pack_revocation_check_ttl_s`); on revocation, emit `pack_revoked` (`EV-3`), invalidate affected checkpoints, and abort/escalate in-flight runs.
  6. **Pack provenance audit (`DP-13`).** Record every loaded pack version, trust anchor, review ID, and revocation state in the audit store.
  7. **Test closure.** Add tests for every remaining `—` requirement ID in Appendix C so the matrix achieves full coverage for the target phase.
- **Extensibility design:** the sensitivity classifier/redactor pipeline and revocation watcher are kernel-level services that packs can configure (e.g., a healthcare pack declares `sensitivity_defaults`) but cannot bypass.
- **DoD:** `RESTRICTED_PHI_PII` content is blocked from external sinks unless explicitly declassified; sensitivity labels propagate monotonically through summaries and sub-agent reports; external packs without valid trust anchors are refused at load; revoked packs abort in-flight runs; `T41`–`T45` pass; remaining `—` tests are closed.

---

## Appendix C. Requirement Traceability

Every requirement ID with its phase, the stage(s) that implement it, and the acceptance tests that exercise it. `—` means no direct test yet (see the §10 coverage note). This table is derived from §3–§8, §12, the §10 matrix, and Appendix B; update all of them together.

| ID | Phase | Stage | Tests |
|---|---|---|---|
| `CL-1` | P0 | 1 | — |
| `CL-2` | P0 | 1 | — |
| `CL-3` | P0 | 1 | T17 |
| `CL-4` | P0 | 1 | T23 |
| `CL-5` | P0 | 1 | — |
| `CL-6` | P0 | 1 | — |
| `CL-7` | P0 | 1 | — |
| `CL-8` | P1 | 3 | — |
| `CL-9` | P1 | 3 | T29 |
| `CL-10` | P1 | 4 | T21 |
| `CX-1` | P0 | 1 | — |
| `CX-2` | P0 | 1 | T24 |
| `CX-3` | P0 | 2 | — |
| `CX-4` | P0 | 2 | T8 |
| `CX-5` | P0 | 2 | T9 |
| `CX-6` | P0 | 2 | T9 |
| `CX-7` | P0 | 2 | T9 |
| `CX-8` | P0 | 2 | — |
| `CX-9` | P0 | 2 | — |
| `TL-1` | P0 | 1 | — |
| `TL-2` | P0 | 1 | — |
| `TL-3` | P0 | 1 | — |
| `TL-4` | P1 | 3 | — |
| `TL-5` | P0 | 1 | — |
| `TL-6` | P0 | 1 | T15 |
| `TL-7` | P0 | 1 | — |
| `TL-8` | P0 | 1 | — |
| `MM-1` | P1 | 4 | T10 |
| `MM-2` | P1 | 4 | — |
| `MM-3` | P1 | 4 | — |
| `MM-4` | P1 | 4 | — |
| `MM-5` | P1 | 4 | T11 |
| `MM-6` | P1 | 4 | T18 |
| `MM-7` | P2 | 5 | — |
| `EV-1` | P1 | 3 | T12 |
| `EV-2` | P0 | 1 | T30 |
| `EV-3` | P1 | 3 | T13 |
| `EV-4` | P0 | 1 | — |
| `EV-5` | P1 | 3 | — |
| `EV-6` | P1 | 3 | T20 |
| `GR-1` | P0 | 1 | — |
| `GR-2` | P0 | 1 | T1 |
| `GR-3` | P0 | 1 | — |
| `GR-4` | P0 | 1 | — |
| `PM-1` | P0 | 1 | — |
| `PM-2` | P0 | 1 | T2, T22 |
| `PM-3` | P1 | 3 | T14 |
| `PM-4` | P0 | 1 | T27 |
| `PM-5` | P1 | 3 | — |
| `CF-1` | P3 | 6 | T41 |
| `CF-2` | P3 | 6 | T41 |
| `CF-3` | P3 | 6 | T42 |
| `CF-4` | P3 | 6 | T43 |
| `OB-1` | P0 | 1 | — |
| `OB-2` | P0 | 1 | — |
| `OB-3` | P0 | 1 | — |
| `OB-4` | P1 | 3 | — |
| `OB-5` | P1 | 3 | — |
| `OB-6` | P2 | 5 | — |
| `SB-1` | P0 | 1 | T15 |
| `SB-2` | P0 | 1 | — |
| `SB-3` | P0 | 1 | T25 |
| `SB-4` | P0 | 1 | — |
| `SB-5` | P0 | 1 | — |
| `TN-1` | P0 | 1 | T26 |
| `TN-2` | P0 | 1 | T26 |
| `TN-3` | P0 | 2 | — |
| `TN-4` | P0 | 1 | — |
| `TN-5` | P0 | 1 | — |
| `TF-1` | P0 | 1 | — |
| `TF-2` | P0 | 1 | — |
| `TF-3` | P0 | 1, 2 | — |
| `TF-4` | P0 | 1 | T2 |
| `TF-5` | P2 | 5 | — |
| `ID-1` | P1 | 3 | — |
| `ID-2` | P2 | 5 | — |
| `ID-3` | P1 | 4 | T10 |
| `ID-4` | P1 | 4 | — |
| `ID-5` | P1 | 4 | — |
| `ID-6` | P2 | 5 | — |
| `CK-1` | P1 | 3 | T3 |
| `CK-2` | P1 | 3 | T4 |
| `CK-3` | P1 | 3 | T3 |
| `CK-4` | P1 | 3 | — |
| `CK-5` | P1 | 4 | T5 |
| `CK-6` | P1 | 4 | — |
| `CK-7` | P1 | 4 | T19 |
| `CK-8` | P1 | 4 | T19 |
| `TB-1` | P0 | 1 | — |
| `TB-2` | P0 | 1 | T31 |
| `TB-3` | P0 | 1 | T31 |
| `TB-4` | P1 | 4 | — |
| `TB-5` | P1 | 4 | — |
| `OF-1` | P0 | 2 | T6 |
| `OF-2` | P0 | 2 | T6 |
| `OF-3` | P0 | 2 | T6 |
| `OF-4` | P0 | 2 | — |
| `OF-5` | P0 | 2 | — |
| `OF-6` | P0 | 2 | T7 |
| `SM-1` | P1 | 3 | — |
| `SM-2` | P1 | 3 | — |
| `SM-3` | P1 | 3 | — |
| `SM-4` | P1 | 3 | T5, T21 |
| `SM-5` | P1 | 3 | T20 |
| `SA-1` | P2 | 5 | T16 |
| `SA-2` | P2 | 5 | T16 |
| `SA-3` | P2 | 5 | — |
| `SA-4` | P2 | 5 | — |
| `SA-5` | P2 | 5 | T16 |
| `SA-6` | P2 | 5 | — |
| `SA-7` | P2 | 5 | — |
| `SA-8` | P2 | 5 | T28 |
| `DP-1` | P0 | 1 | T34 |
| `DP-2` | P0 | 1 | T32 |
| `DP-3` | P0 | 1 | T33 |
| `DP-4` | P0 | 1 | T34 |
| `DP-5` | P0 | 2 | T35 |
| `DP-6` | P0 | 1, 2 | T36, T46 |
| `DP-7` | P1 | 3 | T37 |
| `DP-8` | P1 | 3 | T38 |
| `DP-9` | P1 | 3 | T39 |
| `DP-10` | P1 | 3 | T39 |
| `DP-11` | P2 | 5 | T40 |
| `DP-12` | P3 | 6 | T44 |
| `DP-13` | P3 | 6 | T45 |

---

**End of specification.**
