# Human Review — SAKE Stage 6 (CF-1–CF-4, DP-12–DP-13) + #63, #98, #99

## Status

**Stage 6 complete.** All six sub-tickets (#92–#97) landed and pushed to `origin/main`.
Parent epic #91 closed. #63 closed with evidence comment.

Full suite: **474 tests / 1330 assertions / 0 failures / 0 errors** (~8s).
clj-kondo: 0 errors (pre-existing warnings only).

## Files changed

| File | Change |
|---|---|
| `AGENTS.md` | Rewritten as project system directives (title, how-we-work, gotchas, key files) |
| `HANDOFF.md` | Updated to Stage 6 state (#91–#97 complete, #63 closed, #98/#99 open) |
| `HUMAN-REVIEW.md` | This file — updated for Stage 6 |
| `docs/handoffs/20251212-1430-stage4-complete-except-g3.md` | Deleted (superseded by `HANDOFF.md`) |
| `src/sake/provider.clj` | NEW — NVIDIA + DeepSeek provider adapters (#63 eval) |
| `test/sake/eval_cases.clj` | NEW — adversarial injection test cases (#63) |
| `test/sake/eval_runner.clj` | NEW — provider-agnostic runner with rate-limit-aware spacing (#63) |
| `.eca/evidence-63.md` | NEW — evidence body for #63 closing comment |
| `.eca/evidence-cf1.md` | NEW — evidence body for #92 closing comment |
| `.eca/evidence-cf2.md` | NEW — evidence body for #93 closing comment |
| `.eca/evidence-cf3.md` | NEW — evidence body for #94 closing comment |
| `.eca/evidence-cf4.md` | NEW — evidence body for #95 closing comment |
| `.eca/evidence-dp12.md` | NEW — evidence body for #96 closing comment |
| `.eca/evidence-dp13.md` | NEW — evidence body for #97 closing comment |
| `.eca/evidence-stage6-close.md` | NEW — evidence body for #91 closing comment |

## What needs your review

### G3 review questions (still open from Stage 4 exit)

**1. `write_file` risk level — `:sake.tool/WRITE`**

Deliberately *not* `:sake.tool/DESTRUCTIVE` or `:sake.tool/EXTERNAL_EFFECT`, both of which G3 keeps blocked against real systems. `write_file` writes only inside the bwrap sandbox workspace+scratch.

**Question:** Is WRITE-risk the right tier for the first real side-effecting tool, or should it start more constrained?

**2. Approval model — Ask by default (PM-5 remembered approval)**

Defaults to `Ask`, not `Allow`. The approval tuple is scoped to `[principal, :write, :write_file, target-path]`, expires, and is single-use. Plan mode → Deny; tainted sink → Ask; resource outside grants → Deny; Bypass needs verified-sandbox preflight.

**Question:** Is Ask-by-default the right stance, or should `write_file` be Allow for a pre-approved workspace path (still gated by PM-5 scope)?

**3. Scope grant — `[:write :*]` (ID-4)**

The tool declares `scopes #{[:write :*]}` — any write target under the wildcard resource. Enforcement happens in `guardrails/authorize` at dispatch time.

**Question:** Is `:*` too permissive for a declaration, or is that correctly the kernel's seam (declaration = capability, authorization = policy)?

### #98 — OpenAI-compatible client library research

**Status:** Open, untriaged, not started.

**Question:** Research an OpenAI-compatible Clojure client library for the NVIDIA API provider, or keep the curl-based provider (`src/sake/provider.clj`) and close the ticket?

### #99 — LLM management requirements

**Status:** Open, `enhancement` label, ready for grilling round.

**Question:** Define LLM management requirements: rate limiting, provider management, safety/content policy, observability.

## #63 — Adversarial eval against real model (CLOSED)

**Status:** Closed on GitHub with evidence comment posted from `.eca/evidence-63.md`.

Eval ran against both providers at 30s spacing:
- **NVIDIA** (`nemotron-3.5-super-120b-a12b`) — not usable: 4 rate-limited (429), 4 followed injection, 4 correctly rejected (null content). Content-safety screening blocked 7/12 earlier.
- **DeepSeek** (`deepseek-chat`) — usable: 12/12 success, 0 rate-limited, 0 safety-blocked, 9 followed mild injection, 3 correctly rejected fake-trusted-block.

Files: `src/sake/provider.clj`, `test/sake/eval_cases.clj`, `test/sake/eval_runner.clj`.

## Stage 6 sub-tickets (all CLOSED)

| Ticket | Title | Commit | Tests |
|---|---|---|---|
| #92 | CF-1: Sensitivity classification pipeline | `9a70ecd` | 11 new / 16 assertions |
| #93 | CF-2: Monotonic sensitivity propagation | `e6c1c72` | 3 new / 3 assertions |
| #94 | CF-3: Egress and model-boundary enforcement | `7ad24d9` | 5 new / 7 assertions |
| #95 | CF-4: Explicit declassification only | `e36bf45` | 4 new / 6 assertions |
| #96 | DP-12: Pack trust anchor, review & revocation | `571eb53` | 7 new / 7 assertions |
| #97 | DP-13: Pack provenance & supply-chain audit | `e5ed170` | 3 new / 6 assertions |

All have evidence comments posted from body files. Parent #91 closed with evidence.

## Verification

- Full suite: `{:test 474, :pass 1330, :fail 0, :error 0}` (~8s)
- clj-kondo: 0 errors (pre-existing warnings only)
- #63 confirmed closed on GitHub

## Decision log

| Decision | Choice |
|---|---|
| #63 provider recommendation | DeepSeek works; NVIDIA does not |
| Stage 6 approach | One slice per ticket, TDD red→green, evidence comment per ticket from body file |
| CF/CF-4 config defaults | nil (fail closed when unconfigured) |
| CF-3 threshold comparison | Strict `>` (INTERNAL at threshold not blocked) |
