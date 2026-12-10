(ns moca.types-test
  (:require [clojure.test :as t]
            [moca.types :as types]))

(t/deftest sensitivity-max-returns-highest
  (t/testing "§CF-2 monotonic sensitivity: max of inputs"
    (t/is (= :RESTRICTED_PHI_PII (types/derived-sensitivity :PUBLIC :INTERNAL :RESTRICTED_PHI_PII)))
    (t/is (= :INTERNAL (types/derived-sensitivity :PUBLIC :INTERNAL)))
    (t/is (= :CONFIDENTIAL (types/derived-sensitivity :CONFIDENTIAL)))))

(t/deftest sensitivity-rank-orders-levels
  (t/testing "sensitivity levels are ordered PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII"
    (t/is (< (types/sensitivity-rank :PUBLIC)
             (types/sensitivity-rank :INTERNAL)
             (types/sensitivity-rank :CONFIDENTIAL)
             (types/sensitivity-rank :RESTRICTED_PHI_PII)))))

(t/deftest context-item-carries-trust-taint-provenance-sensitivity
  (t/testing "§CX-1 every item carries trust, taint, provenance, sensitivity"
    (let [prov (types/provenance :source_type :user :source_id "s1" :principal "p1"
                                 :tenant "t1" :retrieved_at 1 :content_hash "h1"
                                 :derived_from [] :policy_version "v1")
          item (types/context-item :id "i1" :role :user :content "hello"
                                   :trust :UNTRUSTED :taint_sources #{:r1}
                                   :provenance prov :sensitivity :INTERNAL)]
      (t/is (= :UNTRUSTED (:trust item)))
      (t/is (= #{:r1} (:taint_sources item)))
      (t/is (= prov (:provenance item)))
      (t/is (= :INTERNAL (:sensitivity item))))))

(t/deftest context-item-defaults-sensitivity-to-internal
  (t/testing "default sensitivity is INTERNAL so Stage 6 enforcement adds no schema churn"
    (let [item (types/context-item :id "i1" :role :user :content "hello"
                                   :trust :USER :provenance (types/provenance))]
      (t/is (= :INTERNAL (:sensitivity item))))))

(t/deftest taint-union-is-monotonic
  (t/testing "§TF-3 derived item taint is union of sources"
    (t/is (= #{:r1 :r2 :r3} (types/taint-union #{:r1 :r2} #{:r2 :r3})))))

(t/deftest decision-outcomes-are-allow-ask-deny
  (t/testing "§PM-1 outcomes are Allow / Ask / Deny"
    (t/is (= :ALLOW (:effect (types/decision :effect :ALLOW))))
    (t/is (= :ASK (:effect (types/decision :effect :ASK))))
    (t/is (= :DENY (:effect (types/decision :effect :DENY))))))

(t/deftest run-state-holds-run-id-and-mode
  (t/testing "RunState carries run_id, principal, tenant, mode, status"
    (let [rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING)]
      (t/is (= "r1" (:run_id rs)))
      (t/is (= :Edit (:mode rs)))
      (t/is (= :RUNNING (:status rs))))))
