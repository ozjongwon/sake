(ns sake.dispatcher-test
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [sake.audit :as audit]
            [sake.checkpoint :as checkpoint]
            [sake.dispatcher :as d]
            [sake.guardrails :as gr]
            [sake.interceptor :as ic]
            [sake.operation :as operation]
            [sake.run :as run]
            [sake.supervised :as supervised]
            [sake.types :as types]))

;; ---- Fixtures ----

(def ^:private call
  {:id "c1"
   :tool "send-email"
   :args {:to "ops@corp.com" :body "summary"}
   :target "ops@corp.com"
   :risk :sake.tool/EXTERNAL_EFFECT
   :side-effecting? true})

(defn- rs []
  (types/run-state :run-id "run-1"
                   :principal "alice"
                   :tenant "t1"
                   :mode :sake.mode/EDIT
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
  [& {:keys [order authorize guardrail interceptors execute auditor check validate
             operations resolve]
      :or {authorize (fn [_ _] {:effect :sake.decision/ALLOW :reason-codes []})
           execute (fn [c] {:call-id (:id c) :status :succeeded :content "ok"})
           validate identity}
      :as opts}]
  (let [order (or order (atom []))]
    (cond-> {:ledger (d/new-ledger)
             :validate (fn [c] (swap! order conj [:validate (:id c)]) (validate c))
             :guardrail (fn [c] (swap! order conj [:guardrail (:id c)])
                          (if guardrail
                            (guardrail c)
                            {:action :sake.guardrail/ALLOW}))
             :authorize (fn [c ctx] (swap! order conj [:authorize (:id c)]) (authorize c ctx))
             :interceptors (vec interceptors)
             :view (supervised/readonly-view {})
             :audit-fields {:run-id "run-1" :principal "alice" :tenant "t1"
                            :policy-version "pv-1" :pack-set-digests ["pack-1"]}
             :execute (fn [c] (swap! order conj [:execute (:id c)]) (execute c))
             :order order}
      (some? auditor) (assoc :auditor auditor)
      (some? check) (assoc :check check)
      (some? operations) (assoc :operations operations)
      (some? resolve) (assoc :resolve resolve)
      (contains? opts :execution-identity) (assoc :execution-identity (:execution-identity opts))
      (contains? opts :max-rewrite-depth) (assoc :max-rewrite-depth (:max-rewrite-depth opts)))))

;; ---- T29 / CL-9: call ids ----

(t/deftest t29-malformed-call-id-is-rejected
  (t/testing "T29: a malformed call id is rejected and nothing executes"
    (doseq [bad-id [nil ""
                    "  "
                    "has space"
                    ;; One character over the CL-9 width, derived so the limit
                    ;; lives in `sake.dispatcher/max-call-id-chars` alone.
                    (apply str (repeat (inc d/max-call-id-chars) "y"))]]
      (let [order (atom [])
            result (d/dispatch (assoc call :id bad-id) [] (rs) (pipeline :order order))]
        (t/is (= :sake.dispatch/REJECTED (:outcome result)) (pr-str bad-id))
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
      (t/is (= :sake.dispatch/EXECUTED (:outcome accepted)))
      (t/is (= :sake.dispatch/REJECTED (:outcome rejected)))
      (t/is (= :malformed (:reason rejected))
            "too long is malformed, not truncated to a valid id"))))

(t/deftest t29-duplicate-call-id-is-rejected
  (t/testing "T29: a repeated call id is rejected and nothing executes"
    (let [order (atom [])
          p (pipeline :order order)
          first-result (d/dispatch call [] (rs) p)
          executed-after-first (count (filter #{[:execute "c1"]} @order))
          second-result (d/dispatch call [] (rs) p)]
      (t/is (= :sake.dispatch/EXECUTED (:outcome first-result)))
      (t/is (= 1 executed-after-first))
      (t/is (= :sake.dispatch/REJECTED (:outcome second-result)))
      (t/is (= :duplicate (:reason second-result)))
      (t/is (= 1 (count (filter #{[:execute "c1"]} @order)))
            "the duplicate must not execute"))))

(t/deftest t29-out-of-order-call-id-is-rejected
  (t/testing "T29: a call declaring the wrong position is rejected"
    (let [order (atom [])
          result (d/dispatch (assoc call :seq 7) [] (rs) (pipeline :order order))]
      (t/is (= :sake.dispatch/REJECTED (:outcome result)))
      (t/is (= :out-of-order (:reason result)))
      (t/is (empty? @order)))))

(t/deftest t29-in-order-call-with-a-sequence-is-accepted
  (t/testing "T29: the expected next position is accepted"
    (let [result (d/dispatch (assoc call :seq 0) [] (rs) (pipeline))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result))))))

(t/deftest t29-feedback-is-sanitized
  (t/testing "T29: the model gets a short message, not internals"
    (let [result (d/dispatch (assoc call :id nil) [] (rs) (pipeline))]
      (t/is (str/includes? (:feedback result) "Nothing was executed"))
      (t/is (not (str/includes? (:feedback result) "Exception")))
      (t/is (not (str/includes? (:feedback result) "sake.")))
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
                                   {:action :sake.interceptor/ALLOW}
                                   (do (reset! rewritten? true)
                                       {:action :sake.interceptor/REWRITE
                                        :call (assoc-in c [:args :path] "/etc/shadow")}))))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [rewriter]
                                       :execute (fn [c] (reset! executed c)
                                                  {:status :succeeded})))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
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
                                   {:action :sake.interceptor/ALLOW}
                                   {:action :sake.interceptor/REWRITE
                                    :call (assoc-in c [:args :path] "/etc/shadow")})))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [rewriter]
                                       :authorize (fn [c _]
                                                    (if (= "/etc/shadow" (get-in c [:args :path]))
                                                      {:effect :sake.decision/DENY
                                                       :reason-codes [:test/out-of-scope]}
                                                      {:effect :sake.decision/ALLOW
                                                       :reason-codes []}))))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest t12-rewrite-depth-is-bounded
  (t/testing "T12: endless rewrites exhaust the budget and deny"
    (let [order (atom [])
          looper (ic/make-interceptor
                  "loop" :category :security
                  :before-fn (fn [c _]
                               {:action :sake.interceptor/REWRITE
                                :call (update c :args assoc :n (inc (get-in c [:args :n] 0)))}))
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :interceptors [looper]
                                       :max-rewrite-depth 2))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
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
      (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
      (t/is (= 1 (count @seen-at-execute)))
      (t/is (= :sake.event/SIDE_EFFECT (:event_type (first @seen-at-execute))))
      (t/is (= "send-email" (:tool_name (first @seen-at-execute)))))))

