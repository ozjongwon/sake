CF-4: Explicit declassification only — landed.

What landed
- `cfg/declassification-fn` config option in `moca.config` (default nil) — an
  approved deterministic redaction declassifier (§CF-4 [P3]). When nil, no
  declassification is permitted.
- `moca.sensitivity/declassify`: lowers a sensitivity label only through the
  approved declassifier, with synchronous SENSITIVITY_TRANSITION audit
  recording (§EV-3) before the label changes. Returns nil (fail closed) when:
  no declassifier is configured; `to-level` is not strictly lower than
  `from-level` (raising/maintaining is not declassification); the declassifier
  throws; or the audit write fails.
- `:moca.event/SENSITIVITY_TRANSITION` was already a declared critical audit
  event type; `declassify` now actually emits it.

Already covered (no change needed): `:moca.event/SENSITIVITY_TRANSITION` in
event_bus critical-event-types; run_state_test asserts it's covered.

Red → green
- Red: 4 new `cf-4-*` tests failed (`No such var: sensitivity/declassify`).
- Green: `{:test 18, :pass 26, :fail 0, :error 0}` for the sensitivity namespace.
- Full suite: `{:test 464, :pass 1316, :fail 0, :error 0}` (was 460/1309),
  0 failures, 0 errors, ~8s.
- clj-kondo: 0 errors on touched files; only pre-existing warnings.

Tests: test/moca/sensitivity_test.clj (cf-4-declassify-*)
Refs #95

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
