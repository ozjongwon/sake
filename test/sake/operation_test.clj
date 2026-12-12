(ns sake.operation-test
  "Operation records: the state machine, the idempotency key, and recovery
   (§CK-5, §CK-6, §CL-10)."
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.durable-store :as durable]
            [sake.operation :as op]))

;; ---- Fixtures ----

(def ^:private call
  {:id "call-1"
   :tool "send-email"
   :args {:to "ops@corp.com" :body "summary"}
   :target "ops@corp.com"
   :risk :sake.tool/EXTERNAL_EFFECT
   :side-effecting? true})

(def ^:private binding-values
  "The four values CK-5 keys an operation by."
  {:principal "alice" :tenant "t1" :run-id "run-1" :call call})

(defn- tmp-root []
  (doto (io/file (System/getProperty "java.io.tmpdir")
                 "sake-operation-test"
                 (str (java.util.UUID/randomUUID)))
    (.mkdirs)))

(defn- record
  "A PREPARED record for `call` in a fixed run, unless overridden."
  [& {:as overrides}]
  (apply op/record (mapcat identity (merge binding-values overrides))))

(defn- key-of [& {:as overrides}]
  (apply op/idem-key (mapcat identity (merge binding-values overrides))))

;; ---- CK-5: the state machine ----

(t/deftest ck-5-states-match-the-spec
  (t/testing "CK-5: exactly the five declared operation states exist"
    (t/is (= #{:sake.operation/PREPARED :sake.operation/EXECUTING
               :sake.operation/SUCCEEDED :sake.operation/FAILED
               :sake.operation/UNKNOWN}
             (op/states)))))

(t/deftest ck-5-transitions-are-declared
  (t/testing "CK-5: the execution path moves PREPARED → EXECUTING → terminal"
    (t/is (op/legal-transition? op/prepared op/executing))
    (t/is (op/legal-transition? op/executing op/succeeded))
    (t/is (op/legal-transition? op/executing op/failed))
    (t/is (op/legal-transition? op/executing op/unknown))
    (t/is (op/terminal? op/succeeded))
    (t/is (op/terminal? op/failed))
    (t/is (not (op/terminal? op/unknown))
          "UNKNOWN is settled later, so it cannot be terminal")))

(t/deftest ck-5-terminal-states-cannot-move
  (t/testing "CK-5: a finished operation never changes again"
    (doseq [state [op/succeeded op/failed]]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (op/transition {:state state} op/executing))
            (str state " must not be reopened for another attempt")))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (op/transition {:state op/executing} :sake.operation/NOPE))
          "a mistyped state is an error, not a record nothing can reason about")))

(t/deftest cl-10-unknown-leaves-only-through-reconciliation
  (t/testing "CL-10: UNKNOWN may be settled, never re-executed"
    (t/is (op/legal-transition? op/unknown op/succeeded))
    (t/is (op/legal-transition? op/unknown op/failed))
    (t/is (not (op/legal-transition? op/unknown op/executing))
          "an ambiguous operation must not be re-run")))

;; ---- CK-5: the idempotency key ----

(t/deftest ck-5-key-is-deterministic-in-the-call-not-the-attempt
  (t/testing "CK-5: a retry computes the same key, a different call does not"
    (t/is (= (key-of) (key-of))
          "the same operation, twice, is the same key")
    (t/is (= (key-of) (key-of :call (assoc call :id "call-2")))
          "the call id is not part of the operation: a retry arrives with a new id")
    (t/is (= (key-of) (key-of :call (assoc call :args {:body "summary"
                                                       :to "ops@corp.com"})))
          "argument order cannot split one operation into two")
    (doseq [different [[:principal "bob"]
                       [:tenant "t2"]
                       [:run-id "run-2"]
                       [:call (assoc call :target "attacker@example.com")]
                       [:call (assoc call :tool "delete-repo")]]]
      (t/is (not= (key-of) (apply key-of different))
            (str "the key must differ for " (pr-str different))))))

;; ---- What a caller should do with a key ----

(t/deftest ck-5-status-of-classifies-before-execution
  (t/testing "CK-5: only :new and :prepared may lead to execution"
    (t/is (= :new (op/status-of nil)))
    (t/is (= :prepared (op/status-of {:state op/prepared})))
    (doseq [terminal [op/succeeded op/failed]]
      (t/is (= :replay (op/status-of {:state terminal}))))
    (doseq [ambiguous [op/executing op/unknown]]
      (t/is (= :ambiguous (op/status-of {:state ambiguous}))
            (str ambiguous " must run nothing until it is reconciled")))))

;; ---- CK-5: the store seam ----

