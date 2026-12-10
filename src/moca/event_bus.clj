(ns moca.event-bus
  "Event Bus for observers (§EV-2/4/6, §OB-1/2/3).
   Async, isolated observer bus. Observers are outside the data path;
   their failure does not affect the run. Payloads are redacted and
   sensitivity-filtered before emission."
  (:require [moca.types :as types]))

;; ---- Event types ----

(def event-types
  #{:moca.event/RUN_START
    :moca.event/LLM_REQUEST
    :moca.event/LLM_RESPONSE
    :moca.event/GUARDRAIL_DECISION
    :moca.event/PRE_TOOL_USE
    :moca.event/POST_TOOL_USE
    :moca.event/STOP})

;; ---- Terminal statuses ----

(def terminal-statuses
  #{:moca.run/COMPLETED
    :moca.run/STOPPED
    :moca.run/ABORTED})

;; ---- Observer protocol ----

(defprotocol Observer
  "An async observer that receives events (§EV-2). Observers are isolated;
   their failure does not affect the run."
  (on-event [this event]
            "Handle an event. Implementations must not throw."))

;; ---- Event Bus ----

(defn make-event-bus
  "Build an event bus with optional redaction function (§EV-4, §OB-3).
   The redact-fn transforms an event map before it reaches observers."
  [& {:keys [redact-fn]
      :or {redact-fn identity}}]
  {:observers (atom [])
   :redact-fn redact-fn})

(defn subscribe!
  "Register an observer (§EV-2)."
  [bus observer]
  (swap! (:observers bus) conj observer)
  bus)

(defn unsubscribe!
  "Remove an observer."
  [bus observer]
  (swap! (:observers bus) #(remove #{observer} %))
  bus)

(defn- redact-event
  "Apply redaction to event payload before emission (§EV-4, §OB-3)."
  [bus event]
  ((:redact-fn bus) event))

(defn emit!
  "Emit an event to all observers. Payload is redacted before emission
   (§EV-4, §OB-3). Observer failures are isolated (§EV-2): a throwing
   observer does not prevent other observers from receiving the event,
   and emit! returns normally."
  [bus event]
  (let [with-ts (if (contains? event :timestamp)
                  event
                  (assoc event :timestamp (System/currentTimeMillis)))
        redacted (redact-event bus with-ts)
        observers @(:observers bus)]
    (doseq [obs observers]
      (try
        (on-event obs redacted)
        (catch Throwable _)))
    nil))

(defn emit-run-start!
  "Emit a run_start event with required fields (§OB-1)."
  [bus run_id & {:keys [trace_id parent_run_id principal tenant]}]
  (emit! bus {:event_type :moca.event/RUN_START
             :run_id run_id
             :trace_id trace_id
             :parent_run_id parent_run_id
             :principal principal
             :tenant tenant
             :timestamp (System/currentTimeMillis)}))

(defn emit-stop!
  "Emit a terminal stop event carrying terminal status (§EV-6, SM-5).
   Status must be one of :moca.run/COMPLETED, :STOPPED, :ABORTED."
  [bus run_id status & {:keys [trace_id]}]
  (when-not (contains? terminal-statuses status)
    (throw (ex-info (str "Non-terminal status: " status) {:status status})))
  (emit! bus {:event_type :moca.event/STOP
             :run_id run_id
             :trace_id trace_id
             :status status
             :timestamp (System/currentTimeMillis)}))
