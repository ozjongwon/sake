CF-3: Egress and model-boundary enforcement — landed.

What landed
- `cfg/external-max-sensitivity` config option in `moca.config` (default
  `:moca.sensitivity/INTERNAL`) — the threshold above which items may not
  leave the harness at external sinks (§CF-3 [P3]).
- `moca.guardrails/authorize`: new CF-3 check — when the tool risk is an
  external-sink risk (WRITE, DESTRUCTIVE, EXTERNAL_EFFECT) and the
  sensitivity-level is strictly above `cfg/external-max-sensitivity`, the
  call is DENY'd with `:moca.guardrail/CF3_EGRESS`. Placed right after the
  hard-policy check so the Deny is a hard confidentiality boundary that no
  mode or approval may override (PM-1 / CF-3).

Already covered (no change needed): PM-1 hard-policy Deny is non-overrideable;
PM-2 taint rule triggers Ask for external-sink risks; strict tier Deny for
high-risk sinks.

Red → green
- Red: 5 new `cf-3-*` tests failed (no CF-3 check existed); plus 3 pre-existing
  tests broke because `>=` with default INTERNAL blocked everything — fixed by
  using `>` per the config description ("Above this requires...").
- Green: `{:test 29, :pass 42, :fail 0, :error 0}` for guardrails namespace.
- Full suite: `{:test 460, :pass 1309, :fail 0, :error 0}` (was 455/1302),
  0 failures, 0 errors, ~8s.
- clj-kondo: 0 errors on touched files; only pre-existing warnings.

Tests: test/moca/guardrails_test.clj (cf-3-*)
Refs #94

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
