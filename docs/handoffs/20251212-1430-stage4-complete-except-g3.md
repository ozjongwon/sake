# Moca — Session Handoff (in-progress)

Supersedes `HANDOFF.md`.
Reflects `/home/jc/Work/moca` on `main` at `e527948`: 2 ahead of `origin/main`, working tree clean except tracked-but-gitignored `HANDOFF.md` (modified).

**First actions for the next session, in order:**

1. Nothing to push — `e527948` is 2 ahead of `origin/main` (`e042c1d` handoff commit + `e527948` implementation commit). Decide whether to push before starting new work.
2. Verify the suite is still green: `clojure -M:test -e "..."` — expect `{:test 392, :pass 1192, :fail 0, :error 0}`, ~13 s.
3. **Stage 4 exit: answer G3** — what the first real side-effecting tool is, and under which approvals. Nothing in this session touched a real system.
4. Review #82 (open, needs-triage): whether to move the compaction trigger from Core Loop to Context Manager. Recommendation: keep it in Core Loop; revisit if CM accumulates more context-transformation duties.

## Project overview

**Moca** is a Clojure Agent Harness (v5.0 architecture, `docs/ARCHITECTURE.md`): wraps an LLM into a safe, sandboxed agent with trust/taint/provenance tagging, guardrails, permissions, durability, and domain extension via Domain Packs.

- **Language:** Clojure on JVM (Clojure CLI 1.12.8, Java 21)
- **Tests:** `clojure.test`, 23 namespaces, **392 tests / 1192 assertions**, ~13 s wall
- **Lint:** `clj-kondo` — 0 errors; ~50 pre-existing warnings (not action items)
- **Repo:** `/home/jc/Work/moca`, remote `ozjongwon/moca`
- **Process:** TDD, red before green, one slice at a time; mutation-check subtle assertions before trusting them.

## Where the project stands

| Stage | Scope | State |
|---|---|---|
| 1–3 | core loop, sandbox, trust/taint, context, domain seams; audit, checkpoints, interceptors, supervised hooks, dispatcher, guardrails, packs, secrets, conformance | complete |
| 4 | idempotency, crash reconciliation, governed memory, tool-boundary authorization | **#73, #74, #68, #75, #76, #77, #79, #80, #81 landed**; G3 still gates exit |
| 5–6 | tenancy, field-level taint, sub-agents, `strict` tier; `CF-1`–`CF-4`, external pack trust | not started |

Stage 4 exit is gated by **G3: no real side-effecting tool may run against a real system until the stage closes.** Nothing in this session touched a real system.

Compaction (`#71`, `#78`) is P0 Context work that predates Stage 4 and is *not* Stage 4 scope — it was pulled forward because it was cheap while unwired.

## What this session did

### #81 — Compaction wiring, landed (`e527948`)
`moca.compaction` now has a caller under `src/`: `moca.core-loop/process-turn` calls `(:compact seams)` before `build-request` when utilization reaches `cfg/compaction-trigger-ratio`, passing `:window-chars` (cfg/window-chars) and `:summarize` ((:summarize seams)). The compacted context is replaced with `rehydration-items` (summary first, then structured state verbatim). A `TARGET_MISSED` throw aborts the run (`:moca.run/ABORTed`); `BELOW_TRIGGER` cannot fire because `should-compact?` is checked first. Added `:moca.loop/ABORTED` to the loop result set and `cfg/window-chars` to config (default 12000). 5 new tests in `test/moca/core_loop_test.clj`. This makes `#71`'s `TARGET_MISSED` and `#78`'s neutralizer seam actually fire inside a run — both were previously contracts on code nothing called.

### #79 — Memory relevance: computed dedup identity and embedding-backed scoring, landed (`e527948`)
Follow-up to #76, which left two seams unplugged. `moca.memory` now computes dedup identity inside the store: when a write carries no `:dedup-key`, the store scores the incoming record against live records in the same tenant/owner/resource scope using the relevance scorer; a score at or above `cfg/memory-similarity-threshold` (default 0.85) means the same fact and the write merges. The caller's explicit `:dedup-key` still wins. Default relevance scorer is local token-overlap Jaccard (no network calls per row); deployments plug a model into the `:relevance` seam. MM-1 visibility is checked before scoring, so similarity is never computed across tenants or owners. A scorer that cannot answer fails closed. 5 new tests in `test/moca/memory_test.clj`.

### #80 — Memory re-validation: act on the status in the run loop, landed (`e527948`)
Follow-up to #76, which shipped the re-validation signal but no consumer. `moca.core-loop/process-turn` calls `revalidation-required` before `build-request` when a `:memory-store` seam is present. Past-ceiling records surface as an Ask-class pause (`:moca.loop/ASKED`), at most once per record per run (the store stamps `:revalidation-required-at`). `moca.context-manager` serializes re-validation notices as UNTRUSTED tail entries carrying the record id only — never content (MM-1, MM-2). A failing re-validation check aborts the run (fail closed). 3 new tests in `test/moca/core_loop_test.clj`, 1 in `test/moca/context_manager_test.clj`.

