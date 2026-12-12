(ns sake.run-state-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.audit :as audit]
            [sake.durable-store :as durable]
            [sake.event-bus :as bus]
            [sake.run :as run]
            [sake.types :as types]))

;; ---- Fixtures ----

(defn- tmp-dir []
  (let [d (io/file (System/getProperty "java.io.tmpdir")
                   "sake-run-state-test"
                   (str (java.util.UUID/randomUUID)))]
    (.mkdirs d)
    d))

(defn- new-store [] (durable/fs-store (tmp-dir)))

(defn- rs [status]
  (types/run-state :run-id "run-1"
                   :principal "alice"
                   :tenant "t1"
                   :mode :sake.mode/EDIT
                   :status status
                   :trace-id "trace-1"))

(defn- capturing-bus []
  (let [events (atom [])
        event-bus (bus/make-event-bus)]
    (bus/subscribe! event-bus
                    (reify bus/Observer
                      (on-event [_ e] (swap! events conj e))))
    {:bus event-bus :events events}))

;; ---- Statuses (SM-2) ----

(t/deftest run-statuses-include-paused-approval
  (t/testing "A paused approval is a first-class run status"
    (t/is (contains? (run/statuses) run/paused-approval))))

(t/deftest sm-2-declared-transitions-are-legal
  (t/testing "SM-2/§8.6: the declared transitions are the legal ones"
    (doseq [[from to] [[run/running run/paused-approval]
                       [run/running run/completed]
                       [run/running run/stopped]
                       [run/running run/aborted]
                       [run/paused-approval run/running]
                       [run/paused-approval run/stopped]
                       [run/paused-approval run/aborted]]]
      (t/is (run/legal-transition? from to) (str from " -> " to))
      (t/is (= to (:status (run/transition (rs from) to)))))))

(t/deftest sm-2-illegal-transitions-throw
  (t/testing "SM-2: an undeclared transition throws instead of silently applying"
    (doseq [[from to] [[run/completed run/running]
                       [run/stopped run/running]
                       [run/aborted run/paused-approval]
                       [run/running :sake.run/NOT_A_STATUS]]]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (run/transition (rs from) to))
            (str from " -> " to)))))

(t/deftest sm-2-terminal-states-are-immutable
  (t/testing "SM-2: nothing leaves a terminal state"
    (doseq [terminal [run/completed run/stopped run/aborted]]
      (t/is (run/terminal? terminal))
      (doseq [target (run/statuses)]
        (t/is (not (run/legal-transition? terminal target))
              (str terminal " -> " target))))))

;; ---- Persistence (SM-1, SM-5) ----

(t/deftest sm-1-transition-is-persisted
  (t/testing "SM-1: the persisted run state carries the new status"
    (let [store (new-store)
          updated (run/transition! store (rs run/running) run/paused-approval)]
      (t/is (= run/paused-approval (:status updated)))
      (t/is (= run/paused-approval (:status (durable/fetch store "run-1")))))))

(t/deftest sm-5-terminal-status-is-persisted
  (t/testing "SM-5: the terminal status is committed, not only emitted"
    (let [store (new-store)
          {:keys [bus]} (capturing-bus)
          updated (run/finish! store bus (rs run/running) :final-answer)]
      (t/is (= run/completed (:status updated)))
      (t/is (= run/completed (:status (durable/fetch store "run-1")))))))

;; ---- T20 / EV-6: the event carries why the run ended ----

(t/deftest t20-policy-abort-emits-aborted
  (t/testing "T20: a policy abort reports `aborted`, not `stopped`"
    (let [store (new-store)
          {:keys [bus events]} (capturing-bus)]
      (run/finish! store bus (rs run/running) :policy-violation)
      (let [stop (last @events)]
        (t/is (= :sake.event/STOP (:event_type stop)))
        (t/is (= run/aborted (:status stop)))))))

(t/deftest t20-budget-stop-emits-stopped
  (t/testing "T20: a budget stop reports `stopped`, not `aborted`"
    (let [store (new-store)
          {:keys [bus events]} (capturing-bus)]
      (run/finish! store bus (rs run/running) :budget)
      (let [stop (last @events)]
        (t/is (= run/stopped (:status stop)))))))

