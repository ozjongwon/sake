(ns sake.config
  "Configuration defaults for the Agent Harness (§9 of docs/ARCHITECTURE.md).
   All values are configurable via the harness config map; these are the
   defaults used when no config override is supplied."
  )

;; ---- Output pipeline limits (OF-3) ----

(def max-output-size
  "Maximum size of tool output content before offload/truncation (§OF-3)."
  10000)

(def preview-head-chars
  "Number of characters kept from the head of truncated output (§OF-3)."
  4000)

(def preview-tail-chars
  "Number of characters kept from the tail of truncated output (§OF-3)."
  4000)

(def max-output-depth
  "How deeply a tool result may nest before it is withheld (§TB-4).

   Depth is a denial-of-service bound and a parsing bound at once: a result
   nested deeper than any consumer expects is a result nothing here can reason
   about, and withholding it is the only answer that does not hand the structure
   on anyway."
  32)

;; ---- Context limits (CX-4) ----

(def truncation-marker
  "What stands in for removed content when a value is truncated (§OF-3, §CX-4).

   Shared rather than repeated: a model reading a request sees one marker, and a
   test that counts characters can count this."
  "...")

(def max-external-content-chars
  "Maximum length for external (UNTRUSTED) content blocks in context (§CX-4)."
  2000)

;; ---- Context providers (DP-5) ----

(def context-provider-timeout-ms
  "Time budget for one context provider (§DP-5; §9 table). A provider that
   exceeds it is stopped, and a `required_for_safety` one fails the run closed."
  500)

(def context-provider-max-chars
  "Maximum characters of one provider tail block (§DP-5; §9 table)."
  2000)

;; ---- Sandbox limits (SB-4) ----

(def sandbox-read-buffer-size
  "Buffer size for reading streams inside the sandbox (§SB-4)."
  4096)

(def sandbox-timeout-ms
  "Default timeout for sandboxed tool execution (§SB-4)."
  30000)

;; ---- Compaction thresholds (CX-5) ----

(def compaction-trigger-ratio
  "Utilization threshold that triggers compaction (§CX-5)."
  0.85)

(def compaction-target-ratio
  "Target utilization ratio after compaction (§CX-5)."
  0.35)

(def window-chars
  "The model window in characters (§CX-5).

   The deployment supplies this: it is the size of the context window the
   harness measures utilization against. Without it, compaction cannot measure
   whether a summary fits, and both §CX-9 and the target ratio are left
   unenforced."
  12000)

;; ---- Checkpoints (CK-1, CK-7, CK-8) ----

(def checkpoint-ttl-ms
  "Checkpoint lifetime. Resolved to an absolute `expires-at` at mint (§CK-8)."
  600000)

(def checkpoint-clock-skew-ms
  "Maximum tolerated clock skew between mint and verify (§CK-7)."
  30000)

;; ---- Hooks and pack code (EV-1, EV-5, DP-9) ----

(def supervised-max-threads
  "Ceiling on concurrent threads for time-limited untrusted work (§EV-5, §DP-9).

   A bound, not a throughput setting: every call site runs one hook, analyzer or
   provider at a time, so this exists to stop leaked threads accumulating, not to
   tune parallelism. Work past the ceiling is refused rather than queued."
  8)

(def interceptor-timeout-ms
  "Time budget for one pre_tool_use interceptor (§EV-1: time-limited). A
   security-category interceptor that exceeds it fails closed."
  250)

(def analyzer-timeout-ms
  "Time budget for one pack policy analyzer (§DP-7). An analyzer that exceeds
   it fails closed."
  500)

;; ---- Sub-agents (SA-1–SA-8, DP-11) ----

(def subagent-max-depth
  "Maximum delegation depth for sub-agents (§SA-4, §9).

   A bound, not a target: nesting past this is refused rather than allowed to
   recurse. Default 1 means a run's tools may spawn sub-agents, but those
   sub-agents may not spawn their own."
  1)

;; ---- Memory (§MM-4, §MM-6) ----

(def default-sensitivity
  "Sensitivity label for a memory record written without one (§MM-4, §CF-2).

   The only MM-4 field with a default: unlabelled internal data is INTERNAL.
   Owner, tenant, provenance, expiry and deletion status are refused when
   absent rather than guessed — a default would silently file a record under
   someone else's principal or turn a forgotten expiry into a record that
   never dies."
  :sake.sensitivity/INTERNAL)

