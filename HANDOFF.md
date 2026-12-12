# Moca — Session Handoff (Stage 4 in progress: #68–#81, #79, #80 landed, G3 answered — write_file + PM-5 approval)

Supersedes `/tmp/moca-handoff-stage4-75-in-progress.md` (that copy is in `/tmp`
and will not survive a reboot; this file supersedes it).
Reflects `/home/jc/Work/moca` on `main` at `f8f3242` — all Stage 4 code commits
(#79, #80, #81, write_file/G3) are committed and pushed to `origin/main`.
Working tree clean.

**First actions for the next session, in order:**

1. Nothing to push, nothing to verify — every commit below is on `origin/main`
   and the suite is green as of this file. Confirm with the command in "How to
   run"; expect `{:test 399, :pass 1208, :fail 0, :error 0}`, ~11 s.
2. **#79 and #81 are landed.** Compaction wiring (#81) and computed dedup
   identity/embedding scoring (#79) are both in `src/`. Compaction is triggered
   in `core_loop/process-turn` before `build-request`; memory dedup uses
   similarity scoring when no `:dedup-key` is present; the default relevance
   scorer is a local token-overlap Jaccard.
3. **#80 is landed.** Memory re-validation is wired into the run loop:
   `process-turn` calls `revalidation-required` before `build-request` when a
   `:memory-store` seam is present, past-ceiling records surface as an
   Ask-class pause, re-validation notices render as UNTRUSTED tail entries in
   the Context Manager, and a failing re-validation check aborts the run (fail
   closed).
4. **G3 answered.** `write_file` is the first real side-effecting tool
   (commit `f8f3242`, ticket #83): `:moca.tool/WRITE` risk, `:write` operation,
   full idempotency support, sandboxed bwrap execution, UNTRUSTED output, and a
   PM-5 remembered-approval model (Ask by default; Plan mode Deny; tainted sink
   → Ask; resource scope Deny; Bypass needs verified-sandbox preflight).
   Evidence comment posted on #83 from a body file. Stage 4 exit is pending
   only on final confirmation/evidence review.

---

## Project overview

**Moca** is a Clojure Agent Harness (v5.0 architecture, `docs/ARCHITECTURE.md`):
it wraps an LLM and turns it into a safe, sandboxed agent with
trust/taint/provenance tagging, guardrails, permissions, durability, and domain
extension via Domain Packs.

- **Language:** Clojure on JVM (Clojure CLI 1.12.8, Java 21)
- **Tests:** `clojure.test`, 23 namespaces, **399 tests / 1208 assertions**,
  ~11 s wall
- **Lint:** `clj-kondo` — 0 errors; ~50 pre-existing warnings
  (`deftest`-inline-def, misplaced docstrings inside `defn` bodies, unused test
  bindings). Not action items.
- **Repo:** `/home/jc/Work/moca`, remote `ozjongwon/moca`
- **Process:** TDD, red before green, one slice at a time; mutation-check subtle
  assertions before trusting them.

## Where the project stands

| Stage | Scope | State |
|---|---|---|
| 1–3 | core loop, sandbox, trust/taint, context, domain seams; audit, checkpoints, interceptors, supervised hooks, dispatcher, guardrails, packs, secrets, conformance | complete |
| 4 | idempotency, crash reconciliation, governed memory, tool-boundary authorization | **#73, #74, #68, #75, #76, #77, #81, #79, #80 landed**; G3 answered — `write_file` + PM-5 approval (f8f3242, #83) |
| 5–6 | tenancy, field-level taint, sub-agents, `strict` tier; `CF-1`–`CF-4`, external pack trust | not started |

Stage 4 exit is gated by **G3: no real side-effecting tool may run against a real
system until the stage closes.** Nothing in this session touched a real system.
Compaction (`#71`, `#78`) is P0 Context work that predates Stage 4 and is *not*
Stage 4 scope — it was pulled forward because it was cheap while unwired.

## What this session did

### #75 — Memory Store, landed (`f8d68f9`), closed
Came in as uncommitted work from the prior session (`cc92988` needed
`git push --set-upstream origin main` first — `main` had no tracking branch).
Verified the half-built slice green (17 tests / 78), then built the **MM-3
approval gate**: `refusal`/`approval-refusal` in `src/moca/memory.clj`,
`required-approval` stating the exact PM-5 tuple, `:moca.memory/APPROVAL_REQUIRED`.
Ordering: shape → authority → **recordability** → approval → audit
(recordability first deliberately: nothing to approve in a write you cannot log).
Red: dropping the approval clause failed 23 assertions.

### #76 — Memory lifecycle, landed (`1a2f30d`), closed
`MM-5` merge + `MM-6` ageing, four contracts locked with the user before coding
(`:dedup-key` identity scoped to tenant/owner/resource; `:policy-version` as the
"sensitivity-policy boundary"; the merge lands in the stored record; relevance is
a per-lookup floor behind `(store {:relevance fn})`). Red: overwrite-merge broke
the taint/provenance unions; sliding-TTL-only kept a daily-fetched record alive
forever. Two bugs the tests caught: `merged-provenance` read `:source-id` off the
record instead of its provenance, and `:merged?` reported "a target was found"
rather than "a merge happened".

### #77 — Tool-boundary authorization, landed (`6ff10d5`), closed
`ID-3/ID-4/ID-5/TB-4/TB-5`, a cluster with **no gate test**, so the tests are the
acceptance. `guardrails/scoped?` over `[operation resource]` grants with `:*` per
dimension; a dispatcher `:resolve` stage between canonicalize and authorize;
`:result-schema` + `cfg/max-output-depth` (32) with violations withheld;
`:execution-identity` on the operation record and on the sandbox.

### Triage of #71 / #78, and #81 filed
Verified both claims empirically rather than trusting the issues' reasoning:
`compaction-target-ratio` has zero `src/` readers; the neutralizer's seven-row
table reproduces exactly. Discovery neither issue mentioned: **`moca.compaction`
has no caller under `src/` at all** → filed as **#81** with four wiring
questions. Both labelled `bug` + `ready-for-agent` with agent briefs; #71's
decision recorded as **ADR-0002** (`24947ce`).

### #71 — compaction enforces its target, landed (`524678b`), closed
`compact` checks the target when it has `:window-chars`: one bounded
re-summarize carrying `:target-chars`, keep the shorter attempt, then
`:moca.compaction/TARGET_MISSED` via `check-target!`. Two refinements found while
implementing, both in the ADR: **overflow takes precedence** (a target throw
masks §CX-9 and strands `check-overflow!` — the pre-existing CX-9 test caught it)
and **keep the shorter attempt**. Mutations: no retry → a 0.50 result throws;
no overflow exemption → three tests fail, the CX-9 one included.

### #78 — neutralizer corpus, landed (`aadde4f`), closed
`:neutralize` is a declared option on `compact` (`identity` disables). The corpus
holds 11 rows as data — 3 enforced, **8 known gaps whose count is pinned**. The
ratchet was proved, not asserted: adding `purge` to the verb list failed
`cx-6-the-neutralizer-corpus-gap-is-pinned`.

### #81 — compaction wiring, landed (uncommitted)
`moca.compaction` now has a caller under `src/`: `moca.core-loop/process-turn`
calls `(:compact seams)` before `build-request` when utilization reaches
`cfg/compaction-trigger-ratio`, passing `:window-chars` (cfg/window-chars) and
`:summarize` ((:summarize seams)). The compacted context is replaced with
`rehydration-items` (summary first, then structured state verbatim). A
`TARGET_MISSED` throw aborts the run (`:moca.run/ABORTED`); `BELOW_TRIGGER`
cannot fire because `should-compact?` is checked first. Added `:moca.loop/ABORTED`
to the loop result set and `cfg/window-chars` to config (default 12000). 5 new
tests in `test/moca/core_loop_test.clj`; full suite green at
`{:test 383, :pass 1166, :fail 0, :error 0}`.

This makes `#71`'s `TARGET_MISSED` and `#78`'s neutralizer seam actually fire
inside a run — both were previously contracts on code nothing called.

### #79 — Memory relevance: computed dedup identity and embedding-backed scoring, landed (uncommitted)
Follow-up to #76, which left two seams unplugged. `moca.memory` now computes
dedup identity inside the store: when a write carries no `:dedup-key`, the store
scores the incoming record against live records in the same tenant/owner/resource
scope using the relevance scorer; a score at or above `cfg/memory-similarity-threshold`
(default 0.85) means the same fact and the write merges. The caller's explicit
`:dedup-key` still wins. The default relevance scorer is a local token-overlap
Jaccard (no network calls per row); deployments plug a model into the `:relevance`
seam. MM-1 visibility is checked before scoring, so similarity is never computed
across tenants or owners. A scorer that cannot answer fails closed. 5 new tests
in `test/moca/memory_test.clj`.

### #80 — Memory re-validation: act on the status in the run loop, landed (uncommitted)
Follow-up to #76, which shipped the re-validation signal but no consumer.
`moca.core-loop/process-turn` calls `revalidation-required` before `build-request`
when a `:memory-store` seam is present. Past-ceiling records surface as an
Ask-class pause (`:moca.loop/ASKED`), at most once per record per run (the store
stamps `:revalidation-required-at`). `moca.context-manager` serializes re-validation
notices as UNTRUSTED tail entries carrying the record id only — never content
(MM-1, MM-2). A failing re-validation check aborts the run (fail closed). 4 new
tests (3 in `test/moca/core_loop_test.clj`, 1 in `test/moca/context_manager_test.clj`).

## Decisions worth not re-litigating

**Memory (#75, #76)** — absences fail closed everywhere (unstated principal,
tenant, clearance reads nothing; undeclared `:idempotency` is not favourable);
authorization is a predicate *inside* `query`, never a filter over results; a
stored trust label is a claim, so `retrieve` hardcodes `UNTRUSTED`; tenant/owner
are write identity, not request data; the store owns the clock, fixed at
construction; only sensitivity has an MM-4 default; approval reuses the PM-5
tuple and the store never mints one; a merge can only make a record less trusted
and more sensitive; sharing never crosses a tenant; relevance is per-lookup
because it is relative to a focus the store does not choose.

**Tool boundary (#77)** — grants are a seam: unconfigured, earlier rules decide;
configured but unable to name scope, fail closed. The kernel does not inspect
*which* field a resolver rewrote. A resolver that throws **or returns no call**
fails closed. Withheld means content dropped, never annotated — a note leaves the
payload in context. `:moca.execution/UNSTATED` beats borrowing the principal's
identity.

**Compaction (#71, ADR-0002)** — fail closed on a target miss (a flag is what a
caller forgets, which `check-overflow!` already rejected); no boolean opt-out —
omitting `:window-chars` *is* the opt-out, because you cannot enforce a ratio you
did not measure; overflow takes precedence over the target; exactly one retry.

**Neutralizer (#78)** — option 1 + corpus now, mechanics deferred until the
corpus shows a cost; rewriting is defence in depth for prose only, never a reason
to trust a summary (the `UNTRUSTED` label is).

## Gotchas

- **The ECA edit tool's paren auto-fixer fights partial edits inside a form.**
  Inserting a multi-form block mid-`defn` left the block nested inside it, and
  every follow-up fix got rebalanced away. → Write the whole form (or the whole
  file) in one edit. *(new this session; cost three cycles)*
- **`gh issue comment` with a heredoc inside the sandboxed `sh -c '…'` wrapper
  breaks on nested quotes/backticks** and posts a truncated body. → Write the
  body to a file, post with `--body-file`. A mangled comment can be deleted with
  `gh api -X DELETE repos/<owner>/<repo>/issues/comments/<id>`. *(new)*
- **`Closes #N` in a commit message auto-closes the issue on push.** The later
  `gh issue close` then reports "already closed" — not an error, but don't chase
  it. *(new)*
- **`(?:s|ed|ing)?` does not catch English inflections**: `deleting` is `delet` +
  `ing`, the final `e` drops, so a suffix group after `delete` never matches.
  Real stemming is required. *(new)*
- **`& {:as opts}` destructuring fails with two map arguments**; take a positional
  `[content opts]` instead and `merge` inside. *(new)*
- **`reduce` with a number instead of a collection** throws "Expected: seqable
  collection, received: number" — look for a missing `(range …)`. *(new)*
- **kondo's "Unknown key :x in map with keys …" is useful signal**, not noise: it
  is how `(:principal identity)` on a literal map got caught. *(new)*
- **`:or` defaults do not apply to an explicitly passed `nil`** → build option
  maps with `cond->`, guard at the point of use with `(or x cfg/default)`.
- **`FileOutputStream` without append truncates** — it silently emptied the WAL
  (#73). Open `RandomAccessFile "rw"`; a directory cannot be fsynced the same way.
- **Clojure's `future` pool is non-daemon** (60 s idle keep-alive) → tests use
  latch-released daemon threads (`supervised`, `checkpoint`, `operation`, `sandbox`).
- **Mutation-testing a Clojure file by editing parens is a trap** → `cp` a backup,
  make a one-token change, `grep -c` to confirm it applied, run the one test,
  copy the backup back. `&&` short-circuits on a failed `perl`, leaving a silent
  no-op.
- **`defprotocol` multi-arity methods take bare arity vectors with one docstring
  at the end**; interleaving a docstring gives "Can't define method not in
  interfaces". Inside a `reify`, the other arity is reached via `this`.
- **`clojure.test/test-vars` prints no summary and exits 0** → use the
  counter-returning form below.
- **`(t/is (= a b "message"))` compares three things** — the message is `is`'s
  last argument, outside the `=`.
- **A helper that falls back on a missing marker silences assertions** — prefer
  throwing.
- **`clj-kondo` caches; a new var in another namespace warns as "unresolved"**
  until that file is linted too. Lint related files together.
- **Misnested-but-balanced parens compile** — watch the reported test count.
- **Pinning, then deriving**: a spec number appears as a literal in exactly one
  test named for it; everything else derives from `cfg`.

## How to run

```bash
cd /home/jc/Work/moca

# Full suite, 23 namespaces. Add a new test namespace here when you add one.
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
# expect {:test 383, :pass 1166, :fail 0, :error 0}, wall ~11 s

# One namespace
clojure -M:test -e "(require 'moca.compaction-test) (println (select-keys (clojure.test/run-tests 'moca.compaction-test) [:test :pass :fail :error]))"

# One test, while iterating (no summary; silence means pass)
clojure -M:test -e "(require 'moca.memory-test) (clojure.test/test-vars [#'moca.memory-test/t10-a-tenant-b-query-does-not-yield-tenant-a-record])"

# Lint the files you touched, together
clj-kondo --lint src/moca/compaction.clj test/moca/compaction_test.clj test/moca/neutralizer_corpus.clj
```

## Key files

| File | Purpose |
|---|---|
| `types.clj` | data model (§5), named enums, `taint-union`, `derived-sensitivity`, `operation-record` (now with `:execution-identity`) |
| `memory.clj` | Memory Store: `scope`, `write!`/`query`/`retrieve`/`revalidation-required`, `merge-records`, `required-approval`, TTL/relevance |
| `guardrails.clj` | `authorize` (hard policy → resource scope → Plan → taint), `scoped?`/`grant-covers?`, PM-5 `approval-scope`/`approval-matches?`, `preflight` |
| `dispatcher.clj` | tool-call data path: validate → **resolve** → [G] → [P]/[C] → interceptors → Ask → audit → execute |
| `tools.clj` | tool declaration (`:operation`, `:result-schema`), canonicalization, output pipeline with TB-4 withholding |
| `sandbox.clj` | bwrap seam, `execution-identity`, `credential-free-environment?` |
| `operation.clj` | PREPARED/EXECUTING/SUCCEEDED/FAILED/UNKNOWN, `idem-key`, stores, `reconcile!` |
| `compaction.clj` | `utilization`, `should-compact?`, `compact` (+`:neutralize`, target enforcement), `check-overflow!`, `check-target!`, `rehydration-items` |
| `test/moca/neutralizer_corpus.clj` | the neutralizer's behaviour as data; **8 pinned gaps** |
| `audit.clj` | hash chain, `write-ahead!`, `guarded`, `verify-chain` |
| `checkpoint.clj` | mint/verify/resume, `:clock` seam, skew tolerance |
| `durable_store.clj` | WAL with `recover`; `fsync-file`/`fsync-dir` |
| `context_manager.clj` | `build-context`, `serialize-request` — compaction is triggered in `core_loop` |
| `config.clj` | all tunables: compaction ratios, `max-output-depth`, memory TTLs/relevance, `default-sensitivity`, `supervised-max-threads` |
| `docs/adr/0001…` | Stage 1 technical decisions |
| `docs/adr/0002-compaction-target-enforcement.md` | target enforcement, overflow precedence, no opt-out flag |
| `GLOSSARY.md` | domain vocabulary (aimed, `harness-computed`, …) |

## Git / GitHub

- `main` at `aadde4f`, level with `origin/main`, tree has 8 uncommitted modified
  files (`config.clj`, `core_loop.clj`, `loop.clj`, `memory.clj`,
  `context_manager.clj`, `core_loop_test.clj`, `context_manager_test.clj`,
  `memory_test.clj`).
- Closed this session: **#71, #75, #76, #77, #78, #79, #80, #81** (plus #68
  earlier). Open: **#82** (needs-triage — future CM migration of compaction
  trigger), **#63** (deferred — **do not action**),
  **#72** (Stage 4 epic, open with no labels).
- Labels in use: `needs-triage`, `needs-info`, `ready-for-agent`,
  `ready-for-human`, `wontfix`, plus categories `bug`, `enhancement`. `#71`/`#78`
  carry `bug` + `ready-for-agent` and are closed.
- Issue conventions: `docs/agents/issue-tracker.md`. No `.out-of-scope/` exists
  (nothing has been rejected yet). ADRs live in `docs/adr/NNNN-title.md` with
  `## Status / ## Context / ## Decisions (table) / ## Consequences`.
- **`gh issue view` fails on this repo** with a Projects-classic GraphQL error →
  use `gh api repos/ozjongwon/moca/issues/<n> --jq …`. `gh issue comment`,
  `gh issue edit`, `gh issue close`, `gh issue create` all work.
- `gh` is 2.62: no `--parent`/`--blocked-by`; use the sub-issues and
  `dependencies/blocked_by` API endpoints (`issue_dependencies_summary.blocked_by`
  counts open blockers).
- Never put backticks in a double-quoted shell string for `gh`; use a body file.

## Constraints and preferences

- **TDD.** Red before green, one slice at a time, mutation-check any subtle
  assertion. The user asked for this mid-project and has not relaxed it.
- **Project rules** (`.eca`/AGENTS): no `python3`/`sed -i`/line-slicing edits on
  Clojure; read the whole form and replace it cleanly; run `clj-kondo` before
  `clojure -M:test`; run only the target namespace while iterating; **stop after
  two consecutive failures on the same target** and re-read the contract; factor
  shared test helpers so each `deftest` shows only the delta.
- **Global rule:** reviews of Clojure code use the `clojure-reviewer` subagent.
- **G3** gates Stage 4 exit — no real side-effecting tool against a real system.
- **#63** is deferred; do not action it.
- Every commit message: imperative subject, why-focused body, red-first/mutation
  evidence, `Tests:` line, `Refs #N` or `Closes #N`, ECA trailer.
- Every closed ticket gets an evidence comment (what landed, sha, red, counts)
  posted from a body **file**.

## Discrepancies and open risks

- **`#75`'s body vs its acceptance list disagree about sensitivity**: the prose
  says it "may fall back to `cfg/default-sensitivity`", acceptance says a write
  missing sensitivity is refused. The body's rule is implemented; recorded in the
  #75 closing comment so it is not rediscovered.
- **`moca.compaction` is now wired (#81 landed)** — `moca.core-loop/process-turn`
  calls `(:compact seams)` before `build-request` when utilization reaches the
  trigger. `#71`'s `TARGET_MISSED` and `#78`'s neutralizer seam now fire inside
  a run. Verified by grep: `core_loop.clj` references `moca.compaction` and
  `rehydration-items`.
- **ADR-0001 claims CX-1–CX-9 Stage 1 coverage** while CX-5/CX-9 have no caller.
  #81's definition of done includes correcting that claim if the gap is deferred.
- *assumed:* that `#79`/`#80` are the intended next memory work — confirmed by
  issue bodies; both are now landed. The remaining Stage 4 exit work is only G3.

## Environment and tooling

- **Every shell command in this session ran inside `bwrap`** (the ECA tool's
  sandbox): `/ /proc /dev` read-only, `/home/jc/Work/moca`, `/tmp`, `~/.m2`,
  `~/.gitlibs`, `~/.clojure` bound in. Commands needing network or other host
  paths fail inside it — `gh` and `clojure` work because their state lives in
  those binds.
- `clojure -M:test` uses the `test` alias; the first run in a JVM is ~10 s
  (compile), so prefer one JVM invocation per check batch.
- `deepseek/deepseek-flash` is the model in the commit trailers (from the commit
  template); not a project requirement.
- ECA hooks run `clj-kondo` and a paren check on every edit — that is where the
  pre-existing kondo warnings surface; they are not action items.