### #82 — Future: consider moving compaction trigger from Core Loop to Context Manager, filed (open)
GitHub issue #82, labels `enhancement` + `needs-triage`, linked to #72 (Stage 4 epic). Recommendation: keep trigger in Core Loop; revisit if CM accumulates more context-transformation responsibilities. Full analysis in HUMAN-REVIEW.md.

## Next steps

1. **Stage 4 exit: G3** — decide what the first real side-effecting tool is, and under which approvals. This is the only remaining blocker to closing Stage 4.
2. Then Stage 5–6 prep: tenancy, field-level taint, sub-agents, `strict` tier.

## Decisions worth not re-litigating

**Memory (#75, #76)** — absences fail closed everywhere; authorization is a predicate inside `query`, never a filter over results; stored trust label is a claim, so `retrieve` hardcodes `UNTRUSTED`; tenant/owner are write identity, not request data; store owns the clock; only sensitivity has an MM-4 default; approval reuses PM-5 tuple; store never mints one; merge can only make a record less trusted and more sensitive; sharing never crosses a tenant; relevance is per-lookup.

**Tool boundary (#77)** — grants are a seam; unconfigured, earlier rules decide; configured but unable to name scope, fail closed. Resolver that throws or returns no call fails closed. Withheld means content dropped, never annotated.

**Compaction (#71, ADR-0002)** — fail closed on target miss; no boolean opt-out — omitting `:window-chars` is the opt-out; overflow takes precedence over target; exactly one retry; trigger in Core Loop before `build-request`.

**Neutralizer (#78)** — option 1 + corpus now, mechanics deferred until corpus shows a cost; defence in depth for prose only, never a reason to trust a summary (the `UNTRUSTED` label is).

## Gotchas

- **ECA edit tool's paren auto-fixer fights partial edits inside a form.** → Write the whole form (or whole file) in one edit.
- **`gh issue comment` with heredoc inside `sh -c '…'` breaks on nested quotes/backticks.** → Write body to file, post with `--body-file`.
- **`Closes #N` in commit message auto-closes issue on push.** Later `gh issue close` reports "already closed" — not an error.
- **`gh` 2.62: no `--parent`/`--blocked-by`.** Use `Part of #<parent>` in body, or `dependencies/blocked_by` API endpoint.
- **`(?:s|ed|ing)?` does not catch English inflections** (`deleting` is `delet`+`ing`, final `e` drops). Real stemming required.
- **`& {:as opts}` destructuring fails with two map arguments** → take positional `[content opts]` and `merge` inside.
- **`reduce` with a number instead of a collection** throws "Expected: seqable collection" — look for missing `(range …)`.
- **`FileOutputStream` without append truncates** — silently emptied WAL (#73). Open `RandomAccessFile "rw"`.
- **Clojure's `future` pool is non-daemon** → tests use latch-released daemon threads.
- **`clojure.test/test-vars` prints no summary and exits 0** → use counter-returning form.
- **`(t/is (= a b "message"))` compares three things** — message is `is`'s last argument, outside `=`.
- **`defprotocol` multi-arity methods** take bare arity vectors with one docstring at the end.
- **`clj-kondo` caches; new var in another namespace warns as "unresolved"** until linted too. Lint related files together.

## How to run

```bash
cd /home/jc/Work/moca

# Full suite, 23 namespaces.
time clojure -M:test -e "
(require 'moca.types-test 'moca.durable-store-test 'moca.guardrails-test 'moca.sandbox-test
         'moca.tools-test 'moca.core-loop-test 'moca.event-bus-test 'moca.pack-registry-test
         'moca.context-manager-test 'moca.compaction-test 'moca.context-provider-test
         'moca.audit-test 'moca.checkpoint-test 'moca.interceptor-test 'moca.run-state-test
         'moca.dispatcher-test 'moca.bypass-test 'moca.pack-governance-test
         'moca.pack-policy-test 'moca.conformance-test 'moca.operation-test
         'moca.supervised-test 'moca.memory-test)
(println (select-keys (clojure.test/run-tests 'moca.types-test 'moca.durable-store-test
  'moca.guardrails-test 'moca.sandbox-test 'moca.tools-test 'moca.core-loop-test
  'moca.event-bus-test 'moca.pack-registry-test 'moca.context-manager-test
  'moca.compaction-test 'moca.context-provider-test 'moca.audit-test 'moca.checkpoint-test
  'moca.interceptor-test 'moca.run-state-test 'moca.dispatcher-test 'moca.bypass-test
  'moca.pack-governance-test 'moca.pack-policy-test 'moca.conformance-test
  'moca.operation-test 'moca.supervised-test 'moca.memory-test)
  [:test :pass :fail :error]))"
# expect {:test 392, :pass 1192, :fail 0, :error 0}, wall ~13 s

# Lint files touched together
clj-kondo --lint src/moca/core_loop.clj src/moca/memory.clj src/moca/context_manager.clj src/moca/config.clj test/moca/core_loop_test.clj test/moca/memory_test.clj test/moca/context_manager_test.clj
```

## Key files

| File | Purpose |
|---|---|
| `types.clj` | data model (§5), named enums, `taint-union`, `derived-sensitivity`, `operation-record` |
| `memory.clj` | Memory Store: `scope`, `write!`/`query`/`retrieve`/`revalidation-required`, `merge-records`, `required-approval`, TTL/relevance |
| `guardrails.clj` | `authorize`, `scoped?`/`grant-covers?`, PM-5 `approval-scope`/`approval-matches?`, `preflight` |
| `dispatcher.clj` | tool-call data path: validate → resolve → [G] → [P]/[C] → interceptors → Ask → audit → execute |
| `compaction.clj` | `utilization`, `should-compact?`, `compact` (+`:neutralize`, target enforcement), `check-overflow!`, `check-target!`, `rehydration-items` |
| `context_manager.clj` | `build-context`, `serialize-request` — compaction triggered in `core_loop` |
| `config.clj` | all tunables: compaction ratios, `window-chars`, `memory-similarity-threshold`, max-output-depth, memory TTLs/relevance, default-sensitivity |
| `core_loop.clj` | Core Loop: owns Context and RunState; triggers compaction and re-validation before `build-request` |
| `test/moca/neutralizer_corpus.clj` | neutralizer behaviour as data; **8 pinned gaps** |
| `docs/adr/0002-compaction-target-enforcement.md` | target enforcement, overflow precedence, no opt-out flag |

## Git / GitHub

- `main` at `e527948`, 2 ahead of `origin/main` (`e042c1d` handoff commit + `e527948` implementation commit). Working tree clean except tracked-but-gitignored `HANDOFF.md`.
- Closed this session: **#79, #80, #81**. Filed: **#82** (needs-triage, enhancement, linked to #72). Open: **#63** (deferred — do not action), **#72** (Stage 4 epic).
- `gh issue view` fails on this repo (Projects-classic GraphQL error) → use `gh api repos/ozjongwon/moca/issues/<n> --jq …`. `gh issue comment`, `gh issue edit`, `gh issue close`, `gh issue create` all work.
- Never put backticks in double-quoted shell string for `gh`; use body file.

## Constraints and preferences

- **TDD.** Red before green, one slice at a time, mutation-check any subtle assertion.
- **Project rules** (`.eca`/AGENTS): no `python3`/`sed -i`/line-slicing edits on Clojure; read whole form and replace cleanly; run `clj-kondo` before `clojure -M:test`; run only target namespace while iterating; stop after two consecutive failures on same target.
- **Global rule:** reviews of Clojure code use `clojure-reviewer` subagent.
- **G3** gates Stage 4 exit — no real side-effecting tool against a real system.
- **#63** is deferred; do not action it.
- Every commit message: imperative subject, why-focused body, red-first/mutation evidence, `Tests:` line, `Refs #N` or `Closes #N`, ECA trailer.
- Every closed ticket gets evidence comment posted from body file.

## Discrepancies and open risks

- **`#75`'s body vs acceptance list disagree about sensitivity** — prose says "may fall back to `cfg/default-sensitivity`", acceptance says write missing sensitivity is refused. Body's rule is implemented; recorded in #75 closing comment.
- **ADR-0001 claims CX-1–CX-9 Stage 1 coverage** while CX-5/CX-9 have no caller outside compaction. #81's wiring makes CX-5/CX-9 reachable; ADR-0001 claim may now be valid but should be confirmed.
- *assumed:* that `#79`/`#80` were the intended next memory work — confirmed via issue bodies; both landed.
- *assumed:* that keeping compaction trigger in Core Loop (not CM) is correct — see #82 for the alternative analysis.

## Environment and tooling

- Every shell command runs inside `bwrap` sandbox: `/ /proc /dev` read-only, `/home/jc/Work/moca`, `/tmp`, `~/.m2`, `~/.gitlibs`, `~/.clojure` bound in. `gh` and `clojure` work because state lives in those binds.
- `clojure -M:test` uses `test` alias; first JVM run ~10 s compile, so batch checks in one invocation.
- ECA hooks run `clj-kondo` and paren check on every edit — pre-existing kondo warnings surface there; not action items.
