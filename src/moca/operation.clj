(ns moca.operation
  "Operation records and their state machine (§CK-5, §CK-6, §CL-10).

   A side-effecting call is keyed by a deterministic idempotency key and moves
   through a persisted state machine. The case this exists for is the one a
   retry cannot answer on its own: a timeout after the remote may have accepted,
   or a crash between `EXECUTING` and the outcome write. Those become `UNKNOWN`,
   which is *reconciled* — by a status query, by the key, or by a human — and
   never promoted to success by the absence of an error (§CL-10, §SM-4)."
  (:require [moca.checkpoint :as checkpoint]
            [moca.digest :as digest]
            [moca.durable-store :as durable]
            [moca.types :as types]))

;; ---- States (§CK-5) ----

(def prepared :moca.operation/PREPARED)
(def executing :moca.operation/EXECUTING)
(def succeeded :moca.operation/SUCCEEDED)
(def failed :moca.operation/FAILED)
(def unknown :moca.operation/UNKNOWN)

(def transitions
  "The declared state machine (§CK-5). Nothing leaves `SUCCEEDED` or `FAILED`.

   `PREPARED → FAILED` is a call that was claimed and then refused before it was
   ever handed to the tool — a failed audit write, for instance. Nothing
   happened, so `FAILED` is a fact rather than a guess.

   `EXECUTING → UNKNOWN` is the ambiguous case, and `UNKNOWN` is deliberately
   not terminal: a status query or a human can still decide it, so it may leave
   for `SUCCEEDED` or `FAILED`. What it may not do is leave through the
   execution path — that is what stops a retry from treating ambiguity as an
   opportunity."
  {prepared #{executing failed}
   executing #{succeeded failed unknown}
   unknown #{succeeded failed}
   succeeded #{}
   failed #{}})

(defn states
  "All operation states (§CK-5)."
  []
  (set (keys transitions)))

(defn terminal?
  "True for a state an operation can never leave."
  [state]
  (contains? #{succeeded failed} state))

(defn legal-transition?
  [from to]
  (contains? (get transitions from #{}) to))

(defn transition
  "Move an operation record to `state` (§CK-5), or throw.

   Throws on an unknown target as well as an illegal one: a typo in a keyword
   must not silently produce a record nothing can reason about."
  [record state]
  (let [from (:state record)]
    (when-not (contains? transitions state)
      (throw (ex-info (str "Unknown operation state: " state)
                      {:type :unknown-operation-state :state state})))
    (when-not (legal-transition? from state)
      (throw (ex-info (str "Illegal operation transition: " from " -> " state)
                      {:type :illegal-operation-transition
                       :from from :to state
                       :idem-key (:idem-key record)})))
    (assoc record :state state)))

;; ---- Idempotency key (§CK-5, §5) ----

(defn idem-key
  "H(principal, tenant, run_id, normalized call) (§CK-5, §5, Principle 13).

   Deterministic in those four values and nothing else — no clock, no UUID, no
   nonce — so a retry, or the same call after a crash, computes the same key and
   is therefore recognisable as the same operation. A checkpoint nonce is per
   *approval*; this is per *call*.

   The call must already be canonical: `moca.dispatcher` validates and
   canonicalizes before authorization, and this hash is taken after that, so
   argument ordering cannot split one operation into two."
  [& {:keys [principal tenant run-id call]}]
  (digest/digest {:principal principal
                  :tenant tenant
                  :run-id run-id
                  ;; The same fields a checkpoint binds (§CK-1). What makes two
                  ;; calls the same call must not have two definitions, or a
                  ;; resumed approval and a fresh call would disagree about
                  ;; which operation they are.
                  :call (checkpoint/call-hash call)}))

(defn record
  "Build the `PREPARED` record for a call about to run (§CK-5, §TB-5)."
  [& {:keys [principal tenant run-id call execution-identity]}]
  (types/operation-record
   :idem-key (idem-key :principal principal :tenant tenant :run-id run-id :call call)
   :state prepared
   :execution-identity execution-identity))

;; ---- What a caller should do about a key ----

(defn status-of
  "Classify an existing record before the caller executes anything.

     :new        never seen: execute, then record
     :prepared   claimed earlier but never handed to the tool: safe to claim
     :replay     already terminal: return the recorded result, execute nothing
     :ambiguous  `EXECUTING` or `UNKNOWN`: nothing runs until it is reconciled"
  [record]
  (cond
    (nil? record) :new
    (terminal? (:state record)) :replay
    (= prepared (:state record)) :prepared
    :else :ambiguous))

;; ---- Store seam (§CK-5) ----

(defprotocol OperationStore
  "Persistence for operation records (§CK-5)."
  (fetch-op [store idem-key]
            "The record for `idem-key`, or nil if this operation was never seen.")
  (put-op! [store record]
           "Persist `record` under its key, replacing any previous version.")
  (begin-op! [store record]
             "Claim `idem-key` for execution: insert `record` if the key is
              absent, or move an existing `PREPARED` record to `EXECUTING`.
              Returns {:record r, :claimed? bool}, where `:claimed?` is false
              for every other state — a finished or ambiguous operation is not
              startable.")
  (all-ops [store]
           "Every stored record. For recovery, which has no key to ask about."))

(defn memory-store
  "In-memory OperationStore. Atomic within one process; a real deployment needs
   the durable variant so a record outlives the process that wrote it."
  []
  (let [records (atom {})]
    (reify OperationStore
      (fetch-op [_ k] (get @records k))
      (put-op! [_ record]
        (swap! records assoc (:idem-key record) record)
        record)
      (begin-op! [_ record]
        (let [k (:idem-key record)
              claim (fn [m]
                      (let [existing (get m k)]
                        (cond
                          (nil? existing)
                          (assoc m k (assoc record :state executing))

                          (= prepared (:state existing))
                          (assoc m k (assoc existing :state executing))

                          :else
                          m)))
              [before after] (swap-vals! records claim)]
          ;; Claimed means this caller is the one that moved the stored state:
          ;; `swap-vals!` is the compare-and-set, so two racers cannot both see
          ;; a change.
          {:record (get after k)
           :claimed? (not= (get before k) (get after k))}))
      (all-ops [_] (vals @records)))))

(defn durable-store
  "OperationStore on the durable seam (§CK-5): the idempotency key is the
   durable key, so a record survives the process that wrote it.

   `begin-op!` is a read followed by a commit rather than a compare-and-set:
   one harness process owns a run, so two processes claiming the same key is a
   sharding problem for a later stage. The atomicity that matters here — the
   one that stops a replay from executing twice — is the single-writer check in
   `status-of`, which is why the dispatcher consults it before it claims."
  [store]
  (reify OperationStore
    (fetch-op [_ k] (durable/fetch store k))
    (put-op! [_ record]
      (durable/commit! store (:idem-key record) record)
      record)
    (begin-op! [_ record]
      (let [k (:idem-key record)
            existing (durable/fetch store k)]
        (if (or (nil? existing) (= prepared (:state existing)))
          (let [claimed (durable/commit! store k (assoc record :state executing))]
            {:record claimed :claimed? true})
          {:record existing :claimed? false})))
    (all-ops [_] (vals (durable/recover store)))))

;; ---- Finishing and recovery (§CL-10) ----

(defn finish!
  "Record a terminal outcome for a claimed operation (§CK-5).

   The result reference is stored with it so the *next* attempt at the same key
   can return it instead of executing again."
  [store record state & {:keys [result-ref]}]
  (put-op! store (cond-> (transition record state)
                   (some? result-ref) (assoc :result-ref result-ref))))

(defn mark-unknown!
  "Record that an operation's outcome is not knowable (§CL-10).

   Called when a tool times out after it may have been accepted."
  [store record]
  (put-op! store (transition record unknown)))

(defn recover!
  "Turn every operation left `EXECUTING` by a crash into `UNKNOWN`.

   `EXECUTING` means the call was handed to the tool; whether it took effect is
   exactly what the harness cannot know, so the only correct move is to say so.
   Promoting it to `SUCCEEDED` would invent an effect, and promoting it to
   `FAILED` would invite a retry that duplicates one (§CL-10, §SM-4).

   Returns the records it changed."
  [store]
  (reduce (fn [changed record]
            (if (= executing (:state record))
              (conj changed (mark-unknown! store record))
              changed))
          []
          (all-ops store)))

(defn reconcilable?
  "True when an `UNKNOWN` operation can be settled without a human (§CK-6).

   A tool that declares idempotency, or that can be asked what it did, can be
   reconciled mechanically. One that is neither cannot: automatic retry is
   forbidden and a person has to decide.

   An *undeclared* `:idempotency` is not a favourable one. The requirement names
   `idempotency = none` as the non-reconcilable case, and an absent declaration
   tells the kernel nothing — so it takes the same path as `:none` rather than
   assuming the property that would make a retry safe."
  [call]
  (let [declared (:idempotency call)]
    (or (and (some? declared) (not= :none declared))
        (true? (:status-query? call)))))

(defn reconcile!
  "Settle an `UNKNOWN` operation with an outcome someone else determined
   (§CK-6) — a status query, or a human who checked.

   Only `:succeeded` or `:failed` can be reconciled to: the state machine
   refuses anything else, so this cannot be used to re-open `UNKNOWN` for
   another attempt."
  [store record state & {:keys [result-ref]}]
  (finish! store record state :result-ref result-ref))
