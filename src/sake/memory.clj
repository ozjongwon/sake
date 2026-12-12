(ns sake.memory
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

   Writes are privileged (MM-3): validated, scoped, and audited before the
   record is visible, and approved when it stops being the writing principal's
   own business. The store never mints an approval — it states the tuple one
   has to cover and lets the caller's decision path obtain it, so the decision
   is made where the user is.

   Two accounts of the same fact collapse into one (MM-5) without crossing a
   tenant, an owner or a policy, and only in the direction that makes a record
   less trusted and more sensitive."
  (:require [clojure.string :as str]
            [clojure.set :as set]
            [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.guardrails :as guardrails]
            [sake.sensitivity :as sensitivity]
            [sake.types :as types]))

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

(defn- last-touch
  "When `record` last earned its place: its last retrieval, or its creation."
  [record]
  (or (:last-retrieved-at record) (:created-at record)))

(defn- sliding-expiry
  "The sliding window: `cfg/memory-sliding-ttl-ms` after the last touch (§MM-6)."
  [record]
  (when-let [touch (last-touch record)]
    (+ touch cfg/memory-sliding-ttl-ms)))

(defn- absolute-deadline
  "The ceiling a sliding TTL never extends (§MM-6).

   Counted from creation and refreshed by nothing, so retrieving a record cannot
   buy it more time at the top."
  [record]
  (when-let [created (:created-at record)]
    (+ created cfg/memory-absolute-max-age-ms)))

(defn- past-absolute-age?
  [record now]
  (when-let [deadline (absolute-deadline record)]
    (>= now deadline)))

(defn- live?
  "Whether a record may still be yielded as fresh: not deleted, not past its own
   expiry, not past its sliding window, and not at its absolute ceiling.

   Three deadlines, because each one is earned differently: `:expires-at` is
   what the writer promised, the sliding window is what recent use earns, and
   the absolute ceiling is what nothing earns (§MM-6)."
  [record now]
  (and (not (:deleted? record))
       (or (nil? (:expires-at record)) (> (:expires-at record) now))
       (or (nil? (sliding-expiry record)) (> (sliding-expiry record) now))
       (not (past-absolute-age? record now))))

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

(defn- visible-to?
  "Tenant, principal, clearance and resource: everything MM-1 decides about who
   may see a record, apart from whether it is still alive.

   Split out because a record past its absolute age is still *this caller's*
   record — re-validation has to be visible without becoming a way to read
   across a tenant or above a clearance."
  [record scope]
  (and (some? (:tenant scope))
       (= (:tenant scope) (:tenant record))
       (some? (:principal scope))
       (readable-by? record scope)
       (within-clearance? record scope)
       (resource-visible? record scope)))

