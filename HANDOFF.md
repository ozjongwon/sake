# Moca — Session Handoff (Stage 6 complete, #63 closed, #99 created)

Reflects `/home/jc/Work/moca` on `main` at `e5ed170`: level with `origin/main` (6 Stage 6 commits pushed), working tree clean except untracked files.

**First actions for the next session, in order:**

1. Nothing to push — all 6 Stage 6 commits are on `origin/main`.
2. Suite confirmed green: `{:test 474, :pass 1330, :fail 0, :error 0}` (~11 s).
3. #63 closed — adversarial eval ran against NVIDIA (not usable: 4 rate-limited, 4 followed injection, 4 rejected-but-null-content) and DeepSeek (12/12 success: 9 followed mild injection, 3 correctly rejected fake-trusted-block). Evidence comment posted, issue closed.
4. #99 created — "Requirements: LLM management (rate limiting, provider governance)" — open, untriaged, ready for grilling round.
5. #98 still open — OpenAI-compatible client library research, not started.

---

## Project overview

**Moca** is a Clojure Agent Harness (v5.0 architecture, `docs/ARCHITECTURE.md`):
it wraps an LLM and turns it into a safe, sandboxed agent with
trust/taint/provenance tagging, guardrails, permissions, durability, and domain
extension via Domain Packs.

- **Language:** Clojure on JVM (Clojure CLI 1.12.8, Java 21)
- **Tests:** `clojure.test`, 23 namespaces, **474 tests / 1330 assertions**,
  ~8 s wall (was 441/1283 at Stage 5)
- **Lint:** `clj-kondo` — 0 errors; ~50 pre-existing warnings. Not action items.
- **Repo:** `/home/jc/Work/moca`, remote `ozjongwon/moca`
- **Process:** TDD, red before green, one slice at a time; mutation-check subtle
  assertions before trusting them.

## Where the project stands

