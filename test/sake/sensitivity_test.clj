(ns sake.sensitivity-test
  "CF-1 [P3] and CF-2 [P3]: CF-1 assigns sensitivity labels at ingestion via
   classifiers; CF-2 propagates the max sensitivity of contributing inputs to
   derived artifacts at derivation time (§CF-1, §CF-2 of docs/ARCHITECTURE.md,
   Stage 6 items 1-2)."
  (:require [clojure.test :as t]
            [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.context-manager :as cm]
            [sake.core-loop :as loop]
            [sake.memory :as mem]
            [sake.sensitivity :as sensitivity]
            [sake.tools :as tools]
            [sake.types :as types]))

;; ---- Fixtures ----

(def ^:private t0 1700000000000)
(def ^:private a-year-ms (* 365 24 3600 1000))

(defn- record
  "A complete memory record (MM-4), unless overridden."
  [& {:as overrides}]
  (merge {:content "alice prefers email over phone"
          :owner "alice"
          :tenant "tenant-a"
          :resource "patient/1"
          :provenance (types/provenance :source-type :user-stated
                                        :source-id "msg-1"
                                        :principal "alice"
                                        :tenant "tenant-a")
          :sensitivity :sake.sensitivity/INTERNAL
          :review-at (+ t0 a-year-ms)}
         overrides))

(defn- auditor
  "An auditor over an in-memory audit store, on the fixture clock."
  ([] (auditor (audit/memory-store)))
  ([audit-store]
   (audit/make-auditor :store audit-store :clock (constantly t0))))

(defn- approval-for
  "A remembered approval covering a write of `r`, as a caller's decision path
   would hold it (§PM-5)."
  [r & {:as overrides}]
  (merge (mem/required-approval r) {:expires-at (+ t0 60000)} overrides))

(defn- make-writing-tool
  "A tool whose execute-fn returns the given content, for testing the output
   pipeline's labeling stage."
  [content]
  (tools/write-file-tool :write-file
                         :schema {:type :object
                                  :properties {:path {:type :string}
                                               :content {:type :string}}
                                  :required #{:path :content}
                                  :additional-properties false}
                         :risk :sake.tool/WRITE
                         :operation :write
                         :scopes #{[:write :*]}
                         :timeout-ms 1000
                         :idempotency-support :full
                         :execute-fn (fn [_] {:status :succeeded
                                              :content content})))

;; ---- CF-1: classify seam ----

(t/deftest cf-1-classify-returns-nil-when-no-classifier
  (t/testing "with no classifier configured, classify returns nil"
    (t/is (nil? (sensitivity/classify "any content")))))

(t/deftest cf-1-classify-delegates-to-configured-classifier
  (t/testing "classify delegates to cfg/classifier when present"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/CONFIDENTIAL)]
      (t/is (= :sake.sensitivity/CONFIDENTIAL
               (sensitivity/classify "some content"))))))

(t/deftest cf-1-classify-fails-closed-when-classifier-throws
  (t/testing "a throwing classifier yields nil rather than poisoning ingestion"
    (with-redefs [cfg/classifier (fn [c] (throw (ex-info "boom" {})))]
      (t/is (nil? (sensitivity/classify "some content"))))))

;; ---- Context item ingestion (CX-1) ----

(t/deftest cf-1-context-item-uses-classifier-when-unlabelled
  (t/testing "an item without explicit sensitivity gets the classifier's label"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/RESTRICTED_PHI_PII)]
      (let [item (cm/make-context-item
                  {:content "PHI note"
                   :role :user
                   :trust :sake.trust/UNTRUSTED
                   :provenance {:source-type :ingest}})]
        (t/is (= :sake.sensitivity/RESTRICTED_PHI_PII (:sensitivity item)))))))

(t/deftest cf-1-context-item-explicit-sensitivity-wins-over-classifier
  (t/testing "an explicitly passed sensitivity is not overridden by the classifier"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/PUBLIC)]
      (let [item (cm/make-context-item
                  {:content "anything"
                   :role :user
                   :trust :sake.trust/UNTRUSTED
                   :provenance {}
                   :sensitivity :sake.sensitivity/CONFIDENTIAL})]
        (t/is (= :sake.sensitivity/CONFIDENTIAL (:sensitivity item)))))))

