(ns moca.event-bus
  "Event Bus interface layer (§EV-2/4/6, §OB-1/2/3).
   Defines the EventBus/Observer protocols so the in-process default can be
   swapped for Kafka, RabbitMQ, etc. without touching callers.
   Observers are outside the data path; their failure does not affect the run.
   Payloads are redacted and sensitivity-filtered before emission."
  (:require [moca.audit :as audit]))

;; ---- Event types ----

(def event-types
  "Event types the bus carries (§3.5). Includes the audit-facing kinds so a
   caller never needs an event the bus cannot express."
  #{:moca.event/RUN_START
    :moca.event/LLM_REQUEST
    :moca.event/LLM_RESPONSE
    :moca.event/GUARDRAIL_DECISION
    :moca.event/PRE_TOOL_USE
    :moca.event/POST_TOOL_USE
    :moca.event/APPROVAL_REQUIRED
    :moca.event/APPROVAL_RESOLVED
    :moca.event/TAINT_TRANSITION
    :moca.event/SENSITIVITY_TRANSITION
    :moca.event/PACK_LOADED
    :moca.event/PACK_REVOKED
    :moca.event/COMPACTION
    :moca.event/SKILL_LOADED
    :moca.event/CONTEXT_PROVIDER_ERROR
    :moca.event/TOOL_BLOCKED
    :moca.event/SIDE_EFFECT
    :moca.event/AUDIT_WRITE_FAILED
    :moca.event/MEMORY_WRITE
    :moca.event/MEMORY_REVALIDATION_REQUIRED
    :moca.event/MEMORY_DELETE
    :moca.event/STOP})

(def audit-critical-event-types
  "Event types that must be audit-written ahead of their action (§EV-3). The
   audit store is the authority; the bus must be able to carry everything it
   demands, which `moca.run-state-test` asserts."
  audit/critical-event-types)

;; ---- Terminal statuses ----

(def terminal-statuses
  #{:moca.run/COMPLETED
    :moca.run/STOPPED
    :moca.run/ABORTED})

;; ---- Observer protocol ----

(defprotocol Observer
  "An observer that receives events (§EV-2). Observers are isolated;
   their failure does not affect the run."
  (on-event [this event]
            "Handle an event. Implementations should not throw."))

;; ---- EventBus protocol ----

(defprotocol EventBus
  "The event bus interface. Implementations may be in-process, Kafka,
   RabbitMQ, etc. Callers program to this protocol, not a concrete class."
  (subscribe! [this observer]
              "Register an observer (§EV-2). Returns the bus.")
  (unsubscribe! [this observer]
                "Remove a previously registered observer. Returns the bus.")
  (emit! [this event]
         "Emit an event to all subscribers. Payload is redacted before
          emission (§EV-4, §OB-3). Observer failures are isolated (§EV-2).")
  (emit-run-start! [this run_id opts]
                   "Emit a run_start event with required fields (§OB-1).
                    opts is a map: {:trace_id, :parent_run_id, :principal, :tenant}")
  (emit-stop! [this run_id status opts]
              "Emit a terminal stop event carrying terminal status
               (§EV-6, SM-5). Status must be COMPLETED/STOPPED/ABORTED.
               opts is a map: {:trace_id}"))

;; ---- In-process implementation (reify) ----

(defn make-event-bus
  "Build an in-process event bus with optional redaction function (§EV-4, §OB-3).
   The redact-fn transforms an event map before it reaches observers.
   Returns a value satisfying the EventBus protocol."
  [& {:keys [redact-fn]
      :or {redact-fn identity}}]
  (let [observers (atom [])]
    (reify EventBus
      (subscribe! [this observer]
        (swap! observers conj observer)
        this)

      (unsubscribe! [this observer]
        (swap! observers #(remove #{observer} %))
        this)

      (emit! [this event]
        (let [with-ts (if (contains? event :timestamp)
                        event
                        (assoc event :timestamp (System/currentTimeMillis)))
              redacted (redact-fn with-ts)
              subs @observers]
          (doseq [obs subs]
            (try
              (on-event obs redacted)
              (catch Throwable _)))
          nil))

      (emit-run-start! [this run_id opts]
        (emit! this {:event_type :moca.event/RUN_START
                     :run_id run_id
                     :trace_id (:trace_id opts)
                     :parent_run_id (:parent_run_id opts)
                     :principal (:principal opts)
                     :tenant (:tenant opts)
                     :timestamp (System/currentTimeMillis)}))

      (emit-stop! [this run_id status opts]
        (when-not (contains? terminal-statuses status)
          (throw (ex-info (str "Non-terminal status: " status) {:status status})))
        (emit! this {:event_type :moca.event/STOP
                     :run_id run_id
                     :trace_id (:trace_id opts)
                     :status status
                     :timestamp (System/currentTimeMillis)})))))