;; ---- Sensitivity classification (CF-1) ----

(def classifier
  "Approved sensitivity classifier (§CF-1).

   A fn from content to a sensitivity label, assigned at ingestion by trusted
   harness code or authorized data-source metadata. When nil, no classifier is
   configured and ingestion falls back to `default-sensitivity`. A classifier
   that throws fails closed: `sensitivity/classify` returns nil and the
   default applies."
  nil)

;; ---- Sensitivity egress (CF-3) ----

(def external-max-sensitivity
  "Maximum sensitivity allowed to leave the harness (§CF-3).

   Items at or above this label destined for external models, external sinks
   (EXTERNAL_EFFECT), unapproved sub-agents, or non-compliant log/offload
   targets are Deny'd, Ask-escalated with sensitivity disclosure (PM-4), or
   scrubbed before transfer. Default INTERNAL means anything above PUBLIC
   requires explicit handling at the egress boundary."
  :sake.sensitivity/INTERNAL)

;; ---- Sensitivity declassification (CF-4) ----

(def declassification-fn
  "Approved sensitivity declassifier (§CF-4).

   A fn from content to redacted content, applied only when lowering a
   sensitivity label. Must be deterministic/approved redaction code — never an
   LLM summary. When nil, no declassification is permitted: `sensitivity/declassify`
   returns nil and the label stays unchanged."
  nil)

;; ---- Pack trust & revocation (DP-12) ----

(def pack-trust-mode
  "Pack trust mode (§DP-12).

   `internal_only` (default): packs load from the deployment's own reviewed
   configuration; no external trust anchor or signature is required.

   `signed_org_or_verified_external`: packs MUST carry a verified signature
   from an approved trust anchor and a documented security/review attestation
   before loading. Revoked packs are blocked at load and checked periodically
   (`pack-revocation-check-ttl-s`)."
  :internal_only)

(def trust-anchor
  "Approved trust anchor for pack signature verification (§DP-12).

   In `signed_org_or_verified_external` mode, pack signatures are verified
   against this anchor. When nil in that mode, every external pack is refused."
  nil)

(def review-attestations
  "Documented security/review attestations per pack id (§DP-12).

   A map from pack id to attestation data (e.g. {:review-id \"R-1\" :approved
   true}). In `signed_org_or_verified_external` mode, a pack without a
   valid attestation is refused at load."
  {})

(def revoked-packs
  "Set of revoked pack identifiers (§DP-12).

   Packs in this set are refused at load and, if already loaded, trigger
   `pack_revoked` and abort in-flight runs when detected by the revocation
   checker."
  #{})

(def pack-revocation-check-ttl-s
  "Cache TTL for CRL/OCSP/revocation list checks (§DP-12).

   How long a revocation check result is cached before being re-checked."
  60)

(def memory-sliding-ttl-ms
  "How long a memory record survives since it was last retrieved (§MM-6).

   Refreshed by retrieval, so a record in use stays in use."
  (* 90 24 3600 1000))

(def memory-absolute-max-age-ms
  "The ceiling a sliding TTL never extends (§MM-6).

   Counted from creation and refreshed by nothing: a record fetched every day
   would otherwise keep itself alive forever, which is the poisoning path the
   requirement names. Past it the record is forced into re-validation rather
   than returned as fresh."
  (* 365 24 3600 1000))

(def memory-min-relevance
  "The score below which a record is not worth surfacing (§MM-6).

   A floor, not a ranking: scores come from the store's relevance seam, and a
   store with no seam has no score to compare, so it applies no floor rather
   than inventing a judgement."
  0.70)

(def memory-similarity-threshold
  "Similarity threshold for computed dedup identity (§MM-5, #79).

   When a write carries no `:dedup-key`, the store scores the incoming record
   against the live records in its own tenant/owner/resource scope. A score at
   or above this threshold means the two records state the same fact and the
   write merges into the existing record instead of creating a new one.

   The threshold is a similarity bound, not a relevance floor: two records can
   be similar enough to be the same fact yet still score below the relevance
   floor for a particular lookup."
  0.85)