(t/deftest cf-1-context-item-defaults-to-internal-when-no-classifier
  (t/testing "with no classifier, unlabelled items default to INTERNAL"
    (let [item (cm/make-context-item
                {:content "plain"
                 :role :user
                 :trust :sake.trust/UNTRUSTED
                 :provenance {}})]
      (t/is (= :sake.sensitivity/INTERNAL (:sensitivity item))))))

;; ---- Memory record ingestion (MM-4) ----

(t/deftest cf-1-memory-write-uses-classifier-when-unlabelled
  (t/testing "a memory write without sensitivity gets the classifier's label"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/CONFIDENTIAL)]
      (let [store (mem/store {:clock (constantly t0)})
            audit-log (auditor)
            r (dissoc (record) :sensitivity)
            result (mem/write! store r {:principal "alice"
                                        :tenant "tenant-a"
                                        :auditor audit-log
                                        :approval (approval-for r)})]
        (t/is (:ok? result))
        (t/is (= :sake.sensitivity/CONFIDENTIAL
                 (:sensitivity (:record result))))))))

(t/deftest cf-1-memory-write-explicit-sensitivity-wins-over-classifier
  (t/testing "an explicitly labelled record is not re-labelled by the classifier"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/PUBLIC)]
      (let [store (mem/store {:clock (constantly t0)})
            audit-log (auditor)
            r (assoc (record) :sensitivity :sake.sensitivity/RESTRICTED_PHI_PII)
            result (mem/write! store r {:principal "alice"
                                        :tenant "tenant-a"
                                        :auditor audit-log
                                        :approval (approval-for r)})]
        (t/is (:ok? result))
        (t/is (= :sake.sensitivity/RESTRICTED_PHI_PII
                 (:sensitivity (:record result))))))))

(t/deftest cf-1-memory-write-defaults-to-default-sensitivity-when-no-classifier
  (t/testing "with no classifier, an unlabelled write defaults to default-sensitivity"
    (let [store (mem/store {:clock (constantly t0)})
          audit-log (auditor)
          r (dissoc (record) :sensitivity)
          result (mem/write! store r {:principal "alice"
                                      :tenant "tenant-a"
                                      :auditor audit-log
                                      :approval (approval-for r)})]
      (t/is (:ok? result))
      (t/is (= cfg/default-sensitivity
               (:sensitivity (:record result)))))))

;; ---- Tool output ingestion (TL-2, OF-1) ----

(t/deftest cf-1-tool-output-uses-classifier-when-unlabelled
  (t/testing "a tool output without explicit sensitivity gets the classifier's label"
    (with-redefs [cfg/classifier (fn [c] :sake.sensitivity/CONFIDENTIAL)]
      (let [tool (make-writing-tool "classified output")
            result (tools/execute-and-pipeline tool {:path "/workspace/out.txt"
                                                     :content "ignored"})]
        (t/is (= :succeeded (:status result)))
        (t/is (= :sake.sensitivity/CONFIDENTIAL (:sensitivity result)))))))

(t/deftest cf-1-tool-output-defaults-to-internal-when-no-classifier
  (t/testing "with no classifier, tool output defaults to INTERNAL"
    (let [tool (make-writing-tool "plain output")
          result (tools/execute-and-pipeline tool {:path "/workspace/out.txt"
                                                   :content "ignored"})]
      (t/is (= :succeeded (:status result)))
      (t/is (= :sake.sensitivity/INTERNAL (:sensitivity result))))))

;; ---- CF-2: monotonic sensitivity propagation ----

(def ^:private loop-rs
  (types/run-state :run-id "r1" :principal "p1" :tenant "t1"
                   :mode :sake.mode/EDIT :status :sake.run/RUNNING
                   :iteration 0))

(def ^:private loop-config
  {:max-iterations 10
   :max-consecutive-violations 3
   :max-consecutive-errors 3})

(defn- loop-seams
  "Minimal seams: build-request then llm-call returns FINAL_ANSWER."
  [llm-response]
  {:build-request (fn [ctx rs] {:msgs []})
   :llm-call (constantly llm-response)
   :execute-call (constantly {:status :succeeded :content "result"})
   :validate-call (constantly {:ok true})
   :authorize-call (constantly {:effect :sake.decision/ALLOW})
   :append-result (fn [ctx result] (conj ctx result))
   :compact (constantly [])
   :summarize (constantly "short summary")
   :memory-store nil})

