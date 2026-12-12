(ns moca.memory
  "The Memory Store (§3.4): one store, two gates.

   The explicit path (`memory_read`/`memory_write` tools) runs the normal tool
   pipeline — guardrails, taint, sensitivity, permissions. The automatic path
   (Context Manager at request-build time) reads through `retrieve`, whose
   items are UNTRUSTED by construction (MM-2). The two paths share a store but
   never share a gate.

   Authorization is applied **in the query** (MM-1, ID-3): `query` and
   `retrieve` take the caller's scope and never yield a row outside it.
   Filtering after the content has been handed over is not authorization — by
   then the caller has read it, and a final-response guardrail cannot unread
   it.

   Relevance scoring and expiry policy (MM-6) belong to the sibling ticket;
   this namespace stores an expiry and refuses to yield an expired row, which
   is the part `MM-1` needs to be sound.

   Writes are privileged (MM-3): validated, scoped, and audited before the
   record is visible, and approved when it stops being the writing principal's
   own business. The store never mints an approval — it states the tuple one
   has to cover and lets the caller's decision path obtain it, so the decision
   is made where the user is."
  (:require [moca.audit :as audit]
            [moca.config :as cfg]
            [moca.guardrails :as guardrails]
            [moca.types :as types]))

;; ---- Queries and scopes ----

(defn scope
  "The authorization scope a query is answered against (MM-1, ID-3).

   - `:principal` — who is asking. A record is visible to its owner.
   - `:tenant` — the tenant the caller is acting in. Never negotiable: a scope
     names one tenant, and a record from another tenant is not returned at all,
     not returned-then-filtered.
   - `:max-sensitivity` — the caller's clearance. Anything above it is absent
     from the result, for the same reason.
   - `:resources` — the resource ids the caller may read. Absent or empty means
     no resource restriction."
  [& {:keys [principal tenant max-sensitivity resources]}]
  {:principal principal
   :tenant tenant
   :max-sensitivity max-sensitivity
   :resources (set resources)})

(defn- resource-visible?
  [record {:keys [resources]}]
  (or (empty? resources)
      (contains? resources (:resource record))))

(defn- live?
  "Whether a record may still be yielded: not deleted, not past its expiry."
  [record now]
  (and (not (:deleted? record))
       (or (nil? (:expires-at record))
           (> (:expires-at record) now))))

(defn- within-clearance?
  "Whether the caller's clearance covers the record's stored label (MM-1).

   Compared by rank, so a record labelled above the clearance is absent rather
   than returned-and-filtered: the store is the boundary, not the caller. An
   unstated clearance is not an unlimited one — the same reason `authorized?`
   refuses an unstated tenant or principal."
  [record {:keys [max-sensitivity]}]
  (and (some? max-sensitivity)
       (<= (types/sensitivity-rank (or (:sensitivity record)
                                       cfg/default-sensitivity))
           (types/sensitivity-rank max-sensitivity))))

(defn- readable-by?
  "Whether this principal may read this record at all.

   Its owner, or — when the owner shared it — anyone acting in the same tenant.
   A shared record is still tenant-bound: `authorized?` has already refused a
   record from another tenant, so sharing cannot move it across a boundary."
  [record {:keys [principal]}]
  (or (= principal (:owner record))
      (and (:shared? record) (some? principal))))

(defn- authorized?
  "Whether `scope` may see `record`. Applied inside the query (MM-1, ID-3).

   Tenant and clearance are absences, not flags: a caller never receives a row
   they may not read, so no later stage can forget to filter it."
  [record scope now]
  (and (some? (:tenant scope))
       (= (:tenant scope) (:tenant record))
       (some? (:principal scope))
       (readable-by? record scope)
       (within-clearance? record scope)
       (resource-visible? record scope)
       (live? record now)))

;; ---- Store ----

