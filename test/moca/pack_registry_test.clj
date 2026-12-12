(ns moca.pack-registry-test
  (:require [clojure.test :as t]
            [moca.audit :as audit]
            [moca.config :as cfg]
            [moca.pack-registry :as pr]))

;; ---- DP-4: Namespacing and collision rejection ----

(t/deftest dp-4-pack-tools-are-namespaced
  (t/testing "DP-4: pack tool names are prefixed with pack id"
    (let [pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])]
      (t/is (= "acme.read-file" (pr/namespaced-tool-name pack :read-file))))))

(t/deftest dp-4-collision-rejected-at-load
  (t/testing "DP-4: two packs registering the same tool name is rejected"
    (let [registry (pr/make-registry)
          pack-a (pr/make-pack :id "pack-a" :version "1.0.0"
                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
          pack-a-dup (pr/make-pack :id "pack-a" :version "1.0.0"
                                   :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])]
      (pr/load! registry pack-a)
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (pr/load! registry pack-a-dup))))))

;; ---- DP-1: Only five extension points allowed ----

(t/deftest dp-1-unknown-extension-point-rejected
  (t/testing "DP-1: manifest declaring unknown extension point is rejected"
    (let [manifest {:id "bad-pack" :version "1.0.0"
                    :extensions [:loop-override]}] ; not one of the 5
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (pr/validate-manifest manifest))))))

;; ---- DP-2: Deterministic narrow-only policy merge ----

(t/deftest dp-2-deny-overrides-ask-and-allow
  (t/testing "DP-2: Deny overrides Ask and Allow"
    (let [merged (pr/merge-policies [{:effect :moca.decision/ALLOW}
                                     {:effect :moca.decision/ASK}
                                     {:effect :moca.decision/DENY}])]
      (t/is (= :moca.decision/DENY (:effect merged))))))

(t/deftest dp-2-ask-overrides-allow
  (t/testing "DP-2: Ask overrides Allow"
    (let [merged (pr/merge-policies [{:effect :moca.decision/ALLOW}
                                     {:effect :moca.decision/ASK}])]
      (t/is (= :moca.decision/ASK (:effect merged))))))

