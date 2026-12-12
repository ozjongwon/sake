# Moca

Clojure agent harness: wraps an LLM in a
sandboxed agent with trust/taint/provenance tagging, guardrails, permissions,
durability, and domain extension via Domain Packs. Clojure CLI 1.12.8, Java 21.

### Repo/Issue tracker

Issues live in GitHub Issues for `ozjongwon/moca`, managed with the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Five canonical triage roles mapped 1:1 to label strings. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context layout: one `GLOSSARY.md` plus `docs/adr/` at the repo root. See `docs/agents/domain.md`.

## How we work

- Open tickets first.
- TDD: red before green, one slice at a time. Mutation-check subtle assertions.
- While iterating, run only the target namespace. Run `clj-kondo` before tests.
- Stop after two consecutive failures on the same target and report.
- Clojure edits: no `python3`, `sed -i` or line slicing. Read the whole form and
  replace it in one edit (the paren auto-fixer breaks partial edits).
- Share test helpers so each `deftest` shows only its delta.
- Reviews of Clojure code use the `clojure-reviewer` subagent.
- Fail closed: new `cfg/*` options default to nil/off when unconfigured.
- Commits: imperative subject, why-focused body, red-first/mutation evidence,
  `Tests:` line, `Refs #N` or `Closes #N` (this auto-closes on push), ECA trailer.
- Each closed ticket gets an evidence comment posted from a body file.

## Gotchas

- Shell runs inside bwrap: `/`, `/proc`, `/dev` read-only; repo, `/tmp`, `~/.m2`,
  `~/.gitlibs`, `~/.clojure` bound in. Network and other host paths fail.
- `gh`: never put backticks in a double-quoted string and never use heredocs in the
  `sh -c` wrapper. Write the body to a file and use `--body-file`.
  `gh issue view` fails (Projects-classic GraphQL): use
  `gh api repos/ozjongwon/moca/issues/<n> --jq ...`.
- Misnested but balanced parens compile. Watch the reported test count.
- `(t/is (= a b "message"))` compares three values; the message is `is`'s last arg.
- Evals: DeepSeek (`deepseek-chat`) at 30 s spacing works; NVIDIA hits content-safety
  and rate limits.

## Handoffs

`HANDOFF.md` (repo root) holds only current state: first actions, unpublished or
unverified work, tickets, next steps, open risks. Durable facts go in this file, not there.
Skills: `handoff-create`, `handoff-resume`.

## Key files
<!-- Keep to the top ~10 and the architecture doc. The full table is in HANDOFF.md today. -->
See `docs/ARCHITECTURE.md` (Appendix B: stage plan, Appendix C: traceability) and
`src/moca/` (`core_loop.clj`, `guardrails.clj`, `dispatcher.clj`, `tools.clj`,
`config.clj`, `pack_registry.clj`).
