(ns sake.types-test
  (:require [clojure.test :as t]
            [sake.types :as types]))

(t/deftest derived-sensitivity-returns-highest-input
  (t/testing "§CF-2 monotonic sensitivity: derived item takes max of inputs"
    (t/is (= :sake.sensitivity/RESTRICTED_PHI_PII
             (types/derived-sensitivity :sake.sensitivity/PUBLIC
                                        :sake.sensitivity/INTERNAL
                                        :sake.sensitivity/RESTRICTED_PHI_PII)))
    (t/is (= :sake.sensitivity/INTERNAL
             (types/derived-sensitivity :sake.sensitivity/PUBLIC
                                        :sake.sensitivity/INTERNAL)))
    (t/is (= :sake.sensitivity/CONFIDENTIAL
             (types/derived-sensitivity :sake.sensitivity/CONFIDENTIAL)))))

(t/deftest sensitivity-rank-orders-levels
  (t/testing "sensitivity levels have ordinal rank for comparison"
    (t/is (< (types/sensitivity-rank :sake.sensitivity/PUBLIC)
             (types/sensitivity-rank :sake.sensitivity/INTERNAL)
             (types/sensitivity-rank :sake.sensitivity/CONFIDENTIAL)
             (types/sensitivity-rank :sake.sensitivity/RESTRICTED_PHI_PII)))))

(t/deftest context-item-defaults-sensitivity-to-internal
  (t/testing "new items default sensitivity to INTERNAL (Stage 6 adds enforcement without schema churn)"
    (let [item (types/context-item :id "i1" :role :user :content "hello"
                                   :trust :sake.trust/USER
                                   :provenance (types/provenance))]
      (t/is (= :sake.sensitivity/INTERNAL (:sensitivity item))))))

(t/deftest taint-union-is-monotonic-union-of-sources
  (t/testing "§TF-3 derived item taint is union of all source taints"
    (t/is (= #{:r1 :r2 :r3} (types/taint-union #{:r1 :r2} #{:r2 :r3})))
    (t/is (= #{:r1} (types/taint-union #{:r1})))
    (t/is (= #{} (types/taint-union)))))
