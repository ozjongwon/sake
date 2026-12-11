(ns moca.core-loop
  "Core Loop (§3.1 of docs/ARCHITECTURE.md).
   Orchestrates one agent run, owns Context and RunState.
   Seams (injected, replaceable): build-request, llm-call, validate-call,
   authorize-call, execute-call, append-result, compact. All side effects and
   policy decisions flow through seams so the loop stays pure and testable.")

(defn stop-condition-reached?
  "CL-2: enforce stop conditions — max iterations, consecutive violation/error
   limits. (Wall-clock is modelled by the harness host, not the loop.)"
  [rs config]
  (or (>= (:iteration rs) (:max-iterations config))
      (>= (:consecutive-violations rs) (:max-consecutive-violations config))
      (>= (:consecutive-errors rs) (:max-consecutive-errors config))))

(defn process-turn
  "CL-1/CL-3: one model turn. At most one tool call per turn.
   Returns {:ctx, :rs, :result, :stopped?}."
  [ctx rs config seams]
  (when (stop-condition-reached? rs config)
    {:ctx ctx
     :rs (assoc rs :status :moca.run/STOPPED)
     :result :stopped
     :stopped? true})

  (let [request ((:build-request seams) ctx rs)
        response ((:llm-call seams) request)
        kind     (:kind response)]
    (cond
      (= kind :moca.response/FINAL_ANSWER)
      ;; CL-5: final answer only after required tool operations known state.
      ;; CL-4: durable commit before status becomes completed. The answer
      ;; travels in the state so committing the state *is* committing the
      ;; answer: a crash before that commit leaves nothing a restart could
      ;; report as a result (§SM-4).
      {:ctx ctx
       :rs (assoc rs
                  :status :moca.run/COMPLETED
                  :final-response (:answer response))
       :result (:answer response)
       :stopped? true}

      (= kind :moca.response/TOOL_CALL)
      (let [call (:call response)]
        (if-let [dispatch-call (:dispatch-call seams)]
          ;; Delegated path: moca.dispatcher owns ids, guardrails, permissions,
          ;; interceptors, checkpoints, and audit ordering.
          (let [{dispatched :outcome rs' :rs dispatched-result :result}
                (dispatch-call ctx rs call)]
            (case dispatched
              :moca.dispatch/EXECUTED
              {:ctx ((:append-result seams) ctx dispatched-result)
               :rs rs' :result dispatched-result :stopped? false}

              :moca.dispatch/ASKED
              {:ctx ctx :rs rs' :result :moca.loop/ASKED :stopped? false}

              ;; The previous attempt's outcome is unknowable: nothing ran and
              ;; nothing is reported as having run. The run stops rather than
              ;; guessing — a harness that keeps turning after an ambiguous
              ;; side effect is one that cannot say what it has done (§CL-10).
              :moca.dispatch/UNKNOWN
              {:ctx ctx :rs rs' :result :moca.loop/UNKNOWN :stopped? true}

              :moca.dispatch/DENIED
              {:ctx ctx :rs rs' :result :moca.loop/DENIED :stopped? false}

              :moca.dispatch/REJECTED
              {:ctx ctx :rs rs' :result :moca.loop/REJECTED :stopped? false}

              :moca.dispatch/BLOCKED
              {:ctx ctx :rs rs' :result :moca.loop/BLOCKED :stopped? false}

              ;; An outcome the loop does not understand must not continue.
              {:ctx ctx
               :rs (update rs' :consecutive-errors inc)
               :result :moca.loop/BLOCKED
               :stopped? false}))

          ;; Legacy in-loop path, retained for callers that have not wired the
          ;; dispatcher (Stage 1 seams).
          (let [validation  ((:validate-call seams) call)
                decision    ((:authorize-call seams) call validation)
                effect      (:effect decision)]
            (cond
              (= effect :moca.decision/DENY)
              ;; Sanitized feedback to LLM; count as a violation.
              {:ctx ctx
               :rs (update rs :consecutive-violations inc)
               :result :moca.loop/DENIED
               :stopped? false}

              (= effect :moca.decision/ASK)
              ;; In-process, non-durable Ask (Stage 1, G4). Durable checkpoints
              ;; come from the dispatcher path above.
              {:ctx ctx :rs rs :result :moca.loop/ASKED :stopped? false}

              :else
              ;; ALLOW: execute one tool call (CL-3).
              (let [result ((:execute-call seams) call)
                    ctx'   ((:append-result seams) ctx result)
                    rs'    (assoc rs :iteration (inc (:iteration rs)))]
                {:ctx ctx' :rs rs' :result result :stopped? false})))))

      :else
      {:ctx ctx :rs rs :result :moca.response/UNKNOWN :stopped? false})))

(defn run-harness
  "CL-4/CL-5: run until a terminal state. Commit before completed; a crash
   before commit never yields completed (the commit is the status transition
   to :moca.run/COMPLETED inside process-turn). Returns [result, rs]."
  [ctx rs config seams]
  (loop [ctx ctx
         rs rs]
    (if (stop-condition-reached? rs config)
      [nil (assoc rs :status :moca.run/STOPPED)]
      (let [{:keys [ctx rs result stopped?]}
            (process-turn ctx rs config seams)]
        (if stopped?
          [result rs]
          (recur ctx rs))))))
