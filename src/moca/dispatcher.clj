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
            [moca.operation :as operation]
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

(defn- resolve-stage
  "Resolve the call's identifiers through an authorized lookup (§ID-5).

   A model-supplied identifier is untrusted input: it names a resource, it does
   not prove one exists or that this caller may act on it. The resolver is where
   that is settled, and it fails closed.

   The kernel deliberately does not inspect *which* field the resolver rewrote —
   that is the tool's business. What it guarantees is narrower and enough: what
   proceeds to authorization and execution is what the lookup returned, so the
   raw form cannot reach either."
  [pipeline call]
  (if-let [resolve (:resolve pipeline)]
    (try
      (let [resolved (resolve call)]
        (if-let [resolved-call (and (:ok? resolved) (:call resolved))]
          {:ok? true :call resolved-call}
          ;; A resolver that reports success and returns nothing is a bug.
          ;; Failing closed is the only reading that is not a bypass.
          {:ok? false :reason :resolver-error}))
      (catch Throwable _
        {:ok? false :reason :resolver-error}))
    {:ok? true :call call}))

(defn- attempt
  "One full pass: validate → resolve → [G] → [P]/[C] → interceptors.

   Returns {:outcome kw, ...} when the call stops, {:block {...}} when it is
   refused after canonicalization — which is what lets the refusal be audited as
   a block — or {:pass {...}} when a decision was reached."
  [pipeline call ctx]
  (let [{:keys [ok?] canonical :call validation-message :feedback}
        (validate-stage pipeline call)]
    (if-not ok?
      {:outcome :moca.dispatch/REJECTED
       :reason :invalid-call
       :feedback validation-message}
      (let [resolution (resolve-stage pipeline canonical)]
        (if-not (:ok? resolution)
          {:block {:call canonical
                   :decision {:effect :moca.decision/DENY
                              :reason-codes [:moca.guardrail/RESOURCE_UNRESOLVED]
                              :prompt? false}
                   :reason :unresolved-resource
                   :message (feedback "the resource identifier could not be resolved")}}
          (let [canonical (:call resolution)
                guard (guardrail-stage pipeline canonical)]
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
                        :failures failures}}))))))))

;; ---- Outcome construction ----