(defprotocol MemoryStore
  "Persistence layer for memory records (§3.4). Reads are authorized inside the
   store (MM-1); writes are privileged and audited (MM-3, EV-3)."
  (write! [store record opts]
    "Validate, scope, label and audit `record`, then make it readable.
           Returns {:ok? true, :record r} or {:ok? false, :reason <kw>,
           :detail {...}}. `opts` carries the acting identity and the caller's
           approval; the store never mints one.")
  (query
    [store scope criteria]
    [store scope]
    "Records `scope` authorizes, optionally narrowed by `criteria`.
     Absent is absent: a refused record is not returned to be filtered by the
     caller.")
  (retrieve
    [store scope criteria]
    [store scope]
    "The same records as `query`, as context items for the automatic path
     (§3.4). Every item is UNTRUSTED (MM-2)."))

(defn- matches-criteria?
  [record {:keys [id resource]}]
  (and (or (nil? id) (= id (:id record)))
       (or (nil? resource) (= resource (:resource record)))))

;; ---- Retrieval (MM-2) ----

(defn- ->item
  "A record as the model will see it (§CX-1, MM-2).

   UNTRUSTED unconditionally. A record that carries a `:trust` of its own is
   making a claim about itself; retrieval is the kernel handing stored data to
   the model, and no stored label outranks that. The stored sensitivity is
   carried through untouched, so the label that decided whether the record
   could be read also decides what may be done with it later."
  [record retrieved-at]
  (types/context-item
   :id (str "memory-" (:id record))
   :role :memory
   :content (:content record)
   :trust :moca.trust/UNTRUSTED
   ;; The record is the taint source: anything derived from this item inherits
   ;; its influence (TF-3), so provenance stays traceable after compaction.
   :taint-sources #{(:id record)}
   :sensitivity (or (:sensitivity record) cfg/default-sensitivity)
   :provenance (assoc (:provenance record) :retrieved-at retrieved-at)))

;; ---- Write validation (MM-4) ----

(def ^:private required-metadata
  "Fields the caller must supply. `:id`, `:created-at`, `:updated-at` and
   `:deleted?` are assigned by the store: they describe the record's life in
   this store, not the caller's intent, and a new record with any other
   deletion status is a caller bug."
  [:owner :tenant :provenance])

(defn- invalid-metadata
  "What is missing or unusable in `record` (MM-4); nil when it is complete.

   Refused rather than defaulted: a default owner or tenant silently files a
   record under the wrong principal, and a record with neither an expiry nor a
   review date never dies and is never revisited. Sensitivity is the one field
   with a default (`cfg/default-sensitivity`), and a label the rank function
   cannot order is refused here — otherwise it would poison every later read."
  [record]
  (let [missing (cond-> (vec (remove #(some? (get record %)) required-metadata))
                  (not (or (some? (:expires-at record))
                           (some? (:review-at record))))
                  (conj :expiry-or-review))]
    (cond
      (seq missing)
      {:reason :moca.memory/INVALID_RECORD :detail {:missing missing}}

      (and (some? (:sensitivity record))
           (not (contains? types/sensitivity-levels (:sensitivity record))))
      {:reason :moca.memory/INVALID_RECORD
       :detail {:invalid [:sensitivity] :value (:sensitivity record)}})))

(defn- out-of-scope?
  "Whether the acting identity may file this record at all (§MM-3).

   A principal writes into its own memory, inside its own tenant. Anything else
   is someone else's data — including a write that merely *names* another
   owner. An unstated acting identity is refused rather than treated as
   trusted."
  [record {:keys [principal tenant]}]
  (or (not= principal (:owner record))
      (not= tenant (:tenant record))))

;; ---- Approval gate (MM-3) ----

(def ^:private escalation-sensitivity
  "The label at which a write stops being the principal's own business."
  :moca.sensitivity/CONFIDENTIAL)

(def ^:private top-sensitivity-rank
  "The highest rank any label can take."
  (apply max (map types/sensitivity-rank types/sensitivity-levels)))

(defn- effective-sensitivity
  "The label `record` will carry: its own, or the MM-4 default."
  [record]
  (or (:sensitivity record) cfg/default-sensitivity))

(defn- orderable-rank
  "The rank of `label`, or the top rank when the label cannot be ordered.

   An unorderable label is refused as `INVALID_RECORD` before it can be
   written, so this only ever decides the approval question for a record that
   should already have been turned away — and it answers it the expensive way
   rather than the cheap one."
  [label]
  (if (contains? types/sensitivity-levels label)
    (types/sensitivity-rank label)
    top-sensitivity-rank))

(defn- approval-triggers
  "Why `record` is a privileged write (§MM-3), as keywords naming fixable
   causes. Empty means the write is the principal's own business."
  [record]
  (cond-> []
    (:shared? record) (conj :shared)
    (:externally-influential? record) (conj :externally-influential)
    (<= (types/sensitivity-rank escalation-sensitivity)
        (orderable-rank (effective-sensitivity record)))
    (conj :sensitivity)))

(defn required-approval
  "The remembered approval a write to `record` must carry, or nil when it needs
   none (§MM-3).

   The store does not mint approvals: it states the exact tuple one has to
   cover, and the caller's decision path obtains it. That tuple is the one the
   user is actually being asked to allow — one operation, one tool, one
   resource, one tenant, one label, one principal, one policy version — so an
   approval cannot travel to a write nobody saw (§PM-5)."
  [record]
  (when (seq (approval-triggers record))
    (guardrails/approval-scope
     :operation :moca.memory/WRITE
     :tool "memory_write"
     :target (:resource record)
     :data-scope #{(:tenant record)}
     :sensitivity-level (effective-sensitivity record)
     :principal (:owner record)
     :policy-version (:policy-version record))))

(defn- audit-write-record
  "The audit entry a memory write is recorded under, before the record is
   readable (§EV-3, §MM-3).

   `:details` carries identifiers only: the audit store does not redact, so
   content must never be passed to it."
  [record {:keys [principal tenant run-id]}]
  (audit/record :event-type :moca.event/MEMORY_WRITE
                :run-id run-id
                :principal principal
                :tenant tenant
                :decision :moca.decision/ALLOW
                :max-sensitivity (:sensitivity record)
                :policy-version (:policy-version record)
                :details {:record-id (:id record)
                          :resource (:resource record)
                          :owner (:owner record)}))

(defn- refusal
  "Why `record` may not be written, or nil to admit it (§MM-3).

   Ordered: shape, authority, recordability, approval. Every check is free of
   side effects, so a refusal leaves the store and its audit chain exactly as
   they were — the audit write is the first thing that leaves a mark and it
   happens only for a write that will be admitted. Recordability is settled
   before approval deliberately: there is nothing to approve in a write the
   store could not log."
  [record opts now]
  (or (invalid-metadata record)
      (when (out-of-scope? record opts)
        {:reason :moca.memory/WRITE_OUT_OF_SCOPE
         :detail {:owner (:owner record) :tenant (:tenant record)}})
      (when (nil? (:auditor opts))
        {:reason :moca.memory/UNAUDITED_WRITE})
      (when-let [required (required-approval record)]
        (when-not (guardrails/approval-matches? (:approval opts) required now)
          {:reason :moca.memory/APPROVAL_REQUIRED
           :detail {:required-for (approval-triggers record)
                    :approval-scope required}}))))

(defn store
  "An in-memory MemoryStore.

   `:clock` is a fn returning epoch millis, fixed at construction rather than
   passed per call: a caller that can name the time can extend an expiry or
   hide one. Tests fix it; a deployment passes its own."
  [& {:keys [clock]}]
  (let [records (atom [])
        now (or clock #(System/currentTimeMillis))]
    (reify MemoryStore
      (write! [_ record opts]
        (if-let [refusal (refusal record opts (now))]
          (assoc refusal :ok? false)
          (let [stamped (assoc record
                               :id (or (:id record) (str (java.util.UUID/randomUUID)))
                               :sensitivity (effective-sensitivity record)
                               :created-at (now)
                               :updated-at (now)
                               :deleted? (boolean (:deleted? record)))
                ;; Audit first, insert second: `guarded` runs the insert only
                ;; once the write-ahead record is durable, so a failed audit
                ;; leaves nothing for a later query to find (§EV-3).
                outcome (audit/guarded
                         (:auditor opts)
                         (audit-write-record stamped opts)
                         (fn []
                           (swap! records conj stamped)
                           {:ok? true :record stamped}))]
            (if (:blocked? outcome)
              {:ok? false
               :reason :moca.audit/AUDIT_WRITE_FAILED
               :detail {:error (some-> ^Throwable (:error outcome) .getMessage)}}
              (:value outcome)))))
      (query [_ authorization-scope criteria]
        (filterv (fn [record]
                   (and (matches-criteria? record criteria)
                        (authorized? record authorization-scope (now))))
                 @records))
      (query [this authorization-scope]
        (query this authorization-scope {}))
      (retrieve [this authorization-scope criteria]
        (mapv #(->item % (now)) (query this authorization-scope criteria)))
      (retrieve [this authorization-scope]
        (retrieve this authorization-scope {})))))
