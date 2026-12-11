(ns moca.dispatcher
  "The tool-call data path (§3.3, §CL-9, §EV-1, §EV-3).

   One function owns the ordered checks a tool call passes through, so every
   path — including an interceptor rewrite — goes through the same code and no
   side effect happens without a durable audit record:

     call-id check → validate/canonicalize → [G] → [P]/[C]
                   → pre_tool_use interceptors → Ask → audit → execute

   A rewrite re-enters at validate, bounded by `:max-rewrite-depth`; exhausting
   the budget denies rather than executing a call that was never authorized in
   its final form."
  (:require [clojure.string :as str]
            [moca.audit :as audit]
            [moca.interceptor :as interceptor]
            [moca.run :as run]))

;; ---- Call-ID ledger (§CL-9) ----

(def max-call-id-chars
  "The width `CL-9` enforces on a call id: at most this many characters.

   64 is the protocol limit, not an arbitrary number, so it is named here and
   the pattern below is derived from it — the two halves cannot drift apart. An
   id longer than this is rejected as malformed; it is never truncated, since a
   truncated id would silently alias another call."
  64)

(def ^:private id-pattern
  "Allowed call-id shape: alphanumeric start, then alphanumeric or ._:-, and
   no longer than `max-call-id-chars` in total."
  (re-pattern (str "[A-Za-z0-9][A-Za-z0-9._:-]{0," (dec max-call-id-chars) "}")))

