DP-13: Pack provenance & supply-chain audit — landed.

What landed
- `moca.pack-registry/load!` now records pack provenance in the `PACK_LOADED`
  audit event (§DP-13 [P3]): `:trust-anchor` (which anchor verified the
  signature), `:review-id` (from the review attestation), and `:revoked-at-load`
  (whether the pack was already revoked at load time). Every loaded pack
  version, trust anchor, review ID, and revocation state is now auditable.
- `moca.pack-registry/load!` in `signed_org_or_verified_external` mode now
  refuses a pack when `cfg/trust-anchor` is nil (missing trust anchor), with
  `:type :missing-trust-anchor`, before attempting signature verification.
- `moca.pack-registry/audit-load!` extended to include provenance fields in the
  audit record details map.

Already covered (no change needed): `:moca.event/PACK_REVOKED` was already a
declared critical audit event type; `:moca.event/PACK_LOADED` was already in
`bus/event-types` and `audit/critical-event-types`; `verify-manifest-signature`
was already implemented for internal signing (G7).

Red → green
- Red: 3 new `dp-13-*` tests failed (`trust-anchor`/`review-id`/`revoked-at-load`
  were nil in audit details; nil trust anchor threw `IllegalArgumentException`
  instead of `ExceptionInfo`).
- Green: `{:test 28, :pass 34, :fail 0, :error 0}` for the pack-registry
  namespace (was 25/28).
- Full suite: `{:test 474, :pass 1330, :fail 0, :error 0}` (was 471/1324),
  0 failures, 0 errors, ~8s.
- clj-kondo: 0 errors on touched files.

Tests: test/moca/pack_registry_test.clj (dp-13-*)
Refs #97

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
