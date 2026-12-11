(ns moca.dispatcher-test
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [moca.audit :as audit]
            [moca.checkpoint :as checkpoint]
            [moca.dispatcher :as d]
            [moca.interceptor :as ic]
            [moca.run :as run]
            [moca.supervised :as supervised]
            [moca.types :as types]))

;; ---- Fixtures ----

(def ^:private call
  {:id "c1"
   :tool "send-email"
   :args {:to "ops@corp.com" :body "summary"}
   :target "ops@corp.com"
   :risk :moca.tool/EXTERNAL_EFFECT
   :side-effecting? true})

(defn- rs []
  (types/run-state :run-id "run-1"
                   :principal "alice"
                   :tenant "t1"
                   :mode :moca.mode/EDIT
                   :status run/running
                   :iteration 0))

(defn- broken-auditor []
  (audit/make-auditor
   :store (reify audit/AuditStore
            (append! [_ _] (throw (java.io.IOException. "disk full")))
            (entries [_] [])
            (entries-for-run [_ _] []))))

(defn- pipeline
  "A dispatcher pipeline whose stages record their invocations in `order`."
  [& {:keys [order authorize guardrail interceptors execute auditor check validate]
      :or {authorize (fn [_ _] {:effect :moca.decision/ALLOW :reason-codes []})
           execute (fn [c] {:call-id (:id c) :status :succeeded :content "ok"})
           validate identity}
      :as opts}]
  (let [order (or order (atom []))]
    (cond-> {:ledger (d/new-ledger)
             :validate (fn [c] (swap! order conj [:validate (:id c)]) (validate c))
             :guardrail (fn [c] (swap! order conj [:guardrail (:id c)])
                          (if guardrail
                            (guardrail c)
                            {:action :moca.guardrail/ALLOW}))
             :authorize (fn [c ctx] (swap! order conj [:authorize (:id c)]) (authorize c ctx))
             :interceptors (vec interceptors)
             :view (supervised/readonly-view {})
             :audit-fields {:run-id "run-1" :principal "alice" :tenant "t1"
                            :policy-version "pv-1" :pack-set-digests ["pack-1"]}
             :execute (fn [c] (swap! order conj [:execute (:id c)]) (execute c))
             :order order}
      (some? auditor) (assoc :auditor auditor)
      (some? check) (assoc :check check)
      (contains? opts :max-rewrite-depth) (assoc :max-rewrite-depth (:max-rewrite-depth opts)))))

;; ---- T29 / CL-9: call ids ----

(t/deftest t29-malformed-call-id-is-rejected
  (t/testing "T29: a malformed call id is rejected and nothing executes"
    (doseq [bad-id [nil ""
                    "  "
                    "has space"
                    ;; One character over the CL-9 width, derived so the limit
                    ;; lives in `moca.dispatcher/max-call-id-chars` alone.
                    (apply str (repeat (inc d/max-call-id-chars) "y"))]]
      (let [order (atom [])
            result (d/dispatch (assoc call :id bad-id) [] (rs) (pipeline :order order))]
        (t/is (= :moca.dispatch/REJECTED (:outcome result)) (pr-str bad-id))
        (t/is (= :malformed (:reason result)))
        (t/is (empty? @order) "no stage ran")))))

(t/deftest t29-call-id-length-limit-is-exact
  (t/testing "T29/CL-9: an id of max-call-id-chars is accepted, one more is not"
    (let [at-limit (apply str (repeat d/max-call-id-chars "a"))
          one-over (apply str (repeat (inc d/max-call-id-chars) "a"))
          accepted (d/dispatch (assoc call :id at-limit) [] (rs) (pipeline))
          rejected (d/dispatch (assoc call :id one-over) [] (rs) (pipeline))]
      (t/is (= d/max-call-id-chars (count at-limit))
            "precondition: the accepted id is exactly the declared width")
      (t/is (= :moca.dispatch/EXECUTED (:outcome accepted)))
      (t/is (= :moca.dispatch/REJECTED (:outcome rejected)))
      (t/is (= :malformed (:reason rejected))
            "too long is malformed, not truncated to a valid id"))))

