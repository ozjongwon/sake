# SAKE — Session Handoff (in-progress)

Supersedes `HANDOFF.md` (previous Stage 6 state).
Reflects `/home/jc/Work/moca` on `main` at `c12aa7a`: level with `origin/main` (0/0), working tree clean.

**First actions for the next session, in order:**

1. Nothing to push — all commits are on `origin/main`.
2. Verify suite still green: `clojure -M:test` — expect `{:test 494, :pass 1374, :fail 0, :error 0}`, ~1m10s.
3. Decide next ticket for issue #1 (example coding agent + Domain Pack): multi-turn conversation continuity, Ask/approval flow from REPL, or lint-level polish.

## Project overview

**SAKE** is a Clojure agent kernel library (domain-agnostic, extensible via Domain Packs). Wraps an LLM in a safe, sandboxed agent with trust/taint/provenance tagging, guardrails, permissions, durability, and domain extension via Domain Packs. Clojure CLI 1.12.8, Java 21. Repo: `/home/jc/Work/moca`, remote `ozjongwon/sake`.

## Where the project stands

| Stage | Scope | State |
|---|---|---|
| 1–3 | Core loop, sandbox, trust/taint, context, domain seams; audit, checkpoints, interceptors, dispatcher, guardrails, packs, secrets, conformance | complete |
| 4 | Idempotency, crash reconciliation, governed memory, tool-boundary authorization | complete (#71–#81, G3 answered via `write_file`) |
| 5 | Tenancy, field-level taint, sub-agents, `strict` tier | complete (#85–#89, epic #84 closed) |
| 6 | Confidentiality (CF-1–CF-4), external pack trust (DP-12–DP-13), test closure | complete (#92–#97, epic #91 closed) |
| Example agent | Coding Domain Pack + agent host | complete (issue #1, all committed) |

## What this session did

### Renamed project Moca → SAKE (Secure Agent Kernel Environment)
- `moca.*` namespaces → `sake.*` across ~63 source + test files (clean `ns` form replacements, no `sed`)
- Directories `src/moca/` and `test/moca/` → `src/sake/` and `test/sake/`
- Docs updated: AGENTS.md, HANDOFF.md, HUMAN-REVIEW.md, GLOSSARY.md, docs/adr/0002
- Temp/thread strings renamed `moca-*` → `sake-*`
- All commits pushed to `ozjongwon/sake`

### Example coding agent + Domain Pack (issue #1)
- `examples/coding/src/sake/coding/pack.clj` — Domain Pack `sake.coding` with 4 sandboxed tools: `read_file` (READ_ONLY), `write_file` (WRITE), `grep` (READ_ONLY), `list_dir` (READ_ONLY), namespaced `coding.*`
- `examples/coding/src/sake/example/coding_host.clj` — Agent host wiring seams (`build-request`, `llm-call`, `dispatch-call`, `append-result`) driving `sake.core-loop/process-turn`
- `examples/coding/test/sake/coding/pack_test.clj` — 12 tests (manifest, declarations, execution)
- `examples/coding/test/sake/example/coding_host_test.clj` — 8 tests (response parsing, initial run state)
- `examples/coding/src/user.clj` — REPL helpers: `(coding-agent "prompt")`, `(coding-agent)`, `(coding-turn "prompt" ctx)`
- `deps.edn`: added nREPL/CIDER deps, `:nrepl` alias, `:paths ["src" "examples/coding/src"]`
- Kernel change: `sake.pack-registry/make-tool-declaration` now accepts `:operation` key
- `examples/coding/README.md` — usage, REPL, CIDER nREPL, tracing docs

## Next steps
1. Verify suite still green after c12aa7a: `clojure -M:test` — expect `{:test 494, :pass 1374, :fail 0, :error 0}`.
2. Decide next work on issue #1: multi-turn conversation continuity, Ask/approval flow from REPL, or polish.
3. Consider publishing/triaging issue #1 on `ozjongwon/sake`.

## Decisions worth not re-litigating
- **SAKE name** — "Secure Agent Kernel Environment", reflects library/kernel nature not end-user agent
- **DeepSeek provider** — NVIDIA is rate-limited/content-safety-blocked (#63 eval); DeepSeek works cleanly at 30s spacing
- **`examples/coding/` at repo root** — separate from kernel `src/sake/` to keep domain code distinct
- **`you>`/`agent>` prompts** — clear turn-taking in interactive mode
- **max-llm-calls = 5 safety cap** — prevents infinite LLM call loops when model keeps returning tool calls

## Gotchas
- **`clj-kondo` caches** — lint related files together; pre-existing ~116 warnings are not action items
- **`(t/is (= a b "message"))`** compares three values; message is `is`'s last argument
- **`clojure.test/test-vars` prints no summary and exits 0** — use counter-returning form
- **Every shell command runs inside bwrap** — `/`, `/proc`, `/dev` read-only; repo, `/tmp`, `~/.m2`, `~/.gitlibs`, `~/.clojure` bound in
- **Never put backticks in double-quoted shell string for `gh`** — use `--body-file`
- **Misnested-but-balanced parens compile** — watch reported test count
- **`gh issue view` fails** with Projects-classic GraphQL error → use `gh api repos/ozjongwon/sake/issues/<n> --jq …`

## How to run
```bash
cd /home/jc/Work/moca

# Full suite (494 tests)
time clojure -M:test
# expect {:test 494, :pass 1374, :fail 0, :error 0}, ~1m10s

# Example agent tests only
clojure -M:test -e "(require 'sake.coding.pack-test 'sake.example.coding-host-test)
                     (println (select-keys (clojure.test/run-tests 'sake.coding.pack-test 'sake.example.coding-host-test) [:test :pass :fail :error]))"

# Example agent REPL
clojure -M:dev
user=> (coding-agent "Write hello.py")

# Interactive multi-turn (no args, needs DEEPSEEK_API_KEY for live LLM calls)
clojure -M:test -m sake.example.coding-host

# CIDER nREPL
clojure -M:nrepl   # starts nREPL on port 7888 with CIDER middleware
# Emacs: M-x cider-connect → 127.0.0.1:7888
```

## Key files
| File | Purpose |
|---|---|
| `src/sake/core_loop.clj` | Core Loop: process-turn, seams, compaction, re-validation |
| `src/sake/dispatcher.clj` | Tool-call data path: validate → authorize → execute |
| `src/sake/pack_registry.clj` | Pack registry, manifest validation, `make-tool-declaration` |
| `src/sake/provider.clj` | NVIDIA + DeepSeek provider adapters (curl-based) |
| `src/sake/config.clj` | All tunables (compaction, sensitivity, pack trust, etc.) |
| `examples/coding/src/sake/coding/pack.clj` | Coding Domain Pack manifest + tool declarations |
| `examples/coding/src/sake/example/coding_host.clj` | Agent host: seams, run loop, Ask handling |
| `examples/coding/src/user.clj` | REPL helpers: `coding-agent`, `coding-turn` |
| `examples/coding/README.md` | Usage, REPL, CIDER nREPL, tracing docs |

## Git / GitHub
- Remote: `ozjongwon/sake` (pushed, level with origin)
- Open issue: #1 "Example coding agent + Domain Pack (SAKE)" — all work committed
- `gh issue view` fails with Projects-classic GraphQL → use `gh api repos/ozjongwon/sake/issues/<n> --jq …`
- Commit convention: imperative subject, why-focused body, `Tests:` line, `Refs #N`, ECA trailer

## Constraints and preferences
- TDD: red before green, one slice at a time; mutation-check subtle assertions
- Clojure edits: no `python3`, `sed -i` or line slicing; read whole form, replace cleanly
- Run `clj-kondo` before tests; run only target namespace while iterating
- Reviews of Clojure code use `clojure-reviewer` subagent
- Fail closed: new `cfg/*` options default to nil/off when unconfigured
- Every closed ticket gets an evidence comment posted from a body file

## Discrepancies and open risks
- None known — suite green, tree clean, all commits pushed

## Environment and tooling
- `clojure -M:test` uses `:test` alias; first JVM run ~10s compile, prefer one JVM invocation per check batch
- ECA hooks run `clj-kondo` and paren check on every edit
- DeepSeek provider needs `DEEPSEEK_API_KEY` env var for live LLM calls; NVIDIA provider needs `NVIDIA_API_KEY` but is not recommended (#63 eval: rate-limited + content-safety-blocked)
- All shell commands run inside bwrap sandbox

---

**First action:** none — all commits pushed, suite green, tree clean.  
**Next:** decide next ticket for issue #1.  
**Paste-ready prompt:** `Resume from /home/jc/Work/moca/HANDOFF.md`
