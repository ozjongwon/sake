(ns sake.core-loop
  "Core Loop (§3.1 of docs/ARCHITECTURE.md).
   Orchestrates one agent run, owns Context and RunState.
   Seams (injected, replaceable): build-request, llm-call, validate-call,
   authorize-call, execute-call, append-result, compact, summarize,
   memory-store. All side effects and policy decisions flow through seams so
   the loop stays pure and testable. Compaction is triggered in this loop
   before build-request: when utilization reaches cfg/compaction-trigger-ratio,
   (:compact seams) is called with :window-chars (cfg/window-chars) and
   :summarize ((:summarize seams)). A TARGET_MISSED throw aborts the run;
   BELOW_TRIGGER cannot occur because should-compact? is checked first.
   Memory re-validation is checked before build-request: when the memory store
   has records past their absolute age, they are surfaced as re-validation
   notices in the context and the loop offers an Ask-class pause."
  (:require [sake.compaction :as cp]
            [sake.config :as cfg]
            [sake.memory :as mem]
            [sake.types :as types]))

(defn stop-condition-reached?
  "CL-2: enforce stop conditions — max iterations, consecutive violation/error
   limits. (Wall-clock is modelled by the harness host, not the loop.)"
  [rs config]
  (or (>= (:iteration rs) (:max-iterations config))
      (>= (:consecutive-violations rs) (:max-consecutive-violations config))
      (>= (:consecutive-errors rs) (:max-consecutive-errors config))))

