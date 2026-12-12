# Human Review — Moca #79, #80, #81 (compaction, memory relevance, re-validation)

## Status

**All three issues implemented, tested, and verified.** G3 (`write_file`)
implemented, tested, and verified separately.
Full suite: **399 tests / 1208 assertions / 0 failures / 0 errors.**
clj-kondo: 0 errors on all changed files.

## Files changed (8, uncommitted)

| File | Change |
|---|---|
| `src/moca/config.clj` | Added `cfg/window-chars` (12000) for compaction; `cfg/memory-similarity-threshold` (0.85) for computed dedup |
| `src/moca/core_loop.clj` | Compaction triggered before `build-request`; re-validation checked before `build-request`; `:memory-store` seam added |
| `src/moca/loop.clj` | Added `:moca.loop/ABORTED` to result indicators |
| `src/moca/memory.clj` | Default relevance scorer (token-overlap Jaccard); `merge-target` uses similarity scoring when no `:dedup-key`; `relevant?` fails closed on scorer error |
| `src/moca/context_manager.clj` | `serialize-tail-state` renders `:revalidation-notices` as UNTRUSTED tail entries |
| `test/moca/core_loop_test.clj` | 8 new tests (5 compaction #81, 3 re-validation #80) |
| `test/moca/context_manager_test.clj` | 1 new test (re-validation notice serialization #80) |
| `test/moca/memory_test.clj` | 5 new tests (#79 computed dedup identity and scoring) |

## What needs your review

### #81 — Compaction wiring

**1. Where the trigger fires (run loop vs Context Manager)**

The trigger lives in `moca.core-loop/process-turn`, not in
`moca.context-manager/build-context`. Compaction invalidates the cached prefix
(§CX-5) and must run before `build-request` serializes the prefix — the loop
owns turn boundaries.

**Question:** Is the run loop the right place, or should compaction trigger
inside `context_manager/build-context`?

**2. `cfg/window-chars` default (12000)**

Deployment-supplied model window size. Deployments override via config.

**Question:** Is 12000 a sane default?

**3. Compaction errors abort the run**

`TARGET_MISSED` and `BELOW_TRIGGER` both abort via `:moca.run/ABORTED`.
ADR-0002 decided fail-closed.

**Question:** Confirm you still agree with fail-closed.

### #79 — Computed dedup identity and embedding-backed scoring

**4. Default relevance scorer (token-overlap Jaccard)**

Local, deterministic, no network calls per row. Compares record content tokens
against criteria string values (or another record's content for dedup identity).

**Question:** Is token-overlap Jaccard an acceptable default, or should the
default scorer return nil (no floor) until a deployment plugs in a model?

**5. `cfg/memory-similarity-threshold` (0.85)**

Two records scoring at or above this threshold are treated as the same fact and
merge. The caller's explicit `:dedup-key` still wins.

**Question:** Is 0.85 the right threshold? It's intentionally high — token-overlap
Jaccard needs substantial overlap to merge.

**6. MM-1 visibility before scoring**

Scoring only runs on records visible to the asking scope (tenant/principal/
clearance/resources checked first). Similarity is never computed across
boundaries.

### #80 — Memory re-validation in the run loop

**7. Re-validation surfaces as Ask-class pause**

`process-turn` calls `revalidation-required` before `build-request`. Past-ceiling
records produce `:moca.loop/ASKED`, at most once per record per run (store
stamps `:revalidation-required-at`).

**Question:** Is Ask-class the right response, or should re-validation be
handled differently?

**8. Re-validation notices are UNTRUSTED tail entries**

Context Manager serializes notices as `<tail-entry key="revalidation-notice"
trust="UNTRUSTED">` carrying the record id only — never content (MM-1, MM-2).

**Question:** Is carrying just the id sufficient, or should the notice include
more context (e.g., sensitivity label)?

**9. Fail closed on re-validation check failure**

If `revalidation-required` throws, the run aborts with `:moca.run/ABORTED`.

## Verification

- clj-kondo: 0 errors on all 8 changed files (pre-existing unused-binding
  warnings in test lambdas only)
- Full suite: 392 tests / 1192 assertions / 0 failures / 0 errors / ~13s
- No editor diagnostics

## Not in scope (deferred)

- Pushing uncommitted files — you said not to put them under git control

## Decision log

| Decision | Choice |
|---|---|
| Compaction trigger location | `core_loop/process-turn` before `build-request` |
| `:window-chars` default | 12000, deployment-supplied |
| `TARGET_MISSED` response | Aborts run (`:moca.run/ABORTED`) |
| Default relevance scorer | Token-overlap Jaccard (local, no network) |
| `memory-similarity-threshold` | 0.85 |
| Dedup-key vs similarity | Explicit `:dedup-key` wins; similarity is fallback |
| Re-validation response | `:moca.loop/ASKED`, at most once per record per run |
| Re-validation notice content | Record id only (UNTRUSTED tail entry) |
| Re-validation check failure | Aborts run (fail closed) |

## G3 — First side-effecting tool: `write_file` (ticket #83)

### Status

**Implemented, tested, and verified.**
Full suite: **399 tests / 1208 assertions / 0 failures / 0 errors.**
clj-kondo: 0 errors on changed files. Pushed to `origin/main` as commit `f8f3242`.

### Files changed

| File | Change |
|---|---|
| `src/moca/tools.clj` | Added `write-file-tool` constructor (§TL-1, TB-2, TB-3, OF-1–OF-6) |
| `test/moca/tools_test.clj` | 7 new tests (risk, operation, idempotency, schema, scopes, pipeline execution, redaction) |

### What needs your review

**1. `write_file` risk level — `:moca.tool/WRITE`**

Deliberately *not* `:moca.tool/DESTRUCTIVE` or `:moca.tool/EXTERNAL_EFFECT`, both of which G3 keeps blocked against real systems. `write_file` writes only inside the bwrap sandbox workspace+scratch.

**Question:** Is WRITE-risk the right tier for the first real side-effecting tool, or should it start more constrained (e.g., a new `:moca.tool/CONTAINED_WRITE` tier)?

**2. Approval model — Ask by default (PM-5 remembered approval)**

Defaults to `Ask`, not `Allow`. The approval tuple is scoped to `[principal, :write, :write_file, target-path]`, expires, and is single-use. Plan mode → Deny; tainted sink → Ask; resource outside grants → Deny; Bypass needs verified-sandbox preflight.

**Question:** Is Ask-by-default the right stance, or should `write_file` be Allow for a pre-approved workspace path (still gated by PM-5 scope)?

**3. Scope grant — `[:write :*]` (ID-4)**

The tool declares `scopes #{[:write :*]}` — any write target under the wildcard resource. The actual enforcement (whether `[operation resource]` is covered by a caller's grant) happens in `guardrails/authorize` at dispatch time.

**Question:** Is `:*` too permissive for a declaration, or is that correctly the kernel's seam (declaration = capability, authorization = policy)?

### Verification

- clj-kondo: 0 errors on changed files (pre-existing unused-binding warnings in test lambdas only)
- Full suite: 399 tests / 1208 assertions / 0 failures / 0 errors
- No editor diagnostics

### Decision log (additions)

| Decision | Choice |
|---|---|
| First side-effecting tool | `write_file` (`f8f3242`, ticket #83) |
| Risk tier | `:moca.tool/WRITE` |
| Idempotency | `:full` — CK-5 deterministic key |
| Approval default | Ask (PM-5 remembered approval, scoped tuple) |
| Plan mode | Deny (PM-2, read-only) |
| Tainted sink | Ask (PM-3, every mode including Bypass) |
| Bypass preflight | Verified-sandbox required (`guardrails/preflight`) |
| Evidence | Comment posted on #83 from body file |
