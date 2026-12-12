DP-12: Pack trust anchor, review & revocation — landed.

What landed
- `cfg/pack-trust-mode` config option (§DP-12 [P3]): `:internal_only` (default)
  or `:signed_org_or_verified_external`. In signed mode, packs MUST carry a
  verified signature from an approved trust anchor and a documented
  security/review attestation.
- `cfg/trust-anchor` (default nil): approved trust anchor for signature
  verification in signed mode.
- `cfg/review-attestations` (default {}): per-pack security/review
  attestations required in signed mode.
- `cfg/revoked-packs` (default #{}): set of revoked pack identifiers.
- `cfg/pack-revocation-check-ttl-s` (default 60): cache TTL for revocation
  checks.
- `moca.pack-registry/load!`: in signed mode, verifies pack signature against
  `cfg/trust-anchor`, checks review attestation, and refuses revoked packs.
- `moca.pack-registry/check-revocation` (new): iterates loaded packs, emits
  synchronous `pack_revoked` audit event (§EV-3) for any revoked pack, and
  throws to abort in-flight runs.

Already covered (no change needed): `:moca.event/PACK_REVOKED` was already a
declared critical audit event type in `audit.clj` and `event_bus.clj`; `PACK_REVOKED`
is in `bus/event-types` and `audit/critical-event-types`.

Red → green
- Red: 7 new `dp-12-*` tests failed to compile (`No such var:
  moca.config/pack-trust-mode`, etc.).
- Green: `{:test 25, :pass 28, :fail 0, :error 0}` for the pack-registry
  namespace (was 18 tests / 21 assertions).
- Full suite: `{:test 471, :pass 1324, :fail 0, :error 0}` (was 464/1316),
  0 failures, 0 errors, ~9s.
- clj-kondo: 0 errors on touched files.

Tests: test/moca/pack_registry_test.clj (dp-12-*)
Refs #96

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