(defn new-ledger
  "A fresh per-run call ledger: ids already seen and the next expected call
   position."
  []
  (atom {:seen-ids #{} :next-seq 0}))

(defn- malformed-id? [id]
  (or (not (string? id))
      (str/blank? id)
      (nil? (re-matches id-pattern id))))

(defn check-call-id
  "CL-9: reject a malformed, duplicate, or out-of-order tool-call id.

   Pure over the ledger value. Returns {:ok? true} or
   {:ok? false, :reason (:malformed | :duplicate | :out-of-order),
    :feedback <string sent back to the model>}.

   `:seq` is optional; when a call declares its position it must be the
   expected next one, which is what makes a replayed or skipped turn
   detectable."
  [{:keys [id] seq-no :seq} {:keys [seen-ids next-seq]}]
  (cond
    (malformed-id? id)
    {:ok? false
     :reason :malformed
     :feedback "the call id is missing or malformed; use a short alphanumeric id"}

    (contains? seen-ids id)
    {:ok? false
     :reason :duplicate
     :feedback (str "the call id \"" id "\" was already used in this run")}

    (and (some? seq-no) (not= seq-no next-seq))
    {:ok? false
     :reason :out-of-order
     :feedback (str "the call id \"" id "\" arrived out of order (expected position "
                    next-seq ")")}

    :else
    {:ok? true}))

(defn- record-call!
  "Accept a call into the ledger so a repeat is detectable next turn."
  [ledger call]
  (swap! ledger (fn [{:keys [seen-ids next-seq]}]
                  {:seen-ids (conj seen-ids (:id call))
                   :next-seq (inc next-seq)})))

;; ---- Messages and audit helpers ----

(defn- feedback
  "A message safe to hand back to the model: no stack trace, no internal path."
  [message]
  (str "Rejected tool call: " message ". Nothing was executed."))

(defn- audit-record
  [pipeline event-type call decision]
  (let [fields (:audit-fields pipeline)]
    (audit/record :event-type event-type
                  :run-id (:run-id fields)
                  :trace-id (:trace-id fields)
                  :principal (:principal fields)
                  :tenant (:tenant fields)
                  :tool-name (:tool call)
                  :decision (:effect decision)
                  :taint-status (:taint-status fields)
                  :max-sensitivity (:max-sensitivity fields)
                  :policy-version (:policy-version fields)
                  :pack-set-digests (:pack-set-digests fields []))))

(defn- audit-best-effort!
  "Record an audit event whose action is already being refused. A failure here
   changes nothing (the call does not run), and `write-ahead!` has already
   recorded the failure itself."
  [pipeline event-type call decision]
  (when-let [auditor (:auditor pipeline)]
    (try
      (audit/write-ahead! auditor (audit-record pipeline event-type call decision))
      (catch Throwable _ nil))))

;; ---- Pipeline stages ----

(defn- validate-stage
  "Validate against the schema and canonicalize (TB-1, TB-2). Returns
   {:ok? true :call canonical} or {:ok? false :feedback msg}."
  [pipeline call]
  (if-let [validate (:validate pipeline)]
    (try
      {:ok? true :call (validate call)}
      (catch Throwable e
        {:ok? false :feedback (feedback (str "validation failed: " (.getMessage e))) }))
    {:ok? true :call call}))

(defn- guardrail-stage
  "[G]: :block, :escalate, or :allow."
  [pipeline call]
  (if-let [guardrail (:guardrail pipeline)]
    (let [{:keys [action reason-codes]} (guardrail call)]
      (cond
        (contains? #{:moca.guardrail/BLOCK :moca.guardrail/ABORT} action)
        {:stage :block :reason-codes reason-codes}

        (= :moca.guardrail/ESCALATE action)
        {:stage :escalate :reason-codes reason-codes}

        :else
        {:stage :allow}))
    {:stage :allow}))

(defn- attempt
  "One full pass: validate → [G] → [P]/[C] → interceptors.

   Returns {:outcome kw, ...} when the call stops, or {:pass {...}} when a
   decision was reached."
  [pipeline call ctx]
  (let [{:keys [ok?] canonical :call validation-message :feedback}
        (validate-stage pipeline call)]
    (if-not ok?
      {:outcome :moca.dispatch/REJECTED
       :reason :invalid-call
       :feedback validation-message}
      (let [guard (guardrail-stage pipeline canonical)]
        (case (:stage guard)
          :block
          {:outcome :moca.dispatch/DENIED
           :reason :guardrail-block
           :call canonical
           :decision {:effect :moca.decision/DENY
                      :reason-codes (:reason-codes guard)
                      :prompt? false}
           :feedback (feedback "a guardrail blocked this call")}

          :escalate
          {:pass {:call canonical
                  :decision {:effect :moca.decision/ASK
                             :reason-codes (:reason-codes guard)
                             :prompt? true}
                  :rewrite? false
                  :failures []}}

          :allow
          (let [decision ((:authorize pipeline) canonical ctx)
                {:keys [call decision rewrite? failures]}
                (interceptor/run (:interceptors pipeline) canonical decision (:view pipeline))]
            {:pass {:call call
                    :decision decision
                    :rewrite? (boolean rewrite?)
                    :failures failures}}))))))

;; ---- Outcome construction ----

(defn- next-run-state
  [rs outcome]
  (case outcome
    :moca.dispatch/EXECUTED (update rs :iteration inc)
    :moca.dispatch/ASKED (if (run/legal-transition? (:status rs) run/paused-approval)
                           (run/transition rs run/paused-approval)
                           rs)
    (update rs :consecutive-violations inc)))

(defn- deny-outcome
  [pipeline call decision rs failures reason message]
  (audit-best-effort! pipeline :moca.event/TOOL_BLOCKED call decision)
  {:outcome :moca.dispatch/DENIED
   :reason reason
   :call call
   :decision decision
   :failures failures
   :feedback message
   :rs (next-run-state rs :moca.dispatch/DENIED)})

(defn- blocked-outcome
  [call decision rs message]
  {:outcome :moca.dispatch/BLOCKED
   :reason :audit-write-failed
   :call call
   :decision decision
   :failures []
   :feedback message
   :rs (next-run-state rs :moca.dispatch/BLOCKED)})

(defn- ask-outcome
  "Pause for approval. The approval prompt is itself audit-critical (EV-3), so
   if it cannot be recorded the run blocks instead of asking."
  [pipeline call decision rs failures]
  (if-let [check (:check pipeline)]
    (let [mint (fn [] (check call decision))
          outcome (if-let [auditor (:auditor pipeline)]
                    (audit/guarded auditor
                                   (audit-record pipeline :moca.event/APPROVAL_REQUIRED
                                                 call decision)
                                   mint)
                    {:blocked? false :value (mint)})]
      (if (:blocked? outcome)
        (blocked-outcome call decision rs (feedback "the approval could not be recorded"))
        {:outcome :moca.dispatch/ASKED
         :reason :approval-required
         :call call
         :decision decision
         :checkpoint (:value outcome)
         :failures failures
         :rs (next-run-state rs :moca.dispatch/ASKED)}))
    {:outcome :moca.dispatch/ASKED
     :reason :approval-required
     :call call
     :decision decision
     :failures failures
     :rs (next-run-state rs :moca.dispatch/ASKED)}))

(defn- execute-outcome
  "Execute an allowed call. A side-effecting call is audit-written ahead of
   execution; if that write fails the call is blocked (EV-3)."
  [pipeline call decision rs failures]
  (if-let [execute (:execute pipeline)]
    (if (and (:side-effecting? call) (:auditor pipeline))
      (let [outcome (audit/guarded (:auditor pipeline)
                                   (audit-record pipeline :moca.event/SIDE_EFFECT
                                                 call decision)
                                   (fn [] (execute call)))]
        (if (:blocked? outcome)
          (blocked-outcome call decision rs nil)
          {:outcome :moca.dispatch/EXECUTED
           :call call
           :decision decision
           :result (:value outcome)
           :audit (:audit outcome)
           :failures failures
           :rs (next-run-state rs :moca.dispatch/EXECUTED)}))
      {:outcome :moca.dispatch/EXECUTED
       :call call
       :decision decision
       :result (execute call)
       :failures failures
       :rs (next-run-state rs :moca.dispatch/EXECUTED)})
    {:outcome :moca.dispatch/EXECUTED
     :call call
     :decision decision
     :failures failures
     :rs (next-run-state rs :moca.dispatch/EXECUTED)}))

;; ---- Dispatch ----

(defn dispatch
  "Run one tool call through the data path.

   `pipeline` supplies the seams (all optional except `:ledger`,
   `:validate`, and `:authorize`):

     :ledger            atom from `new-ledger`
     :validate          fn call → canonical call, throws on invalid input
     :guardrail         fn call → {:action :moca.guardrail/.. :reason-codes [..]}
     :authorize         fn call ctx → Decision
     :interceptors      ordered interceptors
     :view              read-only view handed to interceptors
     :auditor           moca.audit auditor (enables write-ahead)
     :audit-fields      run-id/trace-id/principal/tenant/policy-version/...
     :check             fn [call decision] → checkpoint (enables durable Ask)
     :execute           fn call → ToolResult
     :max-rewrite-depth bound on rewrite re-entry

   Returns {:outcome kw, :rs <next RunState>, plus :call, :decision, :result,
   :checkpoint, :feedback, :audit, :failures as applicable}. Outcomes:
   :EXECUTED, :DENIED, :ASKED, :REJECTED, :BLOCKED.

   An unrecognized decision effect is treated as a denial: an effect the kernel
   does not understand must never reach the execute branch."
  [call ctx rs pipeline]
  (let [id-check (check-call-id call @(:ledger pipeline))
        max-depth (or (:max-rewrite-depth pipeline) 3)]
    (if-not (:ok? id-check)
      {:outcome :moca.dispatch/REJECTED
       :reason (:reason id-check)
       :call call
       :feedback (feedback (:feedback id-check))
       :rs (next-run-state rs :moca.dispatch/REJECTED)}

      (do
        (record-call! (:ledger pipeline) call)
        (loop [call call depth 0]
          (let [result (attempt pipeline call ctx)]
            (if-not (contains? result :pass)
              (assoc result :rs (next-run-state rs (:outcome result)))
              (let [{:keys [call decision rewrite? failures]} (:pass result)]
                (cond
                  (and rewrite? (< depth max-depth))
                  (recur call (inc depth))

                  rewrite?
                  (deny-outcome pipeline call
                                {:effect :moca.decision/DENY
                                 :reason-codes [:moca.guardrail/GUARDRAIL_ERROR]
                                 :prompt? false}
                                rs failures :rewrite-depth-exhausted
                                (feedback "the call was rewritten too many times"))

                  :else
                  (case (:effect decision)
                    :moca.decision/DENY
                    (deny-outcome pipeline call decision rs failures
                                  :permission-denied
                                  (feedback "authorization denied this call"))

                    :moca.decision/ASK
                    (ask-outcome pipeline call decision rs failures)

                    :moca.decision/ALLOW
                    (execute-outcome pipeline call decision rs failures)

                    ;; Fail closed on an effect we do not understand.
                    (deny-outcome pipeline call
                                  {:effect :moca.decision/DENY
                                   :reason-codes [:moca.guardrail/GUARDRAIL_ERROR]
                                   :prompt? false}
                                  rs failures :unknown-effect
                                  (feedback "the policy decision was not understood"))))))))))))
