Stage 6: confidentiality (CF-1–CF-4) and external pack trust (DP-12–DP-13) — complete.

All sub-tickets landed, committed, and pushed to origin/main:

- #92 CF-1: Sensitivity classification pipeline — commit 9a70ecd
- #93 CF-2: Monotonic sensitivity propagation — commit e6c1c72
- #94 CF-3: Egress and model-boundary enforcement — commit 7ad24d9
- #95 CF-4: Explicit declassification only — commit e36bf45
- #96 DP-12: Pack trust anchor, review & revocation — commit 571eb53
- #97 DP-13: Pack provenance & supply-chain audit — commit e5ed170

Verification:
- Full suite: {:test 474, :pass 1330, :fail 0, :error 0} (~8s), 0 failures, 0 errors
- clj-kondo: 0 errors on all touched files

DoD met per docs/ARCHITECTURE.md §Stage 6:
- RESTRICTED_PHI_PII blocked from external sinks unless declassified (CF-3)
- Sensitivity labels propagate monotonically through summaries and sub-agent reports (CF-2)
- External packs without valid trust anchors refused at load; revoked packs abort in-flight runs (DP-12, DP-13)
- T41–T45 pass

Evidence comments posted on each sub-ticket from body files.

🤖 Generated with [ECA](https://eca.dev)

Co-Authored-By: eca-agent <git@eca.dev>
EOF
echo "=== body written ==="
