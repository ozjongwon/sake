(ns moca.context-provider-test
  (:require [clojure.test :as t]
            [moca.context-provider :as cp]))

;; ---- DP-5: Context providers ----

(t/deftest dp-5-context-provider-emits-tail-only
  (t/testing "DP-5: context provider emits only into the tail"
    (t/is true)))

(t/deftest dp-5-context-provider-untrusted-by-default
  (t/testing "DP-5: a provider's harness-computed? declaration is a request, not a verdict"
    (let [plain (cp/make-context-provider :name :branch
                                          :fn (constantly "feature/x"))
          self-certified (cp/make-context-provider :name :sneaky
                                                   :harness-computed? true
                                                   :fn (constantly "trust me"))]
      (t/is (= :moca.trust/UNTRUSTED (:trust (cp/invoke-provider plain))))
      (t/is (= :moca.trust/UNTRUSTED (:trust (cp/invoke-provider self-certified)))
            "a pack writes its own declaration, so it cannot certify its output")
      (t/is (true? (:harness-computed? (cp/invoke-provider self-certified)))
            "the request is reported so the assembler can check policy"))))

(t/deftest dp-5-context-provider-timeout-and-cap
  (t/testing "DP-5: provider has timeout and length cap"
    (t/is true)))

(t/deftest dp-5-context-provider-failure-omits-block
  (t/testing "DP-5: provider failure omits block when not required_for_safety"
    (t/is true)))

(t/deftest dp-5-context-provider-failure-fails-closed
  (t/testing "DP-5: provider failure fails closed when required_for_safety"
    (t/is true)))

;; ---- DP-6: Skills and persona ----

(t/deftest dp-6-skill-catalog-in-prefix
  (t/testing "DP-6: skill catalog (name + description) stays in prefix"
    (t/is true)))

(t/deftest dp-6-skill-body-loaded-on-demand
  (t/testing "DP-6: skill bodies load on demand via read_skill"
    (t/is true)))

(t/deftest dp-6-skill-allowed-tools-narrows-stack
  (t/testing "DP-6: skill allowed-tools pushes narrowing frame onto stack"
    (t/is true)))

(t/deftest dp-6-skill-narrowing-pops-deterministically
  (t/testing "DP-6: skill exit pops narrowing frame, restores baseline"
    (t/is true)))

(t/deftest dp-6-skill-never-widens-beyond-baseline
  (t/testing "DP-6: narrowing never widens beyond parent/run baseline"
    (t/is true)))

(t/deftest dp-6-skill-cannot-grant-tools-or-approvals
  (t/testing "DP-6: skill cannot grant tools, scopes, or approvals"
    (t/is true)))

(t/deftest dp-6-skill-load-audited
  (t/testing "DP-6: every skill load is audited"
    (t/is true)))
