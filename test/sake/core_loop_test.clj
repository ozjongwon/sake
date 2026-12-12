(ns sake.core-loop-test
  (:require [clojure.test :as t]
            [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.memory :as mem]
            [sake.types :as types]
            [sake.core-loop :as loop]))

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

(defn- scope
  "An authorization scope: who asks, in which tenant, with what clearance."
  [& {:as overrides}]
  (apply mem/scope
         (mapcat identity
                 (merge {:principal "alice"
                         :tenant "tenant-a"
                         :max-sensitivity :sake.sensitivity/CONFIDENTIAL
                         :resources #{"patient/1"}}
                        overrides))))

(defn seams-with [& {:keys [llm-call execute-call validate-call authorize-call
                              build-request append-result compact summarize
                              memory-store]
                    :or {llm-call (constantly {:kind :sake.response/FINAL_ANSWER
                                              :answer "done"})
                         execute-call (constantly {:status :succeeded :content "result"})
                         validate-call (constantly {:ok true})
                         authorize-call (constantly {:effect :sake.decision/ALLOW})
                         build-request (constantly {:msgs []})
                         append-result (fn [ctx result] (conj ctx result))
                         compact (constantly [])
                         summarize (constantly "short summary")
                         memory-store nil}}]
  {:build-request build-request
   :llm-call llm-call
   :validate-call validate-call
   :authorize-call authorize-call
   :execute-call execute-call
   :append-result append-result
   :compact compact
   :summarize summarize
   :memory-store memory-store})

(def config {:max-iterations 10
             :max-consecutive-violations 3
             :max-consecutive-errors 3})

(def initial-rs (types/run-state :run-id "r1" :principal "p1" :tenant "t1"
                                 :mode :sake.mode/EDIT :status :sake.run/RUNNING
                                 :iteration 0))

(t/deftest cl-3-one-tool-call-per-turn
  (t/testing "CL-3: exactly one tool call is executed per model turn"
    (let [calls (atom [])
          seams (seams-with :execute-call (fn [call] (swap! calls conj call) {:status :succeeded :content "x"})
                            :llm-call (constantly {:kind :sake.response/TOOL_CALL :call {:id "c1"}}))
          ctx []
          rs initial-rs
          {:keys [result rs stopped?]} (loop/process-turn ctx rs config seams)]
      (t/is (= 1 (count @calls)))              ; one execute-call
      (t/is (= 1 (:iteration rs)))            ; iteration advanced once
      (t/is (not stopped?))                    ; turn not stopped
      (t/is (= :succeeded (:status result))))))

(t/deftest cl-2-stop-max-iterations
  (t/testing "CL-2: stop when max iterations reached"
    (let [rs (assoc initial-rs :iteration 10)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-violations
  (t/testing "CL-2: stop when consecutive violations hit limit"
    (let [rs (assoc initial-rs :consecutive-violations 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-errors
  (t/testing "CL-2: stop when consecutive errors hit limit"
    (let [rs (assoc initial-rs :consecutive-errors 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-4-run-harness-completes-on-final-answer
  (t/testing "CL-4/CL-5: run reaches COMPLETED when LLM returns final answer"
    (let [seams (seams-with :llm-call (constantly {:kind :sake.response/FINAL_ANSWER :answer "done"}))
          [result rs] (loop/run-harness [] initial-rs config seams)]
      (t/is (= :sake.run/COMPLETED (:status rs)))
      (t/is (= "done" result)))))

(t/deftest cl-4-run-harness-stops-on-limit
  (t/testing "CL-2: run-harness reaches STOPPED when stop condition already met"
    (let [rs (assoc initial-rs :iteration 10)
          [result rs] (loop/run-harness [] rs config (seams-with))]
      (t/is (= :sake.run/STOPPED (:status rs)))
      (t/is (nil? result)))))

;; ---- Dispatcher delegation (Stage 3, §CL-9 / §EV-1 / §EV-3) ----

(defn- dispatch-seams
  "Seams wired to a stub dispatcher, to check the loop delegates rather than
   runs its own validate/authorize/execute path."
  [outcome & {:keys [rs result]}]
  (assoc (seams-with :llm-call (constantly {:kind :sake.response/TOOL_CALL
                                            :call {:id "c1" :tool "read-file"}}))
         :dispatch-call (fn [_ctx _rs _call]
                          {:outcome outcome
                           :rs (or rs initial-rs)
                           :result result})))

(t/deftest cl-3-dispatcher-executed-result-is-appended
  (t/testing "The loop appends the dispatcher's tool result and advances its state"
    (let [tool-result {:status :succeeded :content "file-contents"}
          seams (dispatch-seams :sake.dispatch/EXECUTED
                                :rs (assoc initial-rs :iteration 1)
                                :result tool-result)
          {:keys [ctx rs stopped? result]} (loop/process-turn [] initial-rs config seams)]
      (t/is (not stopped?))
      (t/is (= tool-result result))
      (t/is (= [tool-result] ctx))
      (t/is (= 1 (:iteration rs))))))

(t/deftest cl-3-dispatcher-ask-pauses-without-executing
  (t/testing "An Ask outcome pauses the run and appends nothing"
    (let [seams (dispatch-seams :sake.dispatch/ASKED
                                :rs (assoc initial-rs :status :sake.run/PAUSED_APPROVAL))
          {:keys [ctx rs stopped? result]} (loop/process-turn [] initial-rs config seams)]
      (t/is (= :sake.loop/ASKED result))
      (t/is (= :sake.run/PAUSED_APPROVAL (:status rs)))
      (t/is (empty? ctx))
      (t/is (not stopped?)))))

(t/deftest cl-3-dispatcher-deny-is-reported
  (t/testing "A Deny outcome is surfaced to the loop as DENIED"
    (let [seams (dispatch-seams :sake.dispatch/DENIED
                                :rs (assoc initial-rs :consecutive-violations 1))
          {:keys [rs result]} (loop/process-turn [] initial-rs config seams)]
      (t/is (= :sake.loop/DENIED result))
      (t/is (= 1 (:consecutive-violations rs))))))

(t/deftest cl-3-unknown-dispatch-outcome-does-not-continue
  (t/testing "An unrecognized dispatcher outcome is treated as blocked"
    (let [seams (dispatch-seams :sake.dispatch/SOMETHING_NEW)
          {:keys [ctx rs result]} (loop/process-turn [] initial-rs config seams)]
      (t/is (= :sake.loop/BLOCKED result))
      (t/is (empty? ctx))
      (t/is (= 1 (:consecutive-errors rs))))))

;; ---- Compaction wiring (§CX-5, #81) ----

(def ^:private long-item
  "One item whose content exceeds the compaction trigger (85% of 12000 = 10200
   chars)."
  {:content (apply str (repeat 11000 \x))})

(def ^:private short-item
  "One item well below the compaction trigger."
  {:content (apply str (repeat 5000 \x))})

(t/deftest cl-compact-calls-compact-seam-above-trigger
  (t/testing "The :compact seam is called when utilization is above the trigger"
    (let [calls (atom 0)
          seams (seams-with
                 :llm-call (constantly {:kind :sake.response/TOOL_CALL :call {:id "c1"}})
                 :compact (fn [ctx utilization opts]
                            (swap! calls inc)
                            {:summary-item {:role :summary :content "short"}
                             :structured-state {}
                             :sources []}))
          {:keys [stopped?]} (loop/process-turn [long-item] initial-rs config seams)]
      (t/is (= 1 @calls) "compact seam was called once")
      (t/is (not stopped?)))))

(t/deftest cl-compact-does-not-call-below-trigger
  (t/testing "The :compact seam is not called when utilization is below the trigger"
    (let [calls (atom 0)
          seams (seams-with
                 :llm-call (constantly {:kind :sake.response/TOOL_CALL :call {:id "c1"}})
                 :compact (fn [ctx utilization opts]
                            (swap! calls inc)
                            {:summary-item {:role :summary :content "short"}
                             :structured-state {}
                             :sources []}))
          {:keys [stopped?]} (loop/process-turn [short-item] initial-rs config seams)]
      (t/is (= 0 @calls) "compact seam was not called")
      (t/is (not stopped?)))))

(t/deftest cl-compact-replaces-ctx-with-rehydrated-items
  (t/testing "Compacted context replaces ctx with rehydration-items"
    (let [summary-item {:role :summary :content "the summary"}
          seams (seams-with
                 :llm-call (constantly {:kind :sake.response/FINAL_ANSWER
                                        :answer "done"})
                 :compact (fn [ctx utilization opts]
                            {:summary-item summary-item
                             :structured-state {:goals [{:role :goals :content "goal 1"}]}
                             :sources []})
                 :build-request (fn [ctx rs]
                                  {:msgs [(:content (first ctx))]})
                 :append-result (fn [ctx result] (conj ctx result)))
          {:keys [ctx]} (loop/process-turn [long-item {:role :goals :content "goal 1"}]
                                           initial-rs config seams)]
      (t/is (= "the summary" (:content (first ctx)))
            "the summary item is first in the rehydrated context")
      (t/is (= "goal 1" (:content (second ctx)))
            "structured state is re-injected after the summary"))))

(t/deftest cl-compact-target-missed-aborts-the-run
  (t/testing "A TARGET_MISSED from compaction aborts the run"
    (let [ex (ex-info "target missed"
                      {:type :sake.compaction/TARGET_MISSED
                       :post-utilization 0.5
                       :target-ratio 0.35})
          seams (seams-with
                 :compact (fn [ctx utilization opts]
                            (throw ex)))
          {:keys [result stopped? rs]} (loop/process-turn [long-item] initial-rs config seams)]
      (t/is stopped?)
      (t/is (= :sake.loop/ABORTED result))
      (t/is (= :sake.run/ABORTED (:status rs))))))

;; ---- #80: memory re-validation in the run loop ----

(defn- store-with-past-ceiling-record
  "A store holding one record past its absolute age ceiling."
  []
  (let [store (mem/store {:clock (constantly t0)})
        log (audit/memory-store)
        old-record (record {:created-at (- t0 cfg/memory-absolute-max-age-ms)
                            :review-at (- t0 cfg/memory-absolute-max-age-ms)
                            :owner "p1"
                            :tenant "t1"})]
    (mem/write! store old-record
                {:principal "p1"
                 :tenant "t1"
                 :auditor (audit/make-auditor :store log :clock (constantly t0))
                 :approval (mem/required-approval old-record)})
    store))

(t/deftest cl-revalidation-past-ceiling-produces-ask
  (t/testing "A record past its absolute age produces an Ask-class pause"
    (let [notices [{:id "rec-old" :content "old memory" :tenant "t1" :owner "p1"}]
          store (reify mem/MemoryStore
                    (write! [_ _ _] {:ok? true})
                    (query [_ _] [])
                    (query [_ _ _] [])
                    (retrieve [_ _] [])
                    (retrieve [_ _ _] [])
                    (revalidation-required [_ _] notices))
          seams (seams-with
                 :memory-store store
                 :llm-call (constantly {:kind :sake.response/FINAL_ANSWER :answer "done"}))
          {:keys [result stopped?]} (loop/process-turn {:items [] :tail-state {} :run-id "r1"} initial-rs config seams)]
      (t/is (not stopped?))
      (t/is (= :sake.loop/ASKED result)
            "past-ceiling memory surfaces as an Ask-class pause"))))

(t/deftest cl-revalidation-fail-closed-aborts-the-run
  (t/testing "A failing re-validation check aborts the run (fail closed)"
    (let [broken-store (reify mem/MemoryStore
                         (write! [_ _ _] {:ok? false :reason :test})
                         (query [_ _ _] [])
                         (retrieve [_ _ _] [])
                         (revalidation-required [_ _]
                           (throw (ex-info "store broken" {}))))
          seams (seams-with
                 :memory-store broken-store
                 :llm-call (constantly {:kind :sake.response/FINAL_ANSWER :answer "done"}))
          {:keys [result stopped? rs]} (loop/process-turn [] initial-rs config seams)]
      (t/is stopped?)
      (t/is (= :sake.loop/ABORTED result))
      (t/is (= :sake.run/ABORTED (:status rs))))))

(t/deftest cl-revalidation-no-memory-store-normal-behavior
  (t/testing "Without a memory-store seam, re-validation is skipped and the turn proceeds"
    (let [seams (seams-with
                 :llm-call (constantly {:kind :sake.response/TOOL_CALL
                                        :call {:id "c1"}}))
          {:keys [result stopped?]} (loop/process-turn {:items [] :tail-state {} :run-id "r1"} initial-rs config seams)]
      (t/is (not stopped?))
      (t/is (= {:status :succeeded :content "result"} result)))))
(t/deftest cl-compact-below-trigger-throw-aborts-the-run
  (t/testing "A BELOW_TRIGGER from compaction aborts the run (defensive)"
    (let [ex (ex-info "below trigger"
                      {:type :sake.compaction/BELOW_TRIGGER
                       :utilization 0.5})
          seams (seams-with
                 :compact (fn [ctx utilization opts]
                            (throw ex)))
          {:keys [result stopped? rs]} (loop/process-turn [long-item] initial-rs config seams)]
      (t/is stopped?)
      (t/is (= :sake.loop/ABORTED result))
      (t/is (= :sake.run/ABORTED (:status rs))))))