(t/deftest t29-duplicate-call-id-is-rejected
  (t/testing "T29: a repeated call id is rejected and nothing executes"
    (let [order (atom [])
          p (pipeline :order order)
          first-result (d/dispatch call [] (rs) p)
          executed-after-first (count (filter #{[:execute "c1"]} @order))
          second-result (d/dispatch call [] (rs) p)]
      (t/is (= :moca.dispatch/EXECUTED (:outcome first-result)))
      (t/is (= 1 executed-after-first))
      (t/is (= :moca.dispatch/REJECTED (:outcome second-result)))
      (t/is (= :duplicate (:reason second-result)))
      (t/is (= 1 (count (filter #{[:execute "c1"]} @order)))
            "the duplicate must not execute"))))

(t/deftest t29-out-of-order-call-id-is-rejected
  (t/testing "T29: a call declaring the wrong position is rejected"
    (let [order (atom [])
          result (d/dispatch (assoc call :seq 7) [] (rs) (pipeline :order order))]
      (t/is (= :moca.dispatch/REJECTED (:outcome result)))
      (t/is (= :out-of-order (:reason result)))
      (t/is (empty? @order)))))

(t/deftest t29-in-order-call-with-a-sequence-is-accepted
  (t/testing "T29: the expected next position is accepted"
    (let [result (d/dispatch (assoc call :seq 0) [] (rs) (pipeline))]
      (t/is (= :moca.dispatch/EXECUTED (:outcome result))))))

(t/deftest t29-feedback-is-sanitized
  (t/testing "T29: the model gets a short message, not internals"
    (let [result (d/dispatch (assoc call :id nil) [] (rs) (pipeline))]
      (t/is (str/includes? (:feedback result) "Nothing was executed"))
      (t/is (not (str/includes? (:feedback result) "Exception")))
      (t/is (not (str/includes? (:feedback result) "moca.")))
      (t/is (< (count (:feedback result)) 200)))))

(t/deftest t29-rejections-count-as-violations
  (t/testing "T29: a rejected id advances the violation counter so retries are capped"
    (let [result (d/dispatch (assoc call :id nil) [] (rs) (pipeline))]
      (t/is (= 1 (get-in result [:rs :consecutive-violations])))
      (t/is (= 0 (get-in result [:rs :iteration]))))))

;; ---- T12 / EV-1: rewrite re-enters the pipeline ----

(t/deftest t12-rewrite-re-enters-validate-guardrail-and-authorization
  (t/testing "T12: a rewritten call passes validate → [G] → [P] again"
    (let [order (atom [])
          rewritten? (atom false)
          executed (atom nil)
          rewriter (ic/make-interceptor
                    "rewrite"
                    :category :security
                    :before-fn (fn [c _]
                                 (if @rewritten?
                                   {:action :moca.interceptor/ALLOW}
                                   (do (reset! rewritten? true)
                                       {:action :moca.interceptor/REWRITE
                                        :call (assoc-in c [:args :path] "/etc/shadow")}))))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [rewriter]
                                       :execute (fn [c] (reset! executed c)
                                                  {:status :succeeded})))]
      (t/is (= :moca.dispatch/EXECUTED (:outcome result)))
      (t/is (= [[:validate "c1"] [:guardrail "c1"] [:authorize "c1"]
                [:validate "c1"] [:guardrail "c1"] [:authorize "c1"]
                [:execute "c1"]]
               @order)
            "every stage ran again for the rewritten call")
      (t/is (= "/etc/shadow" (get-in @executed [:args :path]))
            "the rewritten call is the one that executed"))))

(t/deftest t12-a-rewritten-call-that-is-denied-does-not-execute
  (t/testing "T12: the rewritten call is authorized as the call that would run"
    (let [order (atom [])
          rewriter (ic/make-interceptor
                    "rewrite"
                    :category :security
                    :before-fn (fn [c _]
                                 (if (= "/etc/shadow" (get-in c [:args :path]))
                                   {:action :moca.interceptor/ALLOW}
                                   {:action :moca.interceptor/REWRITE
                                    :call (assoc-in c [:args :path] "/etc/shadow")})))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [rewriter]
                                       :authorize (fn [c _]
                                                    (if (= "/etc/shadow" (get-in c [:args :path]))
                                                      {:effect :moca.decision/DENY
                                                       :reason-codes [:test/out-of-scope]}
                                                      {:effect :moca.decision/ALLOW
                                                       :reason-codes []}))))]
      (t/is (= :moca.dispatch/DENIED (:outcome result)))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest t12-rewrite-depth-is-bounded
  (t/testing "T12: endless rewrites exhaust the budget and deny"
    (let [order (atom [])
          looper (ic/make-interceptor
                  "loop" :category :security
                  :before-fn (fn [c _]
                               {:action :moca.interceptor/REWRITE
                                :call (update c :args assoc :n (inc (get-in c [:args :n] 0)))}))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [looper]
                                       :max-rewrite-depth 2))]
      (t/is (= :moca.dispatch/DENIED (:outcome result)))
      (t/is (= :rewrite-depth-exhausted (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order)))))

;; ---- T13 / EV-3: audit write-ahead ----

(t/deftest t13-side-effect-is-audited-before-it-runs
  (t/testing "T13: the SIDE_EFFECT record is durable when execution starts"
    (let [store (audit/memory-store)
          auditor (audit/make-auditor :store store)
          seen-at-execute (atom nil)
          result (d/dispatch call [] (rs)
                             (pipeline :auditor auditor
                                       :execute (fn [_c]
                                                  (reset! seen-at-execute (audit/entries store))
                                                  {:status :succeeded})))]
      (t/is (= :moca.dispatch/EXECUTED (:outcome result)))
      (t/is (= 1 (count @seen-at-execute)))
      (t/is (= :moca.event/SIDE_EFFECT (:event_type (first @seen-at-execute))))
      (t/is (= "send-email" (:tool_name (first @seen-at-execute)))))))

(t/deftest t13-audit-failure-blocks-the-side-effect
  (t/testing "T13: a failed audit write blocks execution (fail closed)"
    (let [order (atom [])
          auditor (broken-auditor)
          result (d/dispatch call [] (rs) (pipeline :order order :auditor auditor))]
      (t/is (= :moca.dispatch/BLOCKED (:outcome result)))
      (t/is (= :audit-write-failed (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order))
      (t/is (= 1 (count (audit/audit-failures auditor)))
            "the failure itself is recorded"))))

(t/deftest t13-audit-failure-blocks-the-approval-prompt
  (t/testing "T13: if the approval prompt cannot be recorded, the run blocks"
    (let [result (d/dispatch call [] (rs)
                             (pipeline :auditor (broken-auditor)
                                       :authorize (fn [_ _] {:effect :moca.decision/ASK
                                                             :reason-codes [:test/taint]
                                                             :prompt? true})
                                       :check (fn [c _] {:id "ck-1" :call c})))]
      (t/is (= :moca.dispatch/BLOCKED (:outcome result)))
      (t/is (= :audit-write-failed (:reason result))))))

(t/deftest t13-read-only-calls-are-not-required-to-be-audited
  (t/testing "T13: only side-effecting calls need a write-ahead record"
    (let [result (d/dispatch (assoc call :side-effecting? false) [] (rs)
                             (pipeline :auditor (broken-auditor)))]
      (t/is (= :moca.dispatch/EXECUTED (:outcome result))))))

;; ---- Decisions ----

(t/deftest ask-mints-a-durable-checkpoint
  (t/testing "An Ask pauses the run and persists a checkpoint for later resume"
    (let [store (checkpoint/memory-store)
          result (d/dispatch call [] (rs)
                             (pipeline :authorize (fn [_ _] {:effect :moca.decision/ASK
                                                             :reason-codes [:test/taint]
                                                             :prompt? true})
                                       :check (fn [c _]
                                                (checkpoint/mint
                                                 :secret "s" :store store
                                                 :clock (constantly 0)
                                                 :run-id "run-1" :principal "alice"
                                                 :tenant "t1" :pending-call c
                                                 :context-hash "ctx" :policy-version "pv-1"
                                                 :pack-set-digest "pack-1"))))]
      (t/is (= :moca.dispatch/ASKED (:outcome result)))
      (t/is (= :moca.run/PAUSED_APPROVAL (get-in result [:rs :status])))
      (t/is (some? (checkpoint/fetch store (get-in result [:checkpoint :id])))))))

(t/deftest deny-does-not-execute
  (t/testing "A Deny stops the call before execution"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :authorize (fn [_ _] {:effect :moca.decision/DENY
                                                             :reason-codes [:test/policy]})))]
      (t/is (= :moca.dispatch/DENIED (:outcome result)))
      (t/is (= :permission-denied (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order))
      (t/is (= 1 (get-in result [:rs :consecutive-violations]))))))