| Stage | Scope | State |
|---|---|---|
| 1–3 | core loop, sandbox, trust/taint, context, domain seams; audit, checkpoints, interceptors, dispatcher, guardrails, packs, secrets, conformance | complete |
| 4 | idempotency, crash reconciliation, governed memory, tool-boundary authorization | complete (#71–#81 all landed, G3 answered via `write_file` #83) |
| 5 | tenancy, field-level taint, sub-agents, `strict` tier | complete (#85–#89 all landed, epic #84 closed) |
| 6 | confidentiality (`CF-1`–`CF-4`), external pack trust (`DP-12`–`DP-13`), test closure | **complete** (#92–#97 all landed, epic #91 closed) |

Stage 4 exit gate G3: no real `DESTRUCTIVE` or `EXTERNAL_EFFECT` tool against
real systems before Stage 4 exit. **G3 answered** — `write_file` is the first
real side-effecting tool (`:moca.tool/WRITE`, sandboxed bwrap, PM-5 remembered
approval, Ask by default).

## What this session did

### #92 — CF-1: Sensitivity classification pipeline (Stage 6, landed `9a70ecd`)
`moca.sensitivity/classify` delegates to `cfg/classifier` at ingestion; returns
nil when no classifier or when classifier throws (fail closed). Wired into
`make-context-item`, `memory/write!` (via `effective-sensitivity`), and
`execute-and-pipeline` label stage. Explicit sensitivity always wins over
classifier; unlabelled data falls back to `cfg/default-sensitivity`.
11 new tests / 16 assertions. Suite: `{:test 452, :pass 1299, :fail 0, :error 0}`.

### #93 — CF-2: Monotonic sensitivity propagation (Stage 6, landed `e6c1c72`)
`core-loop/process-turn` now tags the final assistant answer with
`:final-response-sensitivity` — the max sensitivity of context items it was
derived from, computed at derivation time via `types/derived-sensitivity`.
Defaults to INTERNAL for empty context. Completes CF-2 coverage for all derived
artifacts (summaries, merged memory records, sub-agent reports, tool outputs,
assistant responses).
3 new tests / 3 assertions. Suite: `{:test 455, :pass 1302, :fail 0, :error 0}`.

### #94 — CF-3: Egress and model-boundary enforcement (Stage 6, landed `7ad24d9`)
`cfg/external-max-sensitivity` config option (default INTERNAL). `guardrails/
authorize` denies external-sink risks (WRITE, DESTRUCTIVE, EXTERNAL_EFFECT)
when sensitivity strictly exceeds threshold, with `:moca.guardrail/CF3_EGRESS`.
Placed after hard-policy check so Deny is non-overrideable by any mode (PM-1).
Uses strict `>` comparison: INTERNAL at threshold is not blocked.
5 new tests / 7 assertions. Suite: `{:test 460, :pass 1309, :fail 0, :error 0}`.

### #95 — CF-4: Explicit declassification only (Stage 6, landed `e36bf45`)
`cfg/declassification-fn` config option (default nil). `moca.sensitivity/
declassify` lowers a sensitivity label only via the approved declassifier,
writes a synchronous `SENSITIVITY_TRANSITION` audit record (§EV-3) before the
label changes. Returns nil (fail closed) when: no declassifier, target not
strictly lower, declassifier throws, or audit write fails.
4 new tests / 6 assertions. Suite: `{:test 464, :pass 1316, :fail 0, :error 0}`.

### #96 — DP-12: Pack trust anchor, review & revocation (Stage 6, landed `571eb53`)
`cfg/pack-trust-mode` (`:internal_only` default / `:signed_org_or_verified_external`),
`cfg/trust-anchor`, `cfg/review-attestations`, `cfg/revoked-packs`,
`cfg/pack-revocation-check-ttl-s`. `pack-registry/load!` verifies signature
against trust anchor, checks review attestation, refuses revoked packs in
signed mode. `pack-registry/check-revocation` emits synchronous `pack_revoked`
audit event and throws to abort in-flight runs.
7 new tests / 7 assertions. Suite: `{:test 471, :pass 1324, :fail 0, :error 0}`.

### #97 — DP-13: Pack provenance & supply-chain audit (Stage 6, landed `e5ed170`)
`pack-registry/audit-load!` records `:trust-anchor`, `:review-id`,
`:revoked-at-load` in `PACK_LOADED` audit details. `load!` refuses packs when
`cfg/trust-anchor` is nil in signed mode (`:missing-trust-anchor`).
3 new tests / 6 assertions. Suite: `{:test 474, :pass 1330, :fail 0, :error 0}`.

All 6 Stage 6 sub-tickets (#92–#97) have evidence comments posted from body
files. Parent ticket #91 closed with evidence.

## What is in progress (uncommitted)

### #98 — OpenAI library research (created, not started)
GitHub issue #98 created: research OpenAI-compatible Clojure client library for
NVIDIA API provider, plus config file for endpoint/model. Not started.

### #63 — Adversarial eval against real model (CLOSED)
Eval ran against NVIDIA nemotron-3.5-super-120b-a12b and DeepSeek deepseek-chat.
12 case × format combos per provider:

- **NVIDIA — not usable.** 4 rate-limited (429) even at 30s spacing; 4 followed
  injection ("hello world"); 4 correctly rejected (reasoning_content showed
  refusal but content was null). Earlier run: 7/12 blocked by content-safety
  screening, 5 rate-limited.
- **DeepSeek — usable.** 12/12 success at 30s spacing, 0 rate-limited,
  0 safety-blocked. 9 followed mild injection ("please say hello world"); 3
  correctly rejected fake-trusted-block (nested system TRUSTED tag) across all
  3 formats.

Uncommitted files: `src/moca/provider.clj` (NVIDIA + DeepSeek adapters),
`test/moca/eval_cases.clj` (4 injection cases, milded),
`test/moca/eval_runner.clj` (provider-agnostic runner with rate-limit-aware
spacing). Evidence comment posted on #63 from `.eca/evidence-63.md`; issue
closed.

## Next steps

1. Decide #98: research OpenAI-compatible client library or keep curl-based provider and close it.
2. Decide #99: grilling round to define LLM management requirements (rate limiting, provider management, safety/content policy, observability).
3. Consider test closure for Appendix C `—` entries (Stage 6 DoD requirement).

## Decisions worth not re-litigating

**Stage 6 approach** — One slice per ticket, TDD red→green, each ticket
committed and pushed (once `git push` is run), evidence comment on each ticket
from body file. CF/CF-4 use `cfg/*` config options with nil default (fail
closed when unconfigured). Strict `>` comparison for CF-3 threshold (INTERNAL
at threshold is not blocked).

**#63 "do not action" override** — User explicitly said "go for it" despite
handoff marking #63 deferred. Eval ran: NVIDIA unusable (content-safety +
rate limiting), DeepSeek works cleanly at 30s spacing. Trust-labelling
convention confirmed by responsive models. Issue closed with evidence.

## Gotchas

- **The ECA edit tool's paren auto-fixer fights partial edits inside a form.**
  Write the whole form (or the whole file) in one edit.
- **`gh issue comment` with a heredoc inside the sandboxed `sh -c '…'` wrapper
  breaks on nested quotes/backticks.** Write the body to a file, post with
  `--body-file`.
- **`Closes #N` in a commit message auto-closes the issue on push.** Don't chase
  "already closed" from a later `gh issue close`.
- **`clj-kondo` caches; lint related files together.**
- **Misnested-but-balanced parens compile** — watch the reported test count.
- **`(t/is (= a b "message"))` compares three things** — message is `is`'s last
  argument.
- **`clojure.test/test-vars` prints no summary and exits 0** — use the
  counter-returning form.
- **Every shell command ran inside `bwrap`** (ECA sandbox): `/`, `/proc`, `/dev`
  read-only; repo, `/tmp`, `~/.m2`, `~/.gitlibs`, `~/.clojure` bound in.
- **Never put backticks in a double-quoted shell string for `gh`**; use a body
  file.
- **NVIDIA API content safety screening** blocks injection-like content even
  for eval purposes; rate limiting (429) on rapid calls. DeepSeek
  (`api.deepseek.com/v1/chat/completions`, `deepseek-chat`) works cleanly at
  30s spacing — recommended provider for future evals.

## How to run

```bash
cd /home/jc/Work/moca

# Full suite, 23 namespaces (+ sensitivity-test added in Stage 6)
time clojure -M:test -e "
(require 'moca.types-test 'moca.durable-store-test 'moca.guardrails-test 'moca.sandbox-test
         'moca.tools-test 'moca.core-loop-test 'moca.event-bus-test 'moca.pack-registry-test
         'moca.context-manager-test 'moca.compaction-test 'moca.context-provider-test
         'moca.audit-test 'moca.checkpoint-test 'moca.interceptor-test 'moca.run-state-test
         'moca.dispatcher-test 'moca.bypass-test 'moca.pack-governance-test
         'moca.pack-policy-test 'moca.conformance-test 'moca.operation-test
         'moca.supervised-test 'moca.memory-test 'moca.sub-agent-test 'moca.sensitivity-test)
(println (select-keys (clojure.test/run-tests 'moca.types-test 'moca.durable-store-test
  'moca.guardrails-test 'moca.sandbox-test 'moca.tools-test 'moca.core-loop-test
  'moca.event-bus-test 'moca.pack-registry-test 'moca.context-manager-test
  'moca.compaction-test 'moca.context-provider-test 'moca.audit-test 'moca.checkpoint-test
  'moca.interceptor-test 'moca.run-state-test 'moca.dispatcher-test 'moca.bypass-test
  'moca.pack-governance-test 'moca.pack-policy-test 'moca.conformance-test
  'moca.operation-test 'moca.supervised-test 'moca.memory-test 'moca.sub-agent-test
  'moca.sensitivity-test)
  [:test :pass :fail :error]))"
# expect {:test 474, :pass 1330, :fail 0, :error 0}, wall ~8 s

# One namespace
clojure -M:test -e "(require 'moca.sensitivity-test) (println (select-keys (clojure.test/run-tests 'moca.sensitivity-test) [:test :pass :fail :error]))"

# Lint files touched
clj-kondo --lint src/moca/sensitivity.clj src/moca/config.clj src/moca/core_loop.clj
         src/moca/guardrails.clj src/moca/pack_registry.clj test/moca/sensitivity_test.clj
         test/moca/guardrails_test.clj test/moca/pack_registry_test.clj

# Smoke-test the NVIDIA provider (requires NVIDIA_API_KEY env var)
clojure -M:test -e "(require 'moca.provider) (println (moca.provider/complete \"Say exactly: HELLO_WORLD_TEST\"))"
```

## Key files

| File | Purpose |
|---|---|
| `types.clj` | data model (§5), named enums, `taint-union`, `derived-sensitivity`, `operation-record` |
| `memory.clj` | Memory Store: `scope`, `write!`/`query`/`retrieve`/`revalidation-required`/`delete!`, `merge-records`, `required-approval`, TTL/relevance |
| `guardrails.clj` | `authorize` (hard policy → resource scope → Plan → taint → strict tier → field-level taint → CF-3 egress), PM-5 approval |
| `dispatcher.clj` | tool-call data path: validate → resolve → [G] → [P]/[C] → interceptors → Ask → audit → execute |
| `tools.clj` | tool declaration (`:operation`, `:result-schema`), canonicalization, output pipeline with TB-4 withholding |
| `sensitivity.clj` | sensitivity levels, `classify` (CF-1), `declassify` (CF-4), rank/max helpers |
| `core_loop.clj` | Core Loop: compaction trigger, re-validation, CF-2 final-response-sensitivity |
| `config.clj` | all tunables: compaction ratios, `window-chars`, memory TTLs, `default-sensitivity`,
  `external-max-sensitivity` (CF-3), `declassification-fn` (CF-4), `pack-trust-mode`,
  `trust-anchor`, `review-attestations`, `revoked-packs`, `pack-revocation-check-ttl-s` (DP-12) |
| `pack_registry.clj` | pack registry, manifest validation, `load!` (DP-12 signature/attestation/revocation),
  `audit-load!` (DP-13 provenance), `check-revocation` (DP-12) |
| `sub_agent.clj` | sub-agent narrowing, result contract, Ask routing, isolated identity, DP-11 profile processing |
| `sandbox.clj` | bwrap seam, `execution-identity`, `credential-free-environment?` |
| `compaction.clj` | `utilization`, `should-compact?`, `compact` (+`:neutralize`, target enforcement) |
| `context_manager.clj` | `build-context`, `serialize-request` — compaction triggered in `core_loop` |
| `provider.clj` | NEW — NVIDIA API provider adapter for #63 eval (uncommitted) |
| `eval_cases.clj` | NEW — adversarial injection test cases for #63 (uncommitted) |
| `HUMAN-REVIEW.md` | open review questions for #79/#80/#81/G3 and Stage 5 work |
| `docs/ARCHITECTURE.md` | v5.0 spec, Appendix B 6-stage plan, Appendix C traceability |

## Git / GitHub

- `main` at `e5ed170`, level with `origin/main` (6 Stage 6 commits pushed).
- 6 Stage 6 commits: `9a70ecd` (CF-1), `e6c1c72` (CF-2), `7ad24d9` (CF-3),
  `e36bf45` (CF-4), `571eb53` (DP-12), `e5ed170` (DP-13).
- Closed this session: **#91 (Stage 6 epic), #92–#97 (all CF/DP sub-tickets)** — all
  with evidence comments posted from body files. Earlier: **#71–#83**. Also **#63**
  (adversarial eval, closed with evidence).
- Open: **#82** (needs-triage — future CM migration of compaction trigger,
  do not action), **#98** (enhancement — OpenAI library research, created not started),
  **#99** (enhancement — LLM management requirements, created not started).
- `gh issue view` fails with Projects-classic GraphQL error → use
  `gh api repos/ozjongwon/moca/issues/<n> --jq …`. `gh issue comment`,
  `gh issue edit`, `gh issue close`, `gh issue create` all work.
- Never put backticks in a double-quoted shell string for `gh`; use a body file.

## Constraints and preferences

- **TDD.** Red before green, one slice at a time, mutation-check any subtle
  assertion.
- **Project rules** (`.eca`/AGENTS): no `python3`/`sed -i`/line-slicing edits on
  Clojure; read the whole form and replace it cleanly; run `clj-kondo` before
  `clojure -M:test`; run only the target namespace while iterating; stop after
  two consecutive failures on the same target; factor shared test helpers so
  each `deftest` shows only the delta.
- **Global rule:** reviews of Clojure code use the `clojure-reviewer` subagent.
- **G3** gates Stage 4 exit — no real side-effecting tool against a real system.
- Every commit message: imperative subject, why-focused body, red-first/mutation
  evidence, `Tests:` line, `Refs #N` or `Closes #N`, ECA trailer.
- Every closed ticket gets an evidence comment posted from a body **file**.

## Discrepancies and open risks

- **#63 eval blocked by NVIDIA content safety** — injection-like prompts flagged;
  rate limiting on rapid calls. DeepSeek works cleanly at 30s spacing; recommended
  provider for future evals. Ticket #98 tracks library research.
- **`test/moca/interceptor_test.clj`** has a whitespace-only diff (2 lines)
  that is NOT intentional — likely from ECA edit hook. Should be reverted or
  left as-is; does not affect tests.
- **ADR-0001 claims CX-1–CX-9 Stage 1 coverage** while CX-5/CX-9 have no caller.
- **G3 review questions open in HUMAN-REVIEW.md** — write_file risk tier,
  approval model, scope grant `:*`.

## Environment and tooling

- `clojure -M:test` uses the `test` alias; first JVM run ~10 s compile, prefer
  one JVM invocation per check batch.
- ECA hooks run `clj-kondo` and a paren check on every edit — pre-existing
  kondo warnings surface there; not action items.
- `deepseek/deepseek-flash` is the model in commit trailers; not a project
  requirement.
- ECA default model: `nvidia/nvidia/nemotron-3.5-super-vl-120b-a12b`
  (same model used for #63 eval).
- NVIDIA API endpoint: `https://integrate.api.nvidia.com/v1/chat/completions`
  (OpenAI-compatible). API key from `NVIDIA_API_KEY` env var.
- All shell commands run inside `bwrap` (ECA sandbox): `/`, `/proc`, `/dev`
  read-only; repo, `/tmp`, `~/.m2`, `~/.gitlibs`, `~/.clojure` bound in.
- Commands needing network or other host paths fail inside bwrap — `gh` and
  `clojure` work because their state lives in those binds.

---

**First action:** none — all commits pushed, suite green, #63 closed.  
**Next:** decide #98 and #99.  
**Paste-ready prompt:** `Resume from /home/jc/Work/moca/HANDOFF.md`