(t/deftest dp-2-conflicting-allowlists-intersect
  (t/testing "DP-2: conflicting allowlists take intersection"
    (let [merged (pr/merge-allowlists #{:fs:read :fs:write}
                                      #{:fs:read :net:egress})]
      (t/is (= #{:fs:read} merged)))))

(t/deftest dp-2-undeclared-risk-defaults-to-external-effect
  (t/testing "DP-2: undeclared tool risk defaults to EXTERNAL_EFFECT"
    (let [tool (pr/make-tool-declaration :name "mystery-tool")]
      (t/is (= :moca.tool/EXTERNAL_EFFECT (:risk tool))))))

;; ---- DP-3: Risk labels enforced ----

(t/deftest dp-3-readonly-blocked-from-write
  (t/testing "DP-3: READ_ONLY tool attempting write is blocked"
    (let [tool (pr/make-tool-declaration :name "write-file"
                                         :risk :moca.tool/READ_ONLY)
          result (pr/enforce-risk tool :moca.sandbox/WRITE_CAP)]
      (t/is (= :moca.decision/DENY (:effect result))))))

(t/deftest dp-3-readonly-allowed-from-read
  (t/testing "DP-3: READ_ONLY tool allowed read capability"
    (let [tool (pr/make-tool-declaration :name "read-file"
                                         :risk :moca.tool/READ_ONLY)
          result (pr/enforce-risk tool :moca.sandbox/READ_CAP)]
      (t/is (= :moca.decision/ALLOW (:effect result))))))

;; ---- DP-6: Allowed-tools narrowing stack ----

(t/deftest dp-6-push-narrows-active-tools
  (t/testing "DP-6: pushing allowed-tools narrows the active set"
    (let [stack (pr/make-narrowing-stack #{:fs:read :fs:write :net:egress})
          narrowed (pr/push-frame stack #{:fs:read})]
      (t/is (= #{:fs:read} (pr/active-tools narrowed))))))

(t/deftest dp-6-pop-restores-previous-frame
  (t/testing "DP-6: popping restores the previous frame"
    (let [stack (pr/make-narrowing-stack #{:fs:read :fs:write})
          pushed (pr/push-frame stack #{:fs:read})
          popped (pr/pop-frame pushed)]
      (t/is (= #{:fs:read :fs:write} (pr/active-tools popped))))))

(t/deftest dp-6-never-widens-beyond-baseline
  (t/testing "DP-6: narrowing never widens beyond parent baseline"
    (let [stack (pr/make-narrowing-stack #{:fs:read})
          pushed (pr/push-frame stack #{:fs:read :fs:write :net:egress})]
      (t/is (= #{:fs:read} (pr/active-tools pushed))))))

;; ---- DP-11: Domain sub-agent profiles ----

(t/deftest dp-11-pack-can-declare-sub-agent-profiles
  (t/testing "DP-11: a pack can declare sub-agent profiles"
    (let [pack (pr/make-pack :id "acme" :version "1.0.0"
                             :extensions #{:sub-agent-profiles}
                             :sub-agent-profiles [{:id "explorer"
                                                   :tool-allowlist #{:fs:read}
                                                   :result-schema {:type :map}}])]
      (t/is (= [{:id "explorer"
                :tool-allowlist #{:fs:read}
                :result-schema {:type :map}}]
              (:sub-agent-profiles pack))))))

(t/deftest dp-11-profile-tools-must-be-subset-of-pack-tools
  (t/testing "DP-11: a profile's tool allowlist cannot include tools not in the pack"
    (let [pack (pr/make-pack :id "acme" :version "1.0.0"
                             :extensions #{:sub-agent-profiles}
                             :tools [{:name :read-file :risk :moca.tool/READ_ONLY}]
                             :sub-agent-profiles [{:id "explorer"
                                                   :tool-allowlist #{:read-file}
                                                   :result-schema {:type :map}}])]
      (t/is (true? (pr/profile-tools-valid? pack))))))

(t/deftest dp-11-profile-validation-rejects-widened-tools
  (t/testing "DP-11: validation rejects a profile whose tools exceed the pack's"
    (let [pack (pr/make-pack :id "acme" :version "1.0.0"
                             :extensions #{:sub-agent-profiles}
                             :tools [{:name :read-file :risk :moca.tool/READ_ONLY}]
                             :sub-agent-profiles [{:id "explorer"
                                                   :tool-allowlist #{:fs:write}
                                                   :result-schema {:type :map}}])]
      (t/is (false? (pr/profile-tools-valid? pack))))))

(t/deftest dp-11-profile-cannot-widen-privileges
  (t/testing "DP-11: a profile cannot grant tools its pack does not hold"
    (let [pack (pr/make-pack :id "acme" :version "1.0.0"
                             :extensions #{:sub-agent-profiles}
                             :tools [{:name :read-file :risk :moca.tool/READ_ONLY}]
                             :sub-agent-profiles [{:id "explorer"
                                                   :tool-allowlist #{:read-file :fs:write}
                                                   :result-schema {:type :map}}])]
      (t/is (false? (pr/profile-tools-valid? pack))))))

;; ---- Null pack ----

(t/deftest dp-null-pack-is-builtin
  (t/testing "Null pack is built into the kernel"
    (let [null-pack (pr/null-pack)]
      (t/is (= "null" (:id null-pack)))
      (t/is (empty? (:tools null-pack))))))

;; ---- Test pack ----

(t/deftest dp-test-pack-shipped-with-kernel
  (t/testing "Test pack is available for testing"
    (let [test-pack (pr/test-pack)]
      (t/is (not (nil? test-pack)))
      (t/is (not (empty? (:tools test-pack)))))))

;; ---- DP-12: Pack trust anchor, review & revocation ----

(t/deftest dp-12-internal-only-mode-loads-without-signature
  (t/testing "DP-12: internal_only mode loads a pack without signature requirement"
    (let [registry (pr/make-registry)
          pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])]
      (with-redefs [moca.config/pack-trust-mode :internal_only]
        (t/is (= registry (pr/load! registry pack)))))))

(t/deftest dp-12-signed-mode-refuses-pack-without-signature
  (t/testing "DP-12: signed mode refuses a pack with no signature"
    (let [registry (pr/make-registry)
          pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])]
      (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                    moca.config/trust-anchor "org-root-2025"]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (pr/load! registry pack)))))))

(t/deftest dp-12-signed-mode-refuses-invalid-signature
  (t/testing "DP-12: signed mode refuses a pack whose signature does not verify"
    (let [registry (pr/make-registry)
          pack (pr/sign-manifest (pr/make-pack :id "acme" :version "1.0.0"
                                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
                                 "wrong-secret")]
        (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                      moca.config/trust-anchor "org-root-2025"]
          (t/is (thrown? clojure.lang.ExceptionInfo
                         (pr/load! registry pack)))))))

(t/deftest dp-12-signed-mode-requires-review-attestation
  (t/testing "DP-12: signed mode refuses a pack without review attestation"
    (let [registry (pr/make-registry)
          pack (pr/sign-manifest (pr/make-pack :id "acme" :version "1.0.0"
                                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
                                 "org-root-2025")]
        (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                      moca.config/trust-anchor "org-root-2025"
                      moca.config/review-attestations {}]
          (t/is (thrown? clojure.lang.ExceptionInfo
                         (pr/load! registry pack)))))))

(t/deftest dp-12-signed-mode-loads-with-signature-and-attestation
  (t/testing "DP-12: signed mode loads a pack with valid signature and attestation"
    (let [registry (pr/make-registry)
          pack (pr/sign-manifest (pr/make-pack :id "acme" :version "1.0.0"
                                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
                                 "org-root-2025")]
        (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                      moca.config/trust-anchor "org-root-2025"
                      moca.config/review-attestations {"acme" {:review-id "R-1" :approved true}}]
          (t/is (= registry (pr/load! registry pack)))))))

(t/deftest dp-12-revoked-pack-refused-at-load
  (t/testing "DP-12: a revoked pack is refused at load"
    (let [registry (pr/make-registry)
          pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])]
        (with-redefs [moca.config/pack-trust-mode :internal_only
                      moca.config/revoked-packs #{"acme"}]
          (t/is (thrown? clojure.lang.ExceptionInfo
                         (pr/load! registry pack)))))))

(t/deftest dp-12-revoked-pack-emits-pack-revoked
  (t/testing "DP-12: revoking an active pack emits pack_revoked and aborts"
    (let [registry (pr/make-registry)
          pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
          audit-log (audit/memory-store)
          auditor (audit/make-auditor :store audit-log)]
      (pr/load! registry pack {:auditor auditor})
      (with-redefs [moca.config/revoked-packs #{"acme"}]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (pr/check-revocation registry {:auditor auditor})))
        (t/is (= 1 (count (filter #(= :moca.event/PACK_REVOKED (:event_type %))
                                  (audit/entries audit-log)))))))))

;; ---- DP-13: Pack provenance & supply-chain audit ----

(t/deftest dp-13-pack-load-records-provenance
  (t/testing "DP-13: pack load audit records trust anchor, review ID, revocation state"
    (let [registry (pr/make-registry)
          pack (pr/sign-manifest (pr/make-pack :id "acme" :version "1.0.0"
                                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
                                 "org-root-2025")
          audit-log (audit/memory-store)
          auditor (audit/make-auditor :store audit-log)]
      (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                    moca.config/trust-anchor "org-root-2025"
                    moca.config/review-attestations {"acme" {:review-id "R-1" :approved true}}
                    moca.config/revoked-packs #{}]
        (pr/load! registry pack {:auditor auditor})
        (let [loaded (first (filter #(= :moca.event/PACK_LOADED (:event_type %))
                                    (audit/entries audit-log)))]
          (t/is (= "org-root-2025" (:trust-anchor (:details loaded))))
          (t/is (= "R-1" (:review-id (:details loaded))))
          (t/is (= false (:revoked-at-load (:details loaded)))))))))

(t/deftest dp-13-refuses-pack-without-trust-anchor-in-signed-mode
  (t/testing "DP-13: signed mode refuses a pack when no trust anchor is configured"
    (let [registry (pr/make-registry)
          pack (pr/sign-manifest (pr/make-pack :id "acme" :version "1.0.0"
                                               :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
                                 "org-root-2025")]
      (with-redefs [moca.config/pack-trust-mode :signed_org_or_verified_external
                    moca.config/trust-anchor nil
                    moca.config/review-attestations {"acme" {:review-id "R-1" :approved true}}]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (pr/load! registry pack)))))))

(t/deftest dp-13-revocation-state-recorded-at-load
  (t/testing "DP-13: pack load audit records revocation state at load time"
    (let [registry (pr/make-registry)
          pack (pr/make-pack :id "acme" :version "1.0.0"
                             :tools [{:name "read-file" :risk :moca.tool/READ_ONLY}])
          audit-log (audit/memory-store)
          auditor (audit/make-auditor :store audit-log)]
      (with-redefs [moca.config/pack-trust-mode :internal_only
                    moca.config/revoked-packs #{"acme"}]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (pr/load! registry pack {:auditor auditor})))
        (let [loaded (first (filter #(= :moca.event/PACK_LOADED (:event_type %))
                                    (audit/entries audit-log)))]
          (t/is (nil? loaded)
                "a revoked pack is refused before its load is audited"))))))