(t/deftest t13-audit-failure-blocks-the-side-effect
  (t/testing "T13: a failed audit write blocks execution (fail closed)"
    (let [order (atom [])
          auditor (broken-auditor)
          result (d/dispatch call [] (rs) (pipeline :order order :auditor auditor))]
      (t/is (= :sake.dispatch/BLOCKED (:outcome result)))
      (t/is (= :audit-write-failed (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order))
      (t/is (= 1 (count (audit/audit-failures auditor)))
            "the failure itself is recorded"))))

(t/deftest t13-audit-failure-blocks-the-approval-prompt
  (t/testing "T13: if the approval prompt cannot be recorded, the run blocks"
    (let [result (d/dispatch call [] (rs)
                             (pipeline :auditor (broken-auditor)
                                       :authorize (fn [_ _] {:effect :sake.decision/ASK
                                                             :reason-codes [:test/taint]
                                                             :prompt? true})
                                       :check (fn [c _] {:id "ck-1" :call c})))]
      (t/is (= :sake.dispatch/BLOCKED (:outcome result)))
      (t/is (= :audit-write-failed (:reason result))))))

(t/deftest t13-read-only-calls-are-not-required-to-be-audited
  (t/testing "T13: only side-effecting calls need a write-ahead record"
    (let [result (d/dispatch (assoc call :side-effecting? false) [] (rs)
                             (pipeline :auditor (broken-auditor)))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result))))))

;; ---- Decisions ----