(defn process-turn
  "CL-1/CL-3: one model turn. At most one tool call per turn.
   Before building the request, checks utilization and compacts if above the
   trigger. Checks memory re-validation: records past their absolute age are
   surfaced as re-validation notices and the loop offers an Ask-class pause.
   A TARGET_MISSED from compaction aborts the run.
   Returns {:ctx, :rs, :result, :stopped?}."
  [ctx rs config seams]
  (when (stop-condition-reached? rs config)
    {:ctx ctx
     :rs (assoc rs :status :sake.run/STOPPED)
     :result :stopped
     :stopped? true})

  (let [total-chars (reduce + (map #(count (:content %)) ctx))
        utilization (cp/utilization total-chars cfg/window-chars)
        compaction-result (when (cp/should-compact? utilization)
                            (try
                              ((:compact seams) {:items ctx} utilization
                                                {:window-chars cfg/window-chars
                                                 :summarize (:summarize seams)})
                              (catch clojure.lang.ExceptionInfo e
                                (let [type (:type (ex-data e))]
                                  (cond
                                    (= type :sake.compaction/TARGET_MISSED)
                                    {:stop true :ctx ctx
                                     :rs (assoc rs :status :sake.run/ABORTED)
                                     :result :sake.loop/ABORTED}

                                    (= type :sake.compaction/BELOW_TRIGGER)
                                    {:stop true :ctx ctx
                                     :rs (assoc rs :status :sake.run/ABORTED)
                                     :result :sake.loop/ABORTED}

                                    :else (throw e))))))]

    (if (:stop compaction-result)
      (let [{:keys [ctx rs result]} compaction-result]
        {:ctx ctx :rs rs :result result :stopped? true})

      (let [ctx (if compaction-result
                  (cp/rehydration-items compaction-result)
                  ctx)
            revalidation-result (when-let [store (:memory-store seams)]
                                  (try
                                    (let [scope {:principal (:principal rs)
                                                 :tenant (:tenant rs)
                                                 :max-sensitivity :sake.sensitivity/RESTRICTED_PHI_PII}]
                                      {:notices (mem/revalidation-required store scope)})
                                    (catch Throwable _
                                      {:stop true :ctx ctx
                                       :rs (assoc rs :status :sake.run/ABORTED)
                                       :result :sake.loop/ABORTED})))]
        (if (:stop revalidation-result)
          (let [{:keys [ctx rs result]} revalidation-result]
            {:ctx ctx :rs rs :result result :stopped? true})

          (let [notices (:notices revalidation-result)
                ctx (if (seq notices)
                      (assoc ctx :tail-state (assoc (:tail-state ctx)
                                                    :revalidation-notices notices))
                      ctx)]
            (if (seq notices)
              ;; Surface re-validation as an Ask-class pause: the model is told
              ;; memory is pending re-validation rather than being handed it as
              ;; fact. At most once per record per run — the store stamps
              ;; :revalidation-required-at so repeat calls don't re-announce.
              {:ctx ctx
               :rs rs
               :result :sake.loop/ASKED
               :stopped? false}

              (let [request ((:build-request seams) ctx rs)
                    response ((:llm-call seams) request)
                    kind     (:kind response)]
                (cond
                  (= kind :sake.response/FINAL_ANSWER)
                  ;; CL-5: final answer only after required tool operations
                  ;; known state. CL-4: durable commit before status becomes
                  ;; completed. The answer travels in the state so committing
                  ;; the state *is* committing the answer: a crash before that
                  ;; commit leaves nothing a restart could report as a result
                  ;; (§SM-4).
                  {:ctx ctx
                   :rs (assoc rs
                              :status :sake.run/COMPLETED
                              :final-response (:answer response)
                              ;; CF-2: assistant response inherits the max
                              ;; sensitivity of the context items it was
                              ;; derived from, at derivation time.
                              :final-response-sensitivity
                              (or (apply types/derived-sensitivity
                                         (keep :sensitivity ctx))
                                  :sake.sensitivity/INTERNAL))
                   :result (:answer response)
                   :stopped? true}

                  (= kind :sake.response/TOOL_CALL)
                  (let [call (:call response)]
                    (if-let [dispatch-call (:dispatch-call seams)]
                      ;; Delegated path: sake.dispatcher owns ids,
                      ;; guardrails, permissions, interceptors, checkpoints,
                      ;; and audit ordering.
                      (let [{dispatched :outcome rs' :rs dispatched-result :result}
                            (dispatch-call ctx rs call)]
                        (case dispatched
                          :sake.dispatch/EXECUTED
                          {:ctx ((:append-result seams) ctx dispatched-result)
                           :rs rs' :result dispatched-result :stopped? false}

                          :sake.dispatch/ASKED
                          {:ctx ctx :rs rs' :result :sake.loop/ASKED :stopped? false}

                          ;; The previous attempt's outcome is unknowable:
                          ;; nothing ran and nothing is reported as having run.
                          ;; The run stops rather than guessing — a harness
                          ;; that keeps turning after an ambiguous side effect
                          ;; is one that cannot say what it has done (§CL-10).
                          :sake.dispatch/UNKNOWN
                          {:ctx ctx :rs rs' :result :sake.loop/UNKNOWN :stopped? true}

                          :sake.dispatch/DENIED
                          {:ctx ctx :rs rs' :result :sake.loop/DENIED :stopped? false}

                          :sake.dispatch/REJECTED
                          {:ctx ctx :rs rs' :result :sake.loop/REJECTED :stopped? false}

                          :sake.dispatch/BLOCKED
                          {:ctx ctx :rs rs' :result :sake.loop/BLOCKED :stopped? false}

                          ;; An outcome the loop does not understand must not
                          ;; continue.
                          {:ctx ctx
                           :rs (update rs' :consecutive-errors inc)
                           :result :sake.loop/BLOCKED
                           :stopped? false}))

                      ;; Legacy in-loop path, retained for callers that have
                      ;; not wired the dispatcher (Stage 1 seams).
                      (let [validation  ((:validate-call seams) call)
                            decision    ((:authorize-call seams) call validation)
                            effect      (:effect decision)]
                        (cond
                          (= effect :sake.decision/DENY)
                          ;; Sanitized feedback to LLM; count as a violation.
                          {:ctx ctx
                           :rs (update rs :consecutive-violations inc)
                           :result :sake.loop/DENIED
                           :stopped? false}

                          (= effect :sake.decision/ASK)
                          ;; In-process, non-durable Ask (Stage 1, G4).
                          ;; Durable checkpoints come from the dispatcher
                          ;; path above.
                          {:ctx ctx :rs rs :result :sake.loop/ASKED :stopped? false}

                          :else
                          ;; ALLOW: execute one tool call (CL-3).
                          (let [result ((:execute-call seams) call)
                                ctx'   ((:append-result seams) ctx result)
                                rs'    (assoc rs :iteration (inc (:iteration rs)))]
                            {:ctx ctx' :rs rs' :result result :stopped? false})))))

                  :else
                  {:ctx ctx :rs rs :result :sake.response/UNKNOWN :stopped? false})))))))))

(defn run-harness
  "CL-4/CL-5: run until a terminal state. Commit before completed; a crash
   before commit never yields completed (the commit is the status transition
   to :sake.run/COMPLETED inside process-turn). Returns [result, rs]."
  [ctx rs config seams]
  (loop [ctx ctx
         rs rs]
    (if (stop-condition-reached? rs config)
      [nil (assoc rs :status :sake.run/STOPPED)]
      (let [{:keys [ctx rs result stopped?]}
            (process-turn ctx rs config seams)]
        (if stopped?
          [result rs]
          (recur ctx rs))))))
