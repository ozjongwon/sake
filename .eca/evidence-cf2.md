CF-2: Monotonic sensitivity propagation — landed.

What landed
- `moca.core-loop/process-turn`: when the LLM returns a FINAL_ANSWER, the
  assistant response now carries `:final-response-sensitivity` — the max
  sensitivity of the context items it was derived from (§CF-2). Computed at
  derivation time via `types/derived-sensitivity`; defaults to INTERNAL for
  empty context. Fail-closed: `types/derived-sensitivity` returns nil for
  empty input, which falls back to INTERNAL.
- `cfg/types` require added to `moca.core-loop` for `types/derived-sensitivity`.

Already covered (no change needed): `merge-records` (memory, MM-5), `summary-sensitivity`
(compaction, CX-6/CF-2), sub-agent results (sub_agent, SA-2/CF-2), `types/derived-sensitivity`
and `types/max-sensitivity` utilities — all take max of contributing inputs.

Red → green
- Red: 3 new `cf-2-*` tests failed (`:final-response-sensitivity` was nil).
- Green: `{:test 14, :pass 19, :fail 0, :error 0}` for the sensitivity namespace.
- Full suite: `{:test 455, :pass 1302, :fail 0, :error 0}` (was 452/1299), 0 failures,
  0 errors, ~15s.
- clj-kondo: 0 errors on touched files; only pre-existing warnings.

Tests: test/moca/sensitivity_test.clj (cf-2-final-answer-*)
Refs #93

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