;; ---- Default relevance scorer (#79) ----

(defn- token-set
  "Tokens of a string, lowercased and split on whitespace. Empty for nil."
  [s]
  (when (string? s)
    (set (seq (str/split (str/lower-case s) #"\s+")))))

(defn- jaccard
  "Jaccard similarity of two token sets: intersection over union."
  [a b]
  (let [union (set (concat a b))]
    (if (empty? union)
      1.0
      (/ (count (set/intersection a b)) (count union)))))

(defn- default-relevance-scorer
  "Default relevance scorer: token-overlap Jaccard between the record content
   and the other argument (either criteria map or another record). Local,
   deterministic, no network calls (§MM-6, #79).

   Empty criteria matches everything (score 1.0). Empty record content matches
   nothing (score 0.0)."
  [record other]
  (let [record-tokens (token-set (:content record))
        other-tokens (if (map? other)
                       (token-set (:content other))
                       (token-set (str other)))]
    (cond
      (empty? other-tokens) 1.0
      (empty? record-tokens) 0.0
      :else (jaccard record-tokens other-tokens))))

(defn- relevant?
  "Whether `record` is worth surfacing for this lookup (§MM-6).

   Scoring happens at query time and must be local — the store never makes a
   network call per row. The default scorer is a token-overlap Jaccard between
   the record content and the lookup criteria; a deployment plugs a model into
   the `:relevance` seam instead.

   A scorer that cannot answer fails closed: the floor is not silently skipped."
  [scorer record criteria]
  (let [score (try
                (scorer record criteria)
                (catch Throwable _ nil))]
    (and (number? score)
         (>= score cfg/memory-min-relevance))))

(defn- authorized?
  "Whether `scope` may see `record`. Applied inside the query (MM-1, ID-3).

   Tenant and clearance are absences, not flags: a caller never receives a row
   they may not read, so no later stage can forget to filter it."
  [record scope now]
  (and (visible-to? record scope)
       (live? record now)))

(defn- revalidation-due?
  "Whether `record` has outlived its absolute age (§MM-6).

   Not fresh, not deleted: owed a re-validation before it is used again. Kept
   separate from `live?` so that being unreadable as fresh is not the same as
   being unreadable at all."
  [record now]
  (and (not (:deleted? record))
       (past-absolute-age? record now)))

;; ---- Store ----

(defprotocol MemoryStore
  "Persistence layer for memory records (§3.4). Reads are authorized inside the
   store (MM-1); writes are privileged and audited (MM-3, EV-3)."
  (write! [store record opts]
    "Validate, scope, label, merge and audit `record`, then make it
           readable. Returns {:ok? true, :record r, :merged? <bool>} or
           {:ok? false, :reason <kw>, :detail {...}}. `opts` carries the acting
           identity and the caller's approval; the store never mints one.")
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
     (§3.4). Every item is UNTRUSTED (MM-2).")
  (revalidation-required
    [store scope]
    "Records `scope` may read whose absolute age has run out (§MM-6).

     They are not returned as fresh and not deleted: re-validation has to be
     visible, so an operator or an approval path can decide what to do with
     them. Listing one stamps it as needing re-validation, once.")
  (delete!
    [store id opts]
    "Mark record `id` as deleted and stop yielding it from query (§MM-7).
     `opts` carries the acting identity and auditor. Returns {:ok? true,
      :record <deleted-record>} or {:ok? false, :reason <kw>, :detail {...}}."))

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
   :trust :sake.trust/UNTRUSTED
   ;; The record and everything it was merged from are taint sources: anything
   ;; derived from this item inherits their influence (TF-3), so provenance
   ;; stays traceable after compaction.
   :taint-sources (into #{(:id record)} (:taint-sources record))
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
      {:reason :sake.memory/INVALID_RECORD :detail {:missing missing}}

      (and (some? (:sensitivity record))
           (not (contains? types/sensitivity-levels (:sensitivity record))))
      {:reason :sake.memory/INVALID_RECORD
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
  :sake.sensitivity/CONFIDENTIAL)

(def ^:private top-sensitivity-rank
  "The highest rank any label can take."
  (apply max (map types/sensitivity-rank types/sensitivity-levels)))

(defn- effective-sensitivity
  "The label `record` will carry: its own, or the classifier's label for its
   content (§CF-1), or the MM-4 default."
  [record]
  (or (:sensitivity record)
      (sensitivity/classify (:content record))
      cfg/default-sensitivity))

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
     :operation :sake.memory/WRITE
     :tool "memory_write"
     :target (:resource record)
     :data-scope #{(:tenant record)}
     :sensitivity-level (effective-sensitivity record)
     :principal (:owner record)
     :policy-version (:policy-version record))))

(defn- approval-refusal
  "Why `record` may not be written without an approval, or nil when the caller's
   approval covers it (§MM-3).

   Evaluated against the record the write actually produces, not the one the
   caller passed: a merge takes the higher label of its inputs, so the approval
   has to cover what becomes visible."
  [record opts now]
  (when-let [required (required-approval record)]
    (when-not (guardrails/approval-matches? (:approval opts) required now)
      {:reason :sake.memory/APPROVAL_REQUIRED
       :detail {:required-for (approval-triggers record)
                :approval-scope required}})))

;; ---- Dedup and merge (MM-5) ----

(def ^:private merge-boundaries
  "What a merge must never cross (§MM-5): tenant and owner keep the record in
   one principal's memory, and the policy version keeps it under the sensitivity
   policy that labelled it."
  [:tenant :owner :policy-version])

(defn- crossed-boundary
  "The first boundary `a` and `b` disagree on, or nil when they may merge."
  [a b]
  (some (fn [boundary]
          (when (not= (get a boundary) (get b boundary)) boundary))
        merge-boundaries))

(defn- earliest
  "The earliest value of `k` across `records`, ignoring records without one."
  [k records]
  (when-let [values (seq (keep #(get % k) records))]
    (apply min values)))

(defn- latest
  "The latest value of `k` across `records`, ignoring records without one."
  [k records]
  (when-let [values (seq (keep #(get % k) records))]
    (apply max values)))

(defn- merged-provenance
  "The provenance of a merge: the survivor's account, with both sources listed.

   Provenance holds one `:source-id`, so a merged record cannot keep two without
   inventing a second shape. `:derived-from` already means 'what this was
   derived from', which is exactly what a merge is, so both sources are recorded
   there."
  [keeper other]
  (let [sources (-> #{}
                    (into (:derived-from keeper))
                    (into (:derived-from other))
                    (conj (get-in keeper [:provenance :source-id]))
                    (conj (get-in other [:provenance :source-id]))
                    (disj nil))]
    (assoc (:provenance keeper)
           :derived-from (vec (sort-by str sources)))))

(defn merge-records
  "Merge `b` into `a`, or refuse (§MM-5).

   `a` is the record the merge lands in: it keeps its identity, because a merged
   record must not be renamed out from under whatever refers to it. `b` is the
   update — its content wins unless it is the older account of the fact.

   A merge must never cross a boundary — tenant, owner, or the policy version
   that labelled the record — because the record it produced would be filed
   under one principal, in one tenant, under one policy, while carrying
   another's content.

   Within a boundary the result moves one way only: it keeps the union of taint
   sources and of provenance, and takes the higher sensitivity label, so a merge
   makes a record less trusted and more sensitive, never the reverse (CF-2).

   It does **not** extend life: the earlier expiry and the earlier review date
   win, so collapsing a record into another is not a way to keep a stale fact
   alive or to postpone the review it is due."
  [a b]
  (if-let [boundary (crossed-boundary a b)]
    {:ok? false
     :reason :sake.memory/MERGE_BOUNDARY_CROSSED
     :detail {:boundary boundary
              :a (get a boundary)
              :b (get b boundary)}}
    (let [newer? (>= (:updated-at b 0) (:updated-at a 0))]
      {:ok? true
       :record (assoc a
                      :content (if newer? (:content b) (:content a))
                      :updated-at (latest :updated-at [a b])
                      :sensitivity (types/max-sensitivity
                                    (map effective-sensitivity [a b]))
                      :taint-sources (into (set (:taint-sources a))
                                           (:taint-sources b))
                      :provenance (merged-provenance a b)
                      :expires-at (earliest :expires-at [a b])
                      :review-at (earliest :review-at [a b])
                      :shared? (boolean (or (:shared? a) (:shared? b)))
                      :externally-influential?
                      (boolean (or (:externally-influential? a)
                                   (:externally-influential? b))))})))

(def ^:private dedup-identity
  "What makes two writes the same fact (§MM-5): the caller's key, scoped to the
   record's tenant, owner and resource. Without a key there is no identity, and
   the store does not invent one — semantic identity needs an embedding, and a
   guess would silently rewrite a record nobody asked it to touch."
  [:tenant :owner :resource :dedup-key])

(defn- merge-target
  "The stored record this write merges into, or nil.

   Only a live record is a target: merging into a deleted or expired one would
   resurrect it. The identity includes tenant and owner, so a candidate can only
   match inside the writing principal's own memory — the boundary MM-1 enforces
   on reads is already closed here.

   When the caller supplies a `:dedup-key`, exact identity matching is used and
   the key wins. When no key is present, similarity scoring (§MM-5, #79) is run
   against live records in the same tenant/owner/resource scope: a score at or
   above `cfg/memory-similarity-threshold` means the same fact. The scorer
   failure is fail-closed — no merge is attempted on a missing score."
  [records record now scorer]
  (if (:dedup-key record)
    (let [identity (select-keys record dedup-identity)]
      (first (filter #(and (= identity (select-keys % dedup-identity))
                           (live? % now))
                     records)))
    (when-let [candidates (filter #(and (= (:tenant %) (:tenant record))
                                        (= (:owner %) (:owner record))
                                        (= (:resource %) (:resource record))
                                        (live? % now))
                                  records)]
      (some (fn [candidate]
              (try
                (when (>= (scorer candidate record) cfg/memory-similarity-threshold)
                  candidate)
                (catch Throwable _ nil)))
            candidates))))

;; ---- Admission and the in-memory store ----

(defn- touch
  "Stamp `:last-retrieved-at` on the records just retrieved (§MM-6).

   Retrieval is the only read that writes, because refreshing the sliding window
   is what retrieval *means*. `query` deliberately does not: looking at a record
   through the explicit path must not be able to keep a poisoned item alive,
   which is the immortality MM-6 closes."
  [records ids now]
  (let [ids (set ids)]
    (mapv (fn [record]
            (if (contains? ids (:id record))
              (assoc record :last-retrieved-at now)
              record))
          records)))

(defn- mark-revalidation
  "Stamp `:revalidation-required-at` on records that have just been listed for
   re-validation, once each (§MM-6)."
  [records ids now]
  (let [ids (set ids)]
    (mapv (fn [record]
            (if (and (contains? ids (:id record))
                     (nil? (:revalidation-required-at record)))
              (assoc record :revalidation-required-at now)
              record))
          records)))

(defn- audit-write-record
  "The audit entry a memory write is recorded under, before the record is
   readable (§EV-3, §MM-3).

   `:details` carries identifiers only: the audit store does not redact, so
   content must never be passed to it."
  [record {:keys [principal tenant run-id]}]
  (audit/record :event-type :sake.event/MEMORY_WRITE
                :run-id run-id
                :principal principal
                :tenant tenant
                :decision :sake.decision/ALLOW
                :max-sensitivity (:sensitivity record)
                :policy-version (:policy-version record)
                :details {:record-id (:id record)
                          :resource (:resource record)
                          :owner (:owner record)}))

(defn- audit-delete-record
  "The audit entry a memory deletion is recorded under (§EV-3, §MM-7).

   `:details` carries identifiers only."
  [record {:keys [principal tenant run-id]}]
  (audit/record :event-type :sake.event/MEMORY_DELETE
                :run-id run-id
                :principal principal
                :tenant tenant
                :decision :sake.decision/ALLOW
                :max-sensitivity (:sensitivity record)
                :policy-version (:policy-version record)
                :details {:record-id (:id record)
                          :resource (:resource record)
                          :owner (:owner record)}))

(defn- refusal
  "Why `record` may not be written at all, or nil to admit it (§MM-3).

   Ordered shape, authority, recordability. Every check is free of side effects,
   so a refusal leaves the store and its audit chain exactly as they were — the
   audit write is the first thing that leaves a mark, and it happens only for a
   write that will be admitted. Recordability is settled before approval
   deliberately: there is nothing to approve in a write the store could not log.

   Approval is decided separately, against the record the write produces, which
   may be a merge of the caller's record with one already stored."
  [record opts]
  (or (invalid-metadata record)
      (when (out-of-scope? record opts)
        {:reason :sake.memory/WRITE_OUT_OF_SCOPE
         :detail {:owner (:owner record) :tenant (:tenant record)}})
      (when (nil? (:auditor opts))
        {:reason :sake.memory/UNAUDITED_WRITE})))

(defn- delete-refusal
  "Why `record` may not be deleted, or nil to admit it (§MM-7).

   A principal may delete their own record in their own tenant. Deletion across
   tenants or by another principal is refused."
  [record opts]
  (or (when (nil? (:auditor opts))
        {:reason :sake.memory/UNAUDITED_DELETE})
      (when (or (not= (:tenant opts) (:tenant record))
                (not= (:principal opts) (:owner record)))
        {:reason :sake.memory/DELETE_OUT_OF_SCOPE
         :detail {:principal (:principal opts)
                  :tenant (:tenant opts)
                  :owner (:owner record)
                  :record-tenant (:tenant record)}})))

(defn store
  "An in-memory MemoryStore.

   `:clock` is a fn returning epoch millis, fixed at construction rather than
   passed per call: a caller that can name the time can extend an expiry or
   hide one. Tests fix it; a deployment passes its own."
  [& {:keys [clock emit relevance]
      :or {relevance default-relevance-scorer}}]
  (let [records (atom [])
        now (or clock #(System/currentTimeMillis))
        announce (or emit (fn [_]))]
    (reify MemoryStore
      (write! [_ record opts]
        (if-let [refusal (refusal record opts)]
          (assoc refusal :ok? false)
          (let [incoming (assoc record
                                :id (or (:id record)
                                        (str (java.util.UUID/randomUUID)))
                                :sensitivity (effective-sensitivity record)
                                :taint-sources (into #{} (:taint-sources record))
                                :created-at (now)
                                :updated-at (now)
                                :deleted? (boolean (:deleted? record)))
                target (merge-target @records incoming (now) relevance)
                merged (when target (merge-records target incoming))
                ;; A refused merge is not a refused write: the candidate is
                ;; stored on its own, which is what the boundary keeps apart.
                merged? (boolean (:ok? merged))
                effective (if merged? (:record merged) incoming)]
            (if-let [refusal (approval-refusal effective opts (now))]
              (assoc refusal :ok? false)
              (let [stamped (assoc effective :updated-at (now))
                    ;; Audit first, publish second: `guarded` runs the store
                    ;; change only once the write-ahead record is durable, so a
                    ;; failed audit leaves nothing for a later query to find
                    ;; (§EV-3).
                    outcome (audit/guarded
                             (:auditor opts)
                             (audit-write-record stamped opts)
                             (fn []
                               (if merged?
                                 (swap! records
                                        (fn [stored]
                                          (mapv #(if (= (:id %) (:id target))
                                                   stamped
                                                   %)
                                                stored)))
                                 (swap! records conj stamped))
                               {:ok? true :record stamped}))]
                (if (:blocked? outcome)
                  {:ok? false
                   :reason :sake.audit/AUDIT_WRITE_FAILED
                   :detail {:error (some-> ^Throwable (:error outcome)
                                           .getMessage)}}
                  (assoc (:value outcome) :merged? merged?)))))))
      (query [_ authorization-scope criteria]
        (filterv (fn [record]
                   (and (matches-criteria? record criteria)
                        (authorized? record authorization-scope (now))
                        (relevant? relevance record criteria)))
                 @records))
      (query [this authorization-scope]
        (query this authorization-scope {}))
      (retrieve [this authorization-scope criteria]
        (let [found (query this authorization-scope criteria)]
          (when (seq found)
            (swap! records touch (map :id found) (now)))
          (mapv #(->item % (now)) found)))
      (retrieve [this authorization-scope]
        (retrieve this authorization-scope {}))
      (revalidation-required [_ authorization-scope]
        (let [at (now)
              due (filterv (fn [record]
                             (and (visible-to? record authorization-scope)
                                  (revalidation-due? record at)))
                           @records)
              ;; Only the first sighting is announced: an event per lookup would
              ;; turn a fact into a stream of noise.
              first-seen (filterv #(nil? (:revalidation-required-at %)) due)]
          (when (seq due)
            (swap! records mark-revalidation (map :id due) at))
          (doseq [record first-seen]
            (announce {:event-type :sake.event/MEMORY_REVALIDATION_REQUIRED
                       :record-id (:id record)
                       :tenant (:tenant record)
                       :owner (:owner record)
                       :resource (:resource record)
                       :created-at (:created-at record)
                       :at at}))
          ;; Read back, so what is returned carries the stamp this call made.
          (let [ids (set (map :id due))]
            (mapv #(assoc % :revalidation-required true)
                  (filterv #(contains? ids (:id %)) @records)))))
      (delete! [_ id opts]
        (let [record (first (filterv #(= (:id %) id) @records))]
          (if-not record
            {:ok? false
             :reason :sake.memory/RECORD_NOT_FOUND
             :detail {:id id}}
            (if-let [refusal (delete-refusal record opts)]
              (assoc refusal :ok? false)
              (let [deleted (assoc record :deleted? true :deleted-at (now))
                    outcome (audit/guarded
                             (:auditor opts)
                             (audit-delete-record deleted opts)
                             (fn []
                               (swap! records
                                      (fn [stored]
                                        (mapv #(if (= (:id %) id) deleted %)
                                              stored)))
                               {:ok? true :record deleted}))]
                (if (:blocked? outcome)
                  {:ok? false
                   :reason :sake.audit/AUDIT_WRITE_FAILED
                   :detail {:error (some-> ^Throwable (:error outcome)
                                           .getMessage)}}
                  (assoc (:value outcome) :deleted? true))))))))))