(defn- next-run-state
  [rs outcome]
  (case outcome
    :moca.dispatch/EXECUTED (update rs :iteration inc)
    :moca.dispatch/ASKED (if (run/legal-transition? (:status rs) run/paused-approval)
                           (run/transition rs run/paused-approval)
                           rs)
    ;; An unknown outcome is the harness's uncertainty, not a model violation:
    ;; it advances the error budget, which is the counter that ends a run that
    ;; is going nowhere (§CL-2).
    :moca.dispatch/UNKNOWN (update rs :consecutive-errors inc)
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

(defn- operation-record
  "The `PREPARED` record for a call about to run (§CK-5, §TB-5).

   The execution identity is recorded with the operation because who *ran* the
   call is not who it was run for. A deployment that supplies none gets
   `:moca.execution/UNSTATED`, which says the harness did not know rather than
   borrowing the principal's identity for the process."
  [pipeline call]
  (let [fields (:audit-fields pipeline)]
    (operation/record :principal (:principal fields)
                      :tenant (:tenant fields)
                      :run-id (:run-id fields)
                      :call call
                      :execution-identity (get pipeline :execution-identity
                                               :moca.execution/UNSTATED))))

(defn- replay-outcome
  "The operation already finished: hand back what it recorded, execute nothing
   (§CK-5). This is what makes a retried call a lookup rather than a second
   side effect."
  [call decision rs failures record]
  {:outcome :moca.dispatch/EXECUTED
   :replayed? true
   :call call
   :decision decision
   :result (:result-ref record)
   :operation record
   :failures failures
   :rs (next-run-state rs :moca.dispatch/EXECUTED)})

(defn- ambiguous-outcome
  "The operation's outcome is not knowable: nothing runs, and nothing may be
   reported as a success (§CL-10, §CK-6).

   `:reconcilable?` says whether a status query can settle it; when it cannot,
   a human has to, and automatic retry is forbidden."
  [call decision rs failures record]
  {:outcome :moca.dispatch/UNKNOWN
   :reason :outcome-unknown
   :call call
   :decision decision
   :operation record
   :reconcilable? (operation/reconcilable? call)
   :failures failures
   :feedback (feedback
              "a previous attempt at this call has an unknown outcome; it was not retried")
   :rs (next-run-state rs :moca.dispatch/UNKNOWN)})

(defn- tracked-execute
  "Claim the operation, run it once, and record the outcome (§CK-5).

   Claiming before executing is what makes the record honest: a crash between
   the claim and the outcome write leaves `EXECUTING`, which recovery turns into
   `UNKNOWN` rather than into a lost fact.

   A tool that may have been accepted must say so in its result (`:status
   :unknown`); an exception is recorded as `FAILED`, because a throw is the
   shape of a call that never reached the remote."
  [ops record execute call]
  (let [{claimed :record claimed? :claimed?} (operation/begin-op! ops record)]
    (when-not claimed?
      ;; Lost the claim between the readiness check and the claim itself:
      ;; refusing beats executing twice.
      (throw (ex-info "the operation was claimed by another attempt"
                      {:type :moca.operation/ALREADY_CLAIMED
                       :idem-key (:idem-key record)})))
    (let [result (try
                   (execute call)
                   (catch Throwable t
                     (operation/finish! ops claimed operation/failed
                                        :result-ref {:status :failed
                                                     :error (str t)})
                     (throw t)))
          status (:status result)]
      (cond
        (contains? #{:moca.tool/UNKNOWN :unknown} status)
        (do (operation/mark-unknown! ops claimed) result)

        (contains? #{:moca.tool/FAILED :failed} status)
        (do (operation/finish! ops claimed operation/failed :result-ref result) result)

        :else
        (do (operation/finish! ops claimed operation/succeeded :result-ref result) result)))))

(defn- execute-outcome
  "Execute an allowed call.

   A side-effecting call is audit-written ahead of execution; if that write
   fails the call is blocked (EV-3). With an `:operations` store, a
   side-effecting call is additionally keyed by its idempotency key, so a
   repeat returns the recorded result instead of executing and an ambiguous
   operation runs nothing (§CK-5, §CK-6, §CL-10).

   The order is deliberate: the readiness check happens *before* the write-ahead
   record (a replay must not be audited as a side effect that never happened),
   and the claim happens after it (a failed audit write must not leave an
   `EXECUTING` record for a call that never ran)."
  [pipeline call decision rs failures]
  (if-let [execute (:execute pipeline)]
    (if-let [ops (when (and (:operations pipeline) (:side-effecting? call))
                   (:operations pipeline))]
      (let [record   (operation-record pipeline call)
            existing (operation/fetch-op ops (:idem-key record))]
        (case (operation/status-of existing)
          :replay    (replay-outcome call decision rs failures existing)
          :ambiguous (ambiguous-outcome call decision rs failures existing)
          (let [run     (fn [] (tracked-execute ops record execute call))
                outcome (if-let [auditor (:auditor pipeline)]
                          (audit/guarded auditor
                                         (audit-record pipeline :moca.event/SIDE_EFFECT
                                                       call decision)
                                         run)
                          {:blocked? false :value (run)})]
            (if (:blocked? outcome)
              (blocked-outcome call decision rs nil)
              {:outcome :moca.dispatch/EXECUTED
               :call call
               :decision decision
               :result (:value outcome)
               :operation (operation/fetch-op ops (:idem-key record))
               :failures failures
               :rs (next-run-state rs :moca.dispatch/EXECUTED)}))))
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
         :rs (next-run-state rs :moca.dispatch/EXECUTED)}))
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
     :resolve           fn call → {:ok? true, :call resolved} (or {:ok? false}),
                        the authorized lookup user-supplied identifiers go
                        through (ID-5); absent means no resolution is needed
     :guardrail         fn call → {:action :moca.guardrail/.. :reason-codes [..]}
     :authorize         fn call ctx → Decision
     :interceptors      ordered interceptors
     :view              read-only view handed to interceptors
     :auditor           moca.audit auditor (enables write-ahead)
     :audit-fields      run-id/trace-id/principal/tenant/policy-version/...
     :operations        moca.operation/OperationStore; enables idempotency
     :check             fn [call decision] → checkpoint (enables durable Ask)
     :execute           fn call → ToolResult
     :max-rewrite-depth bound on rewrite re-entry

   Returns {:outcome kw, :rs <next RunState>, plus :call, :decision, :result,
   :checkpoint, :feedback, :audit, :operation, :failures as applicable}.
   Outcomes: :EXECUTED, :DENIED, :ASKED, :REJECTED, :BLOCKED, :UNKNOWN.

   `:UNKNOWN` is a side-effecting call whose previous attempt has an unknowable
   outcome: nothing ran, nothing is claimed to have run, and the caller must
   reconcile rather than retry (CL-10).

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
            (cond
              ;; A stage that refuses after canonicalization. Routed through
              ;; `deny-outcome` so the refusal is audited as a block rather than
              ;; disappearing because it happened outside the decision path.
              (contains? result :block)
              (let [{:keys [call decision reason message]} (:block result)]
                (deny-outcome pipeline call decision rs [] reason message))

              (not (contains? result :pass))
              (assoc result :rs (next-run-state rs (:outcome result)))

              :else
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