(t/deftest cf-2-final-answer-inherits-max-sensitivity
  (t/testing "CF-2: assistant response takes max sensitivity of context items"
    (let [seams (loop-seams {:kind :sake.response/FINAL_ANSWER :answer "the answer"})
          ctx   [{:sensitivity :sake.sensitivity/PUBLIC :content "public item"}
                 {:sensitivity :sake.sensitivity/RESTRICTED_PHI_PII :content "phi item"}]
          [result rs] (loop/run-harness ctx loop-rs loop-config seams)]
      (t/is (= :sake.sensitivity/RESTRICTED_PHI_PII
               (:final-response-sensitivity rs))
            "final answer carries the max sensitivity of its contributing inputs"))))

(t/deftest cf-2-final-answer-defaults-to-internal-with-empty-context
  (t/testing "CF-2: empty context yields INTERNAL for the final answer"
    (let [seams (loop-seams {:kind :sake.response/FINAL_ANSWER :answer "the answer"})
          [result rs] (loop/run-harness [] loop-rs loop-config seams)]
      (t/is (= :sake.sensitivity/INTERNAL
               (:final-response-sensitivity rs))))))

(t/deftest cf-2-final-answer-no-sensitive-items-stays-low
  (t/testing "CF-2: all-public context yields PUBLIC for the final answer"
    (let [seams (loop-seams {:kind :sake.response/FINAL_ANSWER :answer "the answer"})
          ctx   [{:sensitivity :sake.sensitivity/PUBLIC :content "a"}
                 {:sensitivity :sake.sensitivity/PUBLIC :content "b"}]
          [result rs] (loop/run-harness ctx loop-rs loop-config seams)]
      (t/is (= :sake.sensitivity/PUBLIC
               (:final-response-sensitivity rs))))))

;; ---- CF-4: explicit declassification only ----

(t/deftest cf-4-declassify-returns-nil-when-no-declassifier
  (t/testing "CF-4: with no approved declassifier, declassify returns nil"
    (t/is (nil? (sensitivity/declassify
                 (audit/make-auditor :store (audit/memory-store))
                 :sake.sensitivity/CONFIDENTIAL
                 :sake.sensitivity/INTERNAL
                 "content")))))

(t/deftest cf-4-declassify-through-approved-redaction
  (t/testing "CF-4: declassification through approved redaction lowers sensitivity and audits synchronously"
    (with-redefs [cfg/declassification-fn (fn [c] c)]
      (let [audit-store (audit/memory-store)
            auditor    (audit/make-auditor :store audit-store)
            result     (sensitivity/declassify auditor
                                               :sake.sensitivity/CONFIDENTIAL
                                               :sake.sensitivity/INTERNAL
                                               "ssn=123-45-6789")]
        (t/is (= :sake.sensitivity/INTERNAL result))
        (t/is (= 1 (count (audit/entries audit-store))))
        (t/is (= :sake.event/SENSITIVITY_TRANSITION
                 (:event_type (first (audit/entries audit-store))))
              "SENSITIVITY_TRANSITION audit event recorded (EV-3)")))))

(t/deftest cf-4-declassify-rejects-non-lowering
  (t/testing "CF-4: declassify refuses to raise or maintain sensitivity"
    (with-redefs [cfg/declassification-fn (fn [c] c)]
      (let [auditor (audit/make-auditor :store (audit/memory-store))]
        (t/is (nil? (sensitivity/declassify auditor
                                            :sake.sensitivity/INTERNAL
                                            :sake.sensitivity/CONFIDENTIAL
                                            "content"))
              "raising sensitivity is not declassification")
        (t/is (nil? (sensitivity/declassify auditor
                                            :sake.sensitivity/INTERNAL
                                            :sake.sensitivity/INTERNAL
                                            "content"))
              "maintaining sensitivity is not declassification")))))

(t/deftest cf-4-declassify-fails-closed-when-audit-write-fails
  (t/testing "CF-4: a failed audit write blocks declassification (fail closed)"
    (with-redefs [cfg/declassification-fn (fn [c] c)]
      (let [broken-store (reify audit/AuditStore
                           (append! [_ _] (throw (ex-info "disk full" {})))
                           (entries [_] [])
                           (entries-for-run [_ _] []))
            broken-auditor (audit/make-auditor :store broken-store)]
        (t/is (nil? (sensitivity/declassify broken-auditor
                                            :sake.sensitivity/RESTRICTED_PHI_PII
                                            :sake.sensitivity/INTERNAL
                                            "content"))
              "declassification does not proceed when audit write fails")))))
