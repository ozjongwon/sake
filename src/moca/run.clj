(ns moca.run
  "Run statuses and the durable run state machine (§SM-1–SM-5, §EV-6).

   A run's status is a state machine, not an assoc target: transitions are
   declared, illegal ones throw, and terminal states are immutable (§SM-2).

   The terminal status is derived from the *reason* a run stopped, not from the
   call site that noticed (`reason->status`). That is what lets a policy abort
   and a budget stop be indistinguishable in code and distinct on the wire
   (§EV-6)."
  (:require [moca.durable-store :as durable]
            [moca.event-bus :as bus]))

;; ---- Statuses ----

(def running :moca.run/RUNNING)
(def paused-approval :moca.run/PAUSED_APPROVAL)
(def completed :moca.run/COMPLETED)
(def stopped :moca.run/STOPPED)
(def aborted :moca.run/ABORTED)

(defn statuses
  "All run statuses (§5, §8.6)."
  []
  #{running paused-approval completed stopped aborted})

(def terminal-statuses
  "Terminal states. Immutable once entered (§SM-2)."
  #{completed stopped aborted})

(defn terminal?
  "True for a terminal status (§SM-2)."
  [status]
  (contains? terminal-statuses status))

;; ---- Transitions (§8.6) ----

(def transitions
  "The declared transition table (§8.6). Nothing leaves a terminal state."
  {running #{paused-approval completed stopped aborted}
   paused-approval #{running stopped aborted}
   completed #{}
   stopped #{}
   aborted #{}})

(defn legal-transition?
  [from to]
  (contains? (get transitions from #{}) to))

(defn transition
  "Move a run to a new status. Throws on an illegal transition, including any
   move out of a terminal state (§SM-2)."
  [rs to]
  (let [from (:status rs)]
    (when-not (legal-transition? from to)
      (throw (ex-info (str "Illegal run transition: " from " -> " to)
                      {:type :illegal-transition :from from :to to})))
    (assoc rs :status to)))

;; ---- Reasons (§EV-6) ----

(defn reason->status
  "The terminal status a stop reason implies (§EV-6).

   Deliberately a total mapping with no default: an unrecognized reason is a
   programming error, and guessing a status would let a security abort be
   reported as a clean stop."
  [reason]
  (case reason
    :final-answer completed
    :budget stopped
    :iteration-limit stopped
    :wall-clock stopped
    :approval-expired stopped
    :approval-denied stopped
    :policy-violation aborted
    :security-abort aborted
    :checkpoint-integrity aborted
    :pack-revoked aborted
    (throw (ex-info (str "Unknown stop reason: " reason)
                    {:type :unknown-stop-reason :reason reason}))))

;; ---- Recovery classification (§SM-3, §SM-4) ----

(def never-started :moca.recovery/NEVER_STARTED)
(def outcome-unknown :moca.recovery/OUTCOME_UNKNOWN)

(defn recovery-status
  "Classify a run from durable state alone (§SM-3).

   Distinguishes 'never started' from 'started, outcome unknown' without
   inferring success from the absence of an error record (§SM-4)."
  [durable-state]
  (cond
    (nil? durable-state) never-started
    (terminal? (:status durable-state)) (:status durable-state)
    :else outcome-unknown))

(defn recover-run
  "What a restart may conclude about one run, from durable state alone (§SM-4).

   Returns {:run-id, :status <recovery status>, :response <answer or nil>}.

   `:response` is returned only when the durable state says the run is
   `completed`. A final answer that was generated but never committed is *not* a
   result: handing it back would report an answer the durable state never agreed
   to, which is exactly what CL-4's commit-before-completed ordering exists to
   prevent. An `OUTCOME_UNKNOWN` run is re-run or reported as a safe partial, not
   resumed as though it had finished."
  [store run-id]
  (let [state (durable/fetch store run-id)
        status (recovery-status state)]
    {:run-id run-id
     :status status
     :response (when (= status completed) (:final-response state))}))

;; ---- Persisted transitions (§SM-1, §SM-5) ----

(defn transition!
  "Persist a status transition, then return the updated run state (§SM-1).

   The commit happens before the caller can act on the new status, so a crash
   after this call never loses it."
  [store rs to]
  (let [updated (transition rs to)]
    (durable/commit! store (:run-id updated) updated)
    updated))

(defn emit-terminal!
  "Emit the terminal `stop` event carrying the terminal status (§SM-5, §EV-6).

   Refuses a non-terminal status: the event that tells observers a run ended
   must not be emittable for a run that has not ended."
  [event-bus rs]
  (when-not (terminal? (:status rs))
    (throw (ex-info (str "Not a terminal status: " (:status rs))
                    {:type :non-terminal-stop :status (:status rs)})))
  (bus/emit-stop! event-bus (:run-id rs) (:status rs) {:trace_id (:trace-id rs)}))

(defn finish!
  "Attach a stop reason to a run: transition to the implied terminal status,
   commit it, then emit the terminal event (§SM-1, §SM-5, §EV-6).

   Doing all three in one place is what keeps the persisted status and the
   emitted event from disagreeing."
  [store event-bus rs reason]
  (let [updated (transition! store rs (reason->status reason))]
    (emit-terminal! event-bus updated)
    updated))