(t/deftest ck-5-begin-claims-exactly-once
  (t/testing "CK-5: two attempts at one key cannot both be told to execute"
    (let [store (op/memory-store)
          first-claim (op/begin-op! store (record))
          second-claim (op/begin-op! store (record))]
      (t/is (true? (:claimed? first-claim)))
      (t/is (= op/executing (:state (:record first-claim))))
      (t/is (false? (:claimed? second-claim))
            "the second attempt sees the stored record, not a fresh claim")
      (t/is (= op/executing (:state (:record second-claim)))))))

(t/deftest ck-5-a-finished-operation-is-not-startable
  (t/testing "CK-5: a finished record survives a begin attempt unchanged"
    (let [store (op/memory-store)
          claimed (:record (op/begin-op! store (record)))]
      (op/finish! store claimed op/succeeded :result-ref {:status :succeeded})
      (let [again (op/begin-op! store (record))]
        (t/is (false? (:claimed? again)))
        (t/is (= op/succeeded (:state (:record again))))
        (t/is (= {:status :succeeded} (:result-ref (:record again)))
              "the recorded result is what the replay returns")))))

;; ---- CL-10 / T21: recovery ----

(t/deftest cl-10-recovery-turns-executing-into-unknown
  (t/testing "CL-10: a crash mid-execution leaves UNKNOWN, never SUCCEEDED"
    (let [store (op/memory-store)
          in-flight (:record (op/begin-op! store (record)))
          ;; A *different* operation, not just a different call id: the call id
          ;; is deliberately not part of the key (§CK-5).
          other (:record (op/begin-op! store (record :call (assoc call :target "other@corp.com"))))
          finished (op/finish! store other op/succeeded :result-ref {:ok true})
          recovered (op/recover! store)]
      (t/is (= 1 (count recovered)) "only the in-flight operation is affected")
      (t/is (= op/unknown (:state (first recovered))))
      (t/is (= op/unknown (:state (op/fetch-op store (:idem-key in-flight)))))
      (t/is (= op/succeeded (:state (op/fetch-op store (:idem-key finished))))
            "a finished operation is left alone"))))

(t/deftest t21-a-restart-cannot-promote-an-executing-operation
  (t/testing "T21: recovery reads durable state, not the absence of an error"
    (let [root (tmp-root)
          ;; "Process A" claims the operation and dies before recording an outcome.
          _ (op/begin-op! (op/durable-store (durable/fs-store root)) (record))
          ;; "Process B" starts from the same directory.
          store (op/durable-store (durable/fs-store root))
          before-recovery (op/fetch-op store (key-of))]
      (t/is (= op/executing (:state before-recovery))
            "the claim survived the restart")
      (let [[recovered] (op/recover! store)]
        (t/is (= op/unknown (:state recovered)))
        (t/is (= :ambiguous (op/status-of recovered))
              "and it stays unstartable, so no retry can run it again")))))

(t/deftest t5-an-accepted-effect-is-not-repeated-after-a-restart
  (t/testing "T5: a recorded success survives the process and is replayed"
    (let [root (tmp-root)
          _ (let [store (op/durable-store (durable/fs-store root))
                  claimed (:record (op/begin-op! store (record)))]
              (op/finish! store claimed op/succeeded :result-ref {:status :succeeded}))
          store (op/durable-store (durable/fs-store root))
          recovered (op/fetch-op store (key-of))]
      (t/is (= :replay (op/status-of recovered))
            "the second attempt is a lookup, not a second side effect")
      (t/is (= {:status :succeeded} (:result-ref recovered)))
      (t/is (empty? (op/recover! store))
            "a finished operation is not swept into UNKNOWN by recovery"))))

;; ---- CK-6: reconciliation ----

(t/deftest ck-6-reconcilable-depends-on-the-tool
  (t/testing "CK-6: only an idempotent or status-queryable tool can be settled mechanically"
    (t/is (true? (op/reconcilable? {:idempotency :strong})))
    (t/is (true? (op/reconcilable? {:idempotency :keyed})))
    (t/is (true? (op/reconcilable? {:idempotency :none :status-query? true})))
    (t/is (false? (op/reconcilable? {:idempotency :none}))
          "neither idempotent nor queryable: a human has to decide")))

(t/deftest ck-6-reconciliation-settles-unknown-once
  (t/testing "CK-6: a reconciled operation is finished, not re-openable"
    (let [store (op/memory-store)
          claimed (:record (op/begin-op! store (record)))
          ambiguous (op/mark-unknown! store claimed)
          settled (op/reconcile! store ambiguous op/succeeded
                                 :result-ref {:status :succeeded})]
      (t/is (= op/succeeded (:state settled)))
      (t/is (= :replay (op/status-of settled)))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (op/reconcile! store settled op/failed))
            "a settled operation cannot be re-decided"))))
