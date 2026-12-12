# ADR-0002: Compaction enforces its target ratio

## Status
Accepted

## Context
`cfg/compaction-target-ratio` (0.35) is declared as "Target utilization ratio
after compaction (§CX-5)", and the `moca.compaction` namespace docstring says
compaction "aims at the target". Nothing read the value: `compact` measured what
survived (`:post-utilization`) and compared it to nothing (issue #71).

A summary that lands above the trigger makes the next turn compact again, and
each compaction invalidates the cached prefix — the per-turn reprefix §CX-5
exists to prevent. The run never exceeds the model window, so §CX-9 never fires:
the failure is quiet rather than loud.

At the time of this decision `moca.compaction/compact` has **no caller under
`src/`**. The contract is being settled before the wiring lands, so no migration
is involved and a new error path breaks nothing.

## Decisions

| Decision | Choice | Rationale |
|---|---|---|
| Behaviour on a missed target | `compact` **fails closed**: `ex-info` with `:type :moca.compaction/TARGET_MISSED` and the measured utilization in `ex-data` | Same reasoning as `check-overflow!`: the run must not continue into a second compaction, and a returned flag is something a caller can forget to read. |
| Retry | **Exactly one** bounded re-summarize, with `:target-chars` added to the summarize request, then check again | A missed target is a summarizer-output problem, and a second attempt can fix it; throwing first would stop a run that one retry would have saved. One, not a loop: an unbounded retry spends the budget chasing a target that may be unreachable. |
| Where the check lives | Inside `compact`, when `:window-chars` is supplied | Makes the docstring's claim true without depending on a caller remembering to call something. |
| Opt-out | None. The structural opt-out is omitting `:window-chars` | A boolean opt-out recreates the "caller can forget" problem and exists only to preserve the quiet loop. A deployment that wants a different target changes the ratio — that is deployment configuration, not call-site policy. |
| Precedence when both apply | **Overflow wins**: `TARGET_MISSED` is raised only when the result is above the target *and* still inside the window | Two errors for one condition would make the louder one unreachable — a target throw inside `compact` would mask §CX-9 and leave the caller's `check-overflow!` path dead. The band the target owns is the one §CX-9 never sees: above the trigger, inside the window, which is precisely #71's quiet per-turn reprefix. |
| Retry scope | The retry runs whenever the measured utilization is above the target, overflow included, and the shorter of the two attempts is the one kept | A shorter summary may bring an overflowing result back under the window, which is strictly better than stopping the run; keeping the shorter attempt means a retry that comes back longer cannot leave the result worse than the first attempt did. |
| Unmeasurable case | No window ⇒ no check and no retry | A ratio you did not measure cannot be enforced, and pretending otherwise would be the same defect one layer down. |
| §CX-9 overflow | Unchanged, still `check-overflow!` at the caller | Out of scope for #71. The asymmetry is deliberate and recorded here so it is not read as an oversight: the target is new behaviour this ADR owns; changing overflow handling is a separate decision. |

## Consequences
- `compact` gains a throw. It has no caller yet; once wired, a compaction that
  cannot reach the target stops the run with a distinguishable `:type` instead of
  looping quietly.
- `:post-utilization` now has two owners — the target checked inside `compact`,
  the model limit checked by the caller. Documented, because the split is a
  design choice rather than an accident.
- The summarize request gains `:target-chars`. A summarizer that ignores it is
  still correct, only less likely to hit the target.
- The default summarizer is deterministic, so both the met and the missed paths
  are pinnable in tests without a model.
- The result gains `:summarize-attempts` (1 or 2), so a caller can see that a
  retry happened without inferring it from timing.

## Reviewed by
ECA (implementation partner)