(t/deftest ask-mints-a-durable-checkpoint
  (t/testing "An Ask pauses the run and persists a checkpoint for later resume"
    (let [store (checkpoint/memory-store)
          result (d/dispatch call [] (rs)
                             (pipeline :authorize (fn [_ _] {:effect :sake.decision/ASK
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
      (t/is (= :sake.dispatch/ASKED (:outcome result)))
      (t/is (= :sake.run/PAUSED_APPROVAL (get-in result [:rs :status])))
      (t/is (some? (checkpoint/fetch store (get-in result [:checkpoint :id])))))))

(t/deftest deny-does-not-execute
  (t/testing "A Deny stops the call before execution"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :authorize (fn [_ _] {:effect :sake.decision/DENY
                                                             :reason-codes [:test/policy]})))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
      (t/is (= :permission-denied (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order))
      (t/is (= 1 (get-in result [:rs :consecutive-violations]))))))

(t/deftest guardrail-block-denies-before-authorization
  (t/testing "[G] runs before [P] and can block on its own"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :guardrail (fn [_] {:action :sake.guardrail/BLOCK
                                                           :reason-codes [:test/injection]})))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
      (t/is (= :guardrail-block (:reason result)))
      (t/is (not-any? #(= :authorize (first %)) @order)))))

(t/deftest guardrail-escalate-becomes-an-ask
  (t/testing "[G] escalation is a pause, not a denial"
    (let [result (d/dispatch call [] (rs)
                             (pipeline :guardrail (fn [_] {:action :sake.guardrail/ESCALATE
                                                           :reason-codes [:test/escalate]})))]
      (t/is (= :sake.dispatch/ASKED (:outcome result))))))

(t/deftest invalid-call-is-fed-back
  (t/testing "A schema failure feeds a sanitized error back and executes nothing"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :validate (fn [_] (throw (ex-info "Unknown field: to" {})))))]
      (t/is (= :sake.dispatch/REJECTED (:outcome result)))
      (t/is (str/includes? (:feedback result) "Unknown field: to"))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest unknown-decision-effect-fails-closed
  (t/testing "An effect the kernel does not understand must not execute"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (pipeline :order order
                                       :authorize (fn [_ _] {:effect :sake.decision/MAYBE
                                                             :reason-codes []})))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
      (t/is (= :unknown-effect (:reason result)))
      (t/is (not-any? #(= :execute (first %)) @order)))))

(t/deftest executed-call-advances-the-iteration
  (t/testing "A completed call advances the run iteration"
    (let [result (d/dispatch call [] (rs) (pipeline))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
      (t/is (= 1 (get-in result [:rs :iteration])))
      (t/is (= 0 (get-in result [:rs :consecutive-violations]))))))

;; ---- CK-5 / CL-10: idempotency on the execution path ----

(t/deftest ck-5-a-retry-is-a-lookup-not-a-second-side-effect
  (t/testing "CK-5: the same operation, retried, returns what it recorded"
    (let [ops (operation/memory-store)
          executed (atom 0)
          execute (fn [c]
                    (swap! executed inc)
                    {:call-id (:id c) :status :succeeded :content "one"})
          first-result (d/dispatch call [] (rs) (pipeline :operations ops :execute execute))
          ;; CL-9 forbids reusing a call id, so a retry arrives with a fresh one:
          ;; the operation, not the id, is what the key is built from.
          retry (d/dispatch (assoc call :id "c2") [] (rs)
                            (pipeline :operations ops :execute execute))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome first-result)))
      (t/is (= :sake.dispatch/EXECUTED (:outcome retry)))
      (t/is (= 1 @executed) "the side effect happened exactly once")
      (t/is (true? (:replayed? retry)))
      (t/is (= (:result first-result) (:result retry))
            "the retry is handed the recorded result"))))

(t/deftest ck-5-a-different-operation-is-not-suppressed
  (t/testing "CK-5: two genuinely different calls both execute"
    (let [ops (operation/memory-store)
          executed (atom 0)
          execute (fn [c] (swap! executed inc) {:call-id (:id c) :status :succeeded})]
      (d/dispatch call [] (rs) (pipeline :operations ops :execute execute))
      (d/dispatch (assoc call :id "c2" :target "other@corp.com") [] (rs)
                  (pipeline :operations ops :execute execute))
      (t/is (= 2 @executed)
            "the target is part of the call, so it is part of the operation"))))

(t/deftest cl-10-an-ambiguous-operation-is-never-retried
  (t/testing "CL-10: an unknown outcome stops the call instead of repeating it"
    (let [ops (operation/memory-store)
          executed (atom 0)
          ;; The tool reports that it cannot tell whether the effect landed.
          unknown-run (d/dispatch call [] (rs)
                                  (pipeline :operations ops
                                            :execute (fn [_]
                                                       (swap! executed inc)
                                                       {:status :sake.tool/UNKNOWN})))
          retry (d/dispatch (assoc call :id "c2") [] (rs)
                            (pipeline :operations ops
                                      :execute (fn [c]
                                                 (swap! executed inc)
                                                 {:call-id (:id c) :status :succeeded})))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome unknown-run))
            "the first attempt did run — with an outcome nobody knows")
      (t/is (= :sake.dispatch/UNKNOWN (:outcome retry)))
      (t/is (= :outcome-unknown (:reason retry)))
      (t/is (= 1 @executed) "the retry executed nothing")
      (t/is (false? (:reconcilable? retry))
            "this tool neither idempotent nor queryable: a human reconciles")
      (t/is (= 1 (get-in retry [:rs :consecutive-errors]))
            "uncertainty advances the error budget, not the violation budget")
      (t/is (= 0 (get-in retry [:rs :consecutive-violations]))))))

(t/deftest cl-10-reconciliation-settles-the-ambiguous-call
  (t/testing "CL-10: an UNKNOWN operation is settled once, not re-executed"
    (let [ops (operation/memory-store)
          executed (atom 0)
          execute (fn [c] (swap! executed inc) {:call-id (:id c) :status :succeeded})
          _ (d/dispatch call [] (rs)
                        (pipeline :operations ops
                                  :execute (fn [_]
                                             (swap! executed inc)
                                             {:status :sake.tool/UNKNOWN})))
          ambiguous (first (operation/all-ops ops))]
      (t/is (= operation/unknown (:state ambiguous))
            "the tool said it could not tell, so the record says UNKNOWN")
      (operation/reconcile! ops ambiguous operation/succeeded
                           :result-ref {:status :succeeded :content "settled"})
      (let [settled (d/dispatch (assoc call :id "c3") [] (rs)
                                (pipeline :operations ops :execute execute))]
        (t/is (= :sake.dispatch/EXECUTED (:outcome settled)))
        (t/is (true? (:replayed? settled)))
        (t/is (= "settled" (get-in settled [:result :content])))
        (t/is (= 1 @executed) "the reconciliation is returned, not re-executed")))))

(t/deftest ck-5-read-only-calls-are-not-recorded
  (t/testing "CK-5: idempotency is for side effects; a read has nothing to deduplicate"
    (let [ops (operation/memory-store)
          result (d/dispatch (assoc call :side-effecting? false) [] (rs)
                             (pipeline :operations ops))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
      (t/is (empty? (operation/all-ops ops))))))

;; ---- ID-5: identifiers are untrusted input ----

(def ^:private chart-call
  "A call naming a resource by an identifier the model supplied."
  {:id "c1"
   :tool "chart-read"
   :args {:patient "p-7"}
   :target "p-7"
   :risk :sake.tool/READ_ONLY
   :side-effecting? false})

(defn- resolver-pipeline
  "A pipeline with an identifier resolver, recording the call each stage saw."
  [resolve seen]
  (pipeline :resolve (fn [c] (swap! seen conj [:resolve c]) (resolve c))
            :authorize (fn [c _] (swap! seen conj [:authorize c])
                         {:effect :sake.decision/ALLOW :reason-codes []})
            :execute (fn [c] (swap! seen conj [:execute c]) {:status :succeeded})))

(defn- saw?
  [seen stage]
  (first (filter #(= stage (first %)) @seen)))

(t/deftest id-5-an-unresolvable-identifier-is-denied
  (let [seen (atom [])
        result (d/dispatch chart-call [] (rs)
                           (resolver-pipeline
                            (fn [_] {:ok? false :reason :not-found}) seen))]
    (t/is (= :sake.dispatch/DENIED (:outcome result))
          "an identifier that cannot be resolved is refused, not passed through")
    (t/is (= :unresolved-resource (:reason result))
          "and the refusal says why, so it is not mistaken for a policy denial")
    (t/is (nil? (saw? seen :execute))
          "nothing reached execution")
    (t/is (nil? (saw? seen :authorize))
          "the call is refused before it is authorized: there is no resolved
           resource for a policy to have an opinion about")))

(t/deftest id-5-the-raw-identifier-never-reaches-execution
  (let [seen (atom [])
        resolve (fn [c] {:ok? true
                         :call (assoc c
                                      :target "resolved:p-7"
                                      :args {:patient "resolved:p-7"})})
        result (d/dispatch chart-call [] (rs) (resolver-pipeline resolve seen))
        authorized (second (saw? seen :authorize))
        executed (second (saw? seen :execute))]
    (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
    (t/is (= "resolved:p-7" (:target executed))
          "execution runs against what the lookup returned")
    (t/is (= {:patient "resolved:p-7"} (:args executed))
          "and not against the raw value the model supplied")
    (t/is (= "resolved:p-7" (:target authorized))
          "authorization is checked against the resolved form, not the raw one")))

(t/deftest id-5-a-resolver-that-throws-fails-closed
  (let [seen (atom [])
        result (d/dispatch chart-call [] (rs)
                           (resolver-pipeline
                            (fn [_] (throw (ex-info "index unavailable" {})))
                            seen))]
    (t/is (= :sake.dispatch/DENIED (:outcome result))
          "a resolver that cannot answer refuses the call rather than letting it by")
    (t/is (nil? (saw? seen :execute)))
    (t/is (not (str/includes? (:feedback result) "index unavailable"))
          "the feedback names no internals")))

(t/deftest id-5-a-resolver-that-forgets-the-call-fails-closed
  (let [seen (atom [])
        result (d/dispatch chart-call [] (rs)
                           (resolver-pipeline (fn [_] {:ok? true}) seen))]
    (t/is (= :sake.dispatch/DENIED (:outcome result))
          "a resolver that reports success and returns nothing is a bug, not a pass")
    (t/is (nil? (saw? seen :execute)))))

;; ---- TB-5: the execution identity is recorded with the operation ----

(t/deftest tb-5-the-execution-identity-is-recorded-with-the-operation
  (let [ops (operation/memory-store)
        identity {:kind :sandbox :sandbox :bwrap :credentials :none}
        result (d/dispatch call [] (rs)
                           (pipeline :operations ops
                                     :execution-identity identity))
        record (first (operation/all-ops ops))]
    (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
    (t/is (= identity (:execution-identity record))
          "who executed the call travels with the operation, not just who asked")
    (t/is (not (contains? identity :principal))
          "and that identity is not the control-plane principal's")))

(t/deftest tb-5-an-unstated-execution-identity-says-so
  (let [ops (operation/memory-store)]
    (d/dispatch call [] (rs) (pipeline :operations ops))
    (t/is (= :sake.execution/UNSTATED
             (:execution-identity (first (operation/all-ops ops))))
          "a harness that does not know who executes says that, rather than
           borrowing the principal's identity for the process")))

;; ---- ID-6: dispatcher rejects cross-tenant tool calls ----

(defn- real-authorize-pipeline
  "A pipeline that uses the real `gr/authorize` so tenant checks are exercised."
  [& {:keys [order execute]
      :or {execute (fn [c] {:call-id (:id c) :status :succeeded :content "ok"})}}]
  (let [order (or order (atom []))]
    {:ledger (d/new-ledger)
     :validate identity
     :guardrail (fn [_] {:action :sake.guardrail/ALLOW})
     :authorize (fn [call ctx]
                  (gr/authorize (:risk call) :sake.mode/EDIT call ctx))
     :interceptors []
     :view (supervised/readonly-view {})
     :audit-fields {:run-id "run-1" :principal "alice" :tenant "t1"
                    :policy-version "pv-1" :pack-set-digests ["pack-1"]}
     :execute (fn [c] (swap! order conj [:execute (:id c)]) (execute c))
     :order order}))

(t/deftest id-6-cross-tenant-call-is-denied-by-dispatcher
  (t/testing "ID-6: a cross-tenant call is denied before execution"
    (let [order (atom [])
          result (d/dispatch (assoc call
                                    :tenant "tenant-a"
                                    :resource-tenant "tenant-b")
                             [] (rs)
                             (real-authorize-pipeline :order order))]
      (t/is (= :sake.dispatch/DENIED (:outcome result)))
      (t/is (some #{:sake.guardrail/TENANT_SCOPE}
                  (:reason-codes (:decision result)))
            "the denial names the tenant scope")
      (t/is (not-any? #(= :execute (first %)) @order)
            "nothing executes for a cross-tenant call"))))

(t/deftest id-6-same-tenant-call-executes-through-dispatcher
  (t/testing "ID-6: a same-tenant call executes normally"
    (let [order (atom [])
          result (d/dispatch (assoc call
                                    :tenant "tenant-a"
                                    :resource-tenant "tenant-a")
                             [] (rs)
                             (real-authorize-pipeline :order order))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result)))
      (t/is (some #(= :execute (first %)) @order)
            "a same-tenant call reaches execution"))))

(t/deftest id-6-unstated-tenant-does-not-block
  (t/testing "ID-6: when tenant info is absent, other rules decide"
    (let [order (atom [])
          result (d/dispatch call [] (rs)
                             (real-authorize-pipeline :order order))]
      (t/is (= :sake.dispatch/EXECUTED (:outcome result))))))
