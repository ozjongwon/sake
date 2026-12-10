# ADR-0001: Stage 1 technical decisions

## Status
Accepted

## Context
Stage 1 of the Agent Harness (Phase P0): core loop, sandbox, baseline taint/guardrails. Per Appendix B of `docs/ARCHITECTURE.md`, Stage 1 delivers safe single-run execution with sandbox, trust/taint/provenance tagging, `fast` guardrails, minimal durable run state, in-process `Ask`, and a basic pack registry & skill narrowing stack.

The spec is language-agnostic; we must choose concrete technology for the Clojure implementation.

## Decisions

| Decision | Choice | Rationale |
|---|---|---|
| Language / runtime | Clojure on JVM (Java 21) | Available toolchain (Clojure CLI 1.12.8, Java 21, Leiningen). Lisp is a good fit for an interpreter-style core loop and data-driven AST/tool schemas. |
| Build / deps | `deps.edn` via Clojure CLI | No Leiningen plugin complexity; standard for Clojure projects; easy to add libraries incrementally. |
| Test framework | `clojure.test` | Built into Clojure, zero extra dependencies. Idiomatic and sufficient for Stage 1 gate tests (T1, T2, T15, T17, T22–T27, T30–T34, T46). Can add `kaocha` later as a runner. |
| Sandbox mechanism | bubblewrap (bwrap) | Provides mount namespace (workspace + scratch only), network namespace (default-deny egress, private/loopback/link-local/IMDS block), UID/GID isolation, cgroup resource limits. Unprivileged-friendly and already installed (v0.9.0). Invoked from Clojure via `ProcessBuilder`. Matches SB-1–SB-5. |
| Durable run state | Filesystem (append-only WAL-style file), behind a replaceable interface | Satisfies CL-4 (commit before `completed`; crash before commit must not yield `completed`). Interface layer (`DurableStore`) allows swapping to SQLite or another store later without touching the Core Loop. |
| Tool scope | File tools (read/write/edit), sandboxed `bash`, read-only typed web search | Contained tools only per G3. No `DESTRUCTIVE` or `EXTERNAL_EFFECT` tools against real systems; tests use fake sinks. |
| Stage shape | Single slice (Stage 1, not split into 1a/1b) | Spec default; the spec permits an internal 1a/1b split later if the stage grows too large. Gate applies to the whole stage. |

## Requirement coverage (Stage 1)
CL-1, CL-2, CL-3, CL-4, CL-5, CL-6, CL-7; CX-1, CX-2, CX-3, CX-4, CX-5, CX-6, CX-7, CX-8, CX-9; TL-1, TL-2, TL-3, TL-5, TL-6, TL-7, TL-8; TB-1, TB-2, TB-3; SB-1, SB-2, SB-3, SB-4, SB-5; GR-1–GR-4; PM-1, PM-2, PM-4; TN-1–TN-5; OB-1, OB-2, OB-3, OB-4; EV-2, EV-4; DP-1, DP-2, DP-3, DP-4, DP-6; TF-1–TF-5; CF-1, CF-2 (tracked, enforced in Stage 6); SM-1; T1, T2, T15, T17, T22, T23, T24, T25, T26, T27, T30, T31, T32, T33, T34, T46.

## Consequences
- All tools run inside bwrap; no host credentials visible to tool processes (TL-5).
- `bash` safety rests on the sandbox, not command-string matching (TL-6).
- The `DurableStore` interface is a seam; Stage 3+ can replace the FS implementation without changing the Core Loop.
- Taint and sensitivity fields exist on all items from day one (default INTERNAL), so Stage 6 enforcement adds no schema churn.

## Reviewed by
ECA (implementation partner)