(t/deftest guardrail-block-denies-before-authorization
  (t/testing "[G] runs before [P] and can block on its own"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :guardrail (fn [_] {:action :moca.guardrail/BLOCK
                                                           :reason-codes [:test/injection]})))]
      (t/is (= :moca.dispatch/DENIED (:outcome result)))
      (t/is (= :guardrail-block (:reason result)))
      (t/is (not-any? #(= :authorize (first %)) @order)))))

(t/deftest guardrail-escalate-becomes-an-ask
  (t/testing "[G] escalation is a pause, not a denial"
    (let [result (d/dispatch call [] (rs)
                             (pipeline :guardrail (fn [_] {:action :moca.guardrail/ESCALATE
                                                           :reason-codes [:test/escalate]})))]
      (t/is (= :moca.dispatch/ASKED (:outcome result))))))

(t/deftest invalid-call-is-fed-back
  (t/testing "A schema failure feeds a sanitized error back and executes nothing"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :validate (fn [_] (throw (ex-info "Unknown field: to" {})))))]
      (t/is (= :moca.dispatch/REJECTED (:outcome result)))
      (t/is (str/includes? (:feedback result) "Unknown field: to"))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest unknown-decision-effect-fails-closed
  (t/testing "An effect the kernel does not understand must not execute"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :authorize (fn [_ _] {:effect :moca.decision/MAYBE
                                                             :reason-codes []})))]
      (t/is (= :moca.dispatch/DENIED (:outcome result)))
      (t/is (= :unknown-effect (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest executed-call-advances-the-iteration
  (t/testing "A completed call advances the run iteration"
    (let [result (d/dispatch call [] (rs) (pipeline))]
      (t/is (= :moca.dispatch/EXECUTED (:outcome result)))
      (t/is (= 1 (get-in result [:rs :iteration])))
      (t/is (= 0 (get-in result [:rs :consecutive-violations]))))))
