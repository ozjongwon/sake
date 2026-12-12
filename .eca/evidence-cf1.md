CF-1: Sensitivity classification pipeline — landed.

What landed
- `moca.sensitivity/classify`: delegates to `cfg/classifier` at ingestion; returns
  nil when no classifier is configured or when the classifier throws (fail closed);
  refuses labels `sensitivity/rank` cannot order.
- `cfg/classifier` config option (default nil) in `moca.config`.
- Wired into three ingestion points:
  - `moca.context-manager/make-context-item`: explicit sensitivity wins, then
    classifier, then INTERNAL default (§CX-1).
  - `moca.memory/write!` via `effective-sensitivity`: explicit label, then
    classifier, then `cfg/default-sensitivity` (MM-4).
  - `moca.tools/execute-and-pipeline` label stage: classifier output, then the
    tool result's label, then INTERNAL (§TL-2, §OF-1).

Red → green
- Red: new `test/moca/sensitivity_test.clj` failed to compile (`No such var:
  sensitivity/classify`).
- Green: `{:test 11, :pass 16, :fail 0, :error 0}` for the new namespace.
- Full suite: `{:test 452, :pass 1299, :fail 0, :error 0}` (was 441/1283),
  0 failures, 0 errors, ~9s.
- clj-kondo: 0 errors on touched files; only pre-existing warnings.

Tests: test/moca/sensitivity_test.clj (cf-1-classify-*, cf-1-context-item-*,
cf-1-memory-write-*, cf-1-tool-output-*)
Refs #92

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
