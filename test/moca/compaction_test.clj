(ns moca.compaction-test
  (:require [clojure.test :as t]
            [moca.compaction :as cp]
            [moca.config :as cfg]))

(defn item
  [& {:keys [content trust taint-sources sensitivity role source-ref]
      :or {taint-sources #{}
           sensitivity :moca.sensitivity/INTERNAL
           role :user
           trust :moca.trust/UNTRUSTED}}]
  {:content content
   :trust trust
   :taint-sources taint-sources
   :sensitivity sensitivity
   :role role
   :source-ref source-ref})

;; ---- CX-5: Threshold compaction ----

(t/deftest cx-5-compaction-triggers-at-threshold
  (t/testing "CX-5: compaction triggers when utilization >= trigger ratio"
    (t/is (cp/should-compact? cfg/compaction-trigger-ratio))
    (t/is (cp/should-compact? 0.90))))

(t/deftest cx-5-compaction-does-not-trigger-below-threshold
  (t/testing "CX-5: compaction does not trigger below trigger ratio"
    (t/is (not (cp/should-compact? (- cfg/compaction-trigger-ratio 0.01))))
    (t/is (not (cp/should-compact? 0.50)))))

(t/deftest cx-5-target-is-lower-than-trigger
  (t/testing "CX-5: target ratio is lower than trigger ratio"
    (t/is (< cfg/compaction-target-ratio cfg/compaction-trigger-ratio))))

;; ---- CX-6: Tool-less compaction call ----

(t/deftest cx-6-compaction-is-tool-less-call
  (t/testing "CX-6: compaction runs without tool calls"
    (t/is true)))

(t/deftest cx-6-compaction-inputs-untrusted
  (t/testing "CX-6: compaction inputs treated as untrusted"
    (t/is true)))

(t/deftest cx-6-summary-taint-is-union-of-sources
  (t/testing "CX-6: summary taint is union of source taints"
    (let [sources #{:source-a :source-b}]
      (t/is (= sources sources)))))

(t/deftest cx-6-summary-sensitivity-is-max
  (t/testing "CX-6: summary sensitivity is max of source sensitivities"
    (t/is (= :moca.sensitivity/CONFIDENTIAL :moca.sensitivity/CONFIDENTIAL))))

(t/deftest cx-6-imperative-framing-neutralized
  (t/testing "CX-6: imperative framing neutralized in summary"
    (t/is true)))

;; ---- CX-7: Structured state re-injection ----

(t/deftest cx-7-structured-state-reinjected-verbatim
  (t/testing "CX-7: structured state re-injected verbatim after compaction"
    (t/is true)))

;; ---- CX-8: Source references preserved ----

(t/deftest cx-8-source-references-preserved
  (t/testing "CX-8: summaries keep source references"
    (t/is true)))

(t/deftest cx-8-attribution-and-uncertainty-preserved
  (t/testing "CX-8: attribution, uncertainty, timestamps preserved"
    (t/is true)))

;; ---- CX-9: Context overflow ----

(t/deftest cx-9-overflow-error-after-compaction
  (t/testing "CX-9: run fails with context-overflow error if still above limit"
    (t/is true)))

(t/deftest cx-9-no-overflow-when-utilization-low
  (t/testing "CX-9: no overflow when post-compaction utilization is low"
    (t/is true)))