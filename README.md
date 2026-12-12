# SAKE — Secure Agent Kernel Environment

A Clojure agent kernel library: wraps an LLM in a safe, sandboxed agent with
trust/taint/provenance tagging, guardrails, permissions, durability, and domain
extension via Domain Packs.

**SAKE is a library, not an application.** It is domain-agnostic: it provides
the run loop, sandbox, tool dispatch, authorization, audit, taint and
confidentiality tracking, checkpoints, and event bus. A domain-specific agent is
built by loading a **Domain Pack** that declares tools, skills/persona, policy,
context providers, and sub-agent profiles through five extension points. SAKE
never widens or bypasses its own safety invariants — packs can only narrow.

## Status

- **Stage 6 complete** — confidentiality (CF-1–CF-4) and external pack trust
  (DP-12–DP-13) all landed; epic #91 closed.
- **Test suite:** 474 tests / 1330 assertions / 0 failures / 0 errors (~8s)
- **Lint:** clj-kondo — 0 errors (pre-existing warnings only)
- **Language:** Clojure on JVM (Clojure CLI 1.12.8, Java 21)
- **Repo:** `ozjongwon/sake`

| Stage | Scope | State |
|---|---|---|
| 1–3 | Core loop, sandbox, trust/taint, context, domain seams; audit, checkpoints, interceptors, dispatcher, guardrails, packs, secrets, conformance | complete |
| 4 | Idempotency, crash reconciliation, governed memory, tool-boundary authorization | complete (#71–#81, G3 answered via `write_file`) |
| 5 | Tenancy, field-level taint, sub-agents, `strict` tier | complete (#85–#89, epic #84 closed) |
| 6 | Confidentiality (CF-1–CF-4), external pack trust (DP-12–DP-13), test closure | complete (#92–#97, epic #91 closed) |

## Core concepts

- **Agent kernel** — the run loop (`process-turn`) owns Context and RunState,
  enforces stop conditions, and processes at most one tool call per model turn.
  All side effects and policy decisions flow through injectable seams.
- **Domain Packs** — versioned, digest-pinned bundles that extend SAKE through
  five extension points: Tools, Context Providers, Skills + Persona, Policy, and
  Sub-agent Profiles. A pack declares what the agent can do; SAKE enforces how.
- **Trust / Taint / Sensitivity** — every context item carries trust
  (`TRUSTED | USER | ASSISTANT | UNTRUSTED`), taint (monotonic union), and
  sensitivity (`PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII`).
- **Fail closed** — new config options default to `nil`/off when unconfigured;
  Deny is non-overrideable by any mode.
- **Sandboxed execution** — all tools run inside bwrap with no host credentials
  visible to tool processes.

## Using SAKE

SAKE is a Clojure library. Add it as a dependency and inject seams into
`sake.core-loop/process-turn`:

```clojure
(require '[sake.core-loop :as core-loop]
         '[sake.config :as cfg])

(core-loop/process-turn ctx rs config seams)
```

Seams include `build-request`, `llm-call`, `validate-call`, `authorize-call`,
`execute-call`, `append-result`, `compact`, `summarize`, and `memory-store`.

### Running the test suite

```bash
clojure -M:test
```

Expect: `{:test 474, :pass 1330, :fail 0, :error 0}` (~8s)

To run a single namespace:

```bash
clojure -M:test -e "(require 'sake.sensitivity-test)
                     (println (select-keys (clojure.test/run-tests 'sake.sensitivity-test)
                                         [:test :pass :fail :error]))"
```

### Lint

```bash
clj-kondo --lint src/sake/ test/sake/
```

## Project docs

| Doc | Purpose |
|---|---|
| `docs/ARCHITECTURE.md` | v5.0 spec, Appendix B (stage plan), Appendix C (traceability) |
| `GLOSSARY.md` | Domain vocabulary (aimed, harness-computed, etc.) |
| `docs/adr/` | Architecture Decision Records |
| `HANDOFF.md` | Current session state and next actions |
| `HUMAN-REVIEW.md` | Open review questions awaiting human decision |

## How we work

- Open tickets first.
- TDD: red before green, one slice at a time. Mutation-check subtle assertions.
- Run only the target namespace while iterating; run `clj-kondo` before tests.
- Stop after two consecutive failures on the same target.
- Clojure edits: read the whole form, replace it cleanly — no `python3`, `sed -i`,
  or line slicing.
- Every closed ticket gets an evidence comment posted from a body file.
- Reviews of Clojure code use the `clojure-reviewer` subagent.

## Next steps

- **#98** — Research OpenAI-compatible Clojure client library for the NVIDIA API
  provider (or keep the curl-based provider and close).
- **#99** — Grilling round to define LLM management requirements: rate limiting,
  provider management, safety/content policy, observability.
- Example agent host + Domain Pack to demonstrate SAKE running end-to-end.

## License

TBD — see `LICENSE` once added.

---

**SAKE** — Secure Agent Kernel Environment. A kernel for building safe,
sandboxed LLM agents.