(t/deftest ev-6-persisted-status-and-emitted-event-agree
  (t/testing "EV-6/SM-5: the durable status and the terminal event cannot disagree"
    (doseq [reason [:final-answer :budget :iteration-limit :wall-clock
                    :approval-expired :approval-denied :policy-violation
                    :security-abort :checkpoint-integrity :pack-revoked]]
      (let [store (new-store)
            {:keys [bus events]} (capturing-bus)]
        (run/finish! store bus (rs run/running) reason)
        (t/is (= (:status (last @events))
                 (:status (durable/fetch store "run-1"))
                 (run/reason->status reason))
              (str "reason " reason))))))

(t/deftest ev-6-terminal-event-refuses-a-non-terminal-status
  (t/testing "EV-6: a stop event cannot be emitted for a run that has not ended"
    (let [{:keys [bus]} (capturing-bus)]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (run/emit-terminal! bus (rs run/running)))))))

(t/deftest ev-6-reason-maps-to-terminal-status
  (t/testing "EV-6: the reason decides the status, not the call site"
    (t/is (= run/completed (run/reason->status :final-answer)))
    (t/is (= run/stopped (run/reason->status :budget)))
    (t/is (= run/stopped (run/reason->status :iteration-limit)))
    (t/is (= run/aborted (run/reason->status :policy-violation)))
    (t/is (= run/aborted (run/reason->status :security-abort)))
    (t/is (= run/aborted (run/reason->status :pack-revoked)))))

(t/deftest ev-6-unknown-reason-throws
  (t/testing "EV-6: an unrecognized reason must not be guessed into a status"
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (run/reason->status :something-new)))))

;; ---- Recovery (SM-3) ----

(t/deftest sm-3-recovery-distinguishes-never-started-from-unknown
  (t/testing "SM-3: restart classifies a run from durable state alone"
    (t/is (= run/never-started (run/recovery-status nil)))
    (t/is (= run/outcome-unknown (run/recovery-status {:status run/running})))
    (t/is (= run/outcome-unknown (run/recovery-status {:status run/paused-approval})))
    (t/is (= run/completed (run/recovery-status {:status run/completed})))
    (t/is (= run/aborted (run/recovery-status {:status run/aborted})))))

(t/deftest t23-a-generated-answer-is-not-a-committed-one
  (t/testing "T23: recovery reports what was committed, never what was generated"
    (let [store (durable/fs-store (tmp-dir))]
      ;; The run was mid-turn when the process died: an answer existed in
      ;; memory, but nothing ever wrote it down.
      (durable/commit! store "run-t23" {:run-id "run-t23" :status run/running})
      (let [recovered (run/recover-run store "run-t23")]
        (t/is (= run/outcome-unknown (:status recovered))
              "a run whose last turn never committed is not completed")
        (t/is (nil? (:response recovered))
              "and no answer is returned as if it had been committed")))))

(t/deftest t23-a-committed-answer-is-returned
  (t/testing "T23: the positive case — committed state carries the answer"
    (let [store (durable/fs-store (tmp-dir))]
      (durable/commit! store "run-t23b" {:run-id "run-t23b"
                                         :status run/completed
                                         :final-response "42"})
      (let [recovered (run/recover-run store "run-t23b")]
        (t/is (= run/completed (:status recovered)))
        (t/is (= "42" (:response recovered)))))))

;; ---- Event bus vocabulary (§3.5, EV-3) ----

(t/deftest event-types-cover-every-audit-critical-event
  (t/testing "EV-3: the bus can carry every event the audit store demands"
    (t/is (set? bus/event-types))
    (t/is (= audit/critical-event-types bus/audit-critical-event-types))
    (t/is (every? bus/event-types audit/critical-event-types))))

(t/deftest event-types-cover-the-documented-table
  (t/testing "§3.5: the bus defines the documented event types"
    (doseq [event-type [:sake.event/RUN_START
                        :sake.event/LLM_REQUEST
                        :sake.event/LLM_RESPONSE
                        :sake.event/GUARDRAIL_DECISION
                        :sake.event/PRE_TOOL_USE
                        :sake.event/POST_TOOL_USE
                        :sake.event/APPROVAL_REQUIRED
                        :sake.event/APPROVAL_RESOLVED
                        :sake.event/TAINT_TRANSITION
                        :sake.event/SENSITIVITY_TRANSITION
                        :sake.event/PACK_REVOKED
                        :sake.event/PACK_LOADED
                        :sake.event/COMPACTION
                        :sake.event/STOP]]
      (t/is (contains? bus/event-types event-type) (str event-type)))))
