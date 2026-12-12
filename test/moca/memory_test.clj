(ns moca.memory-test
  "The Memory Store (§3.4): authorization inside the query, retrieval trust, and
   privileged writes (MM-1–MM-4, ID-3)."
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [moca.audit :as audit]
            [moca.config :as cfg]
            [moca.context-manager :as cm]
            [moca.memory :as mem]
            [moca.types :as types]))

;; ---- Fixtures ----

(def ^:private t0 1700000000000)
(def ^:private a-year-ms (* 365 24 3600 1000))

(defn- record
  "A complete memory record (MM-4), unless overridden."
  [& {:as overrides}]
  (merge {:content "alice prefers email over phone"
          :owner "alice"
          :tenant "tenant-a"
          :resource "patient/1"
          :provenance (types/provenance :source-type :user-stated
                                        :source-id "msg-1"
                                        :principal "alice"
                                        :tenant "tenant-a")
          :sensitivity :moca.sensitivity/INTERNAL
          :review-at (+ t0 a-year-ms)}
         overrides))

(defn- scope
  "An authorization scope: who asks, in which tenant, with what clearance."
  [& {:as overrides}]
  (apply mem/scope
         (mapcat identity
                 (merge {:principal "alice"
                         :tenant "tenant-a"
                         :max-sensitivity :moca.sensitivity/CONFIDENTIAL
                         :resources #{"patient/1"}}
                        overrides))))

(defn- auditor
  "An auditor over an in-memory audit store, on the fixture clock."
  ([] (auditor (audit/memory-store)))
  ([audit-store]
   (audit/make-auditor :store audit-store :clock (constantly t0))))

(defn- approval-for
  "A remembered approval covering a write of `r`, as a caller's decision path
   would hold it (§PM-5). Expires a minute after the fixture clock.

   Built from the store's own `required-approval`, so the test asks for exactly
   what the store demands rather than keeping a second copy of the tuple."
  [r & {:as overrides}]
  (merge (mem/required-approval r) {:expires-at (+ t0 60000)} overrides))

(defn- store-with
  "A store holding `records`, on a clock fixed at `t0`.

   Each fixture write carries the acting identity, an auditor and the approval
   the write needs, because a write without them is refused (§MM-3, §EV-3)."
  [records]
  (let [store (mem/store {:clock (constantly t0)})
        audit-log (auditor)]
    (doseq [r records]
      (t/is (:ok? (mem/write! store r {:principal (:owner r)
                                       :tenant (:tenant r)
                                       :auditor audit-log
                                       :approval (approval-for r)}))
            (str "fixture write should succeed: " (pr-str r))))
    store))

;; ---- MM-4: required metadata ----

(t/deftest mm-4-a-write-missing-required-metadata-is-refused
  (let [store (mem/store {:clock (constantly t0)})
        attempt (fn [r] (mem/write! store r {}))]
    (doseq [[field r] [[:owner (dissoc (record) :owner)]
                       [:tenant (dissoc (record) :tenant)]
                       [:provenance (dissoc (record) :provenance)]
                       [:expiry-or-review (dissoc (record) :review-at)]]]
      (let [result (attempt r)]
        (t/is (false? (:ok? result))
              (str "a write without " field " must be refused, not defaulted"))
        (t/is (= :moca.memory/INVALID_RECORD (:reason result))
              (str "the refusal for " field " must be distinguishable"))
        (t/is (some #{field} (get-in result [:detail :missing]))
              (str "the refusal must name " field " so it can be fixed"))))

    (t/testing "a refused write leaves nothing readable"
      (t/is (= [] (mem/query store (scope)))))))

(t/deftest mm-4-an-unlabelled-write-gets-the-default-sensitivity
  (let [store (store-with [(dissoc (record) :sensitivity)])]
    (t/is (= [cfg/default-sensitivity]
             (mapv :sensitivity (mem/query store (scope))))
          "unlabelled internal data defaults; it is the only MM-4 field that does")))

(t/deftest mm-4-an-unknown-sensitivity-label-is-refused
  (let [store (mem/store {:clock (constantly t0)})
        result (mem/write! store (record {:sensitivity :moca.sensitivity/SECRET}) {})]
    (t/is (false? (:ok? result))
          "a label the rank function cannot order must not enter the store")
    (t/is (= :moca.memory/INVALID_RECORD (:reason result)))
    (t/is (= [:sensitivity] (get-in result [:detail :invalid])))
    (t/is (= [] (mem/query store (scope))))))

;; ---- MM-2: retrieved memory is UNTRUSTED ----

(t/deftest mm-2-retrieval-is-untrusted-whatever-the-record-claims
  (let [store (store-with [(record {:sensitivity :moca.sensitivity/CONFIDENTIAL
                                    ;; A record claiming its own trust is exactly
                                    ;; the claim MM-2 refuses to honour.
                                    :trust :moca.trust/TRUSTED})])
        items (mem/retrieve store (scope))
        item  (first items)]
    (t/is (= 1 (count items)))
    (t/is (= [:moca.trust/UNTRUSTED] (mapv :trust items))
          "retrieved memory is UNTRUSTED: a stored trust label must not smuggle it in")
    (t/is (= [:moca.sensitivity/CONFIDENTIAL] (mapv :sensitivity items))
          "the item keeps the record's label, not the caller's clearance and not the default")
    (t/is (= [:memory] (mapv :role items))
          "retrieved memory is labelled as memory, not as user or assistant speech")
    (t/is (= "msg-1" (get-in item [:provenance :source-id]))
          "provenance travels with the content (MM-4, TF-1)")
    (t/is (= t0 (get-in item [:provenance :retrieved-at]))
          "the store's clock says when it was read")
    (t/is (contains? (:taint-sources item) (:id (first (mem/query store (scope)))))
          "the record is a taint source, so derived content inherits its influence")))

(t/deftest mm-2-retrieval-goes-through-the-same-authorization-as-query
  (let [store (store-with [(record)])]
    (t/is (= [] (mem/retrieve store (scope :tenant "tenant-b")))
          "the automatic path cannot read across a tenant either")
    (t/is (= [] (mem/retrieve store (scope :max-sensitivity :moca.sensitivity/PUBLIC)))
          "nor above the caller's clearance")))

(t/deftest mm-2-retrieved-items-serialize-as-untrusted-blocks
  (let [store (store-with [(record {:sensitivity :moca.sensitivity/CONFIDENTIAL})])
        request (cm/serialize-request
                 (cm/build-context {:run-id "run-1"
                                    :items (mem/retrieve store (scope))}))]
    (t/is (str/includes? request "trust=\"UNTRUSTED\"")
          "the model reads the label before the content it applies to")
    (t/is (str/includes? request "sensitivity=\"CONFIDENTIAL\"")
          "the stored label is what the request states")
    (t/is (str/includes? request "alice prefers email over phone")
          "the content itself reaches the request")))

;; ---- MM-3, EV-3: a write is scoped and audited before it is visible ----

(defn- write-as
  "Write `r` as `alice` in `tenant-a`, with an auditor unless overridden."
  [store r & {:as opts}]
  (mem/write! store r (merge {:principal "alice"
                              :tenant "tenant-a"
                              :auditor (auditor)}
                             opts)))

(t/deftest mm-3-a-write-outside-the-actors-scope-is-refused
  (let [store (mem/store {:clock (constantly t0)})]
    (t/testing "a record filed under another tenant"
      (let [result (write-as store (record {:tenant "tenant-b"}))]
        (t/is (false? (:ok? result)))
        (t/is (= :moca.memory/WRITE_OUT_OF_SCOPE (:reason result))
              "the refusal names the scope, not the shape of the record")))

    (t/testing "a record filed under another principal"
      (let [result (write-as store (record {:owner "bob"}))]
        (t/is (false? (:ok? result)))
        (t/is (= :moca.memory/WRITE_OUT_OF_SCOPE (:reason result))
              "a principal writes into its own memory, not someone else's")))

    (t/testing "an unstated acting identity cannot write at all"
      (t/is (= :moca.memory/WRITE_OUT_OF_SCOPE
               (:reason (mem/write! store (record) {:auditor (auditor)})))))

    (t/is (= [] (mem/query store (scope)))
          "nothing out of scope became readable")))

(t/deftest ev-3-a-write-is-audited-before-the-record-is-readable
  (let [store (mem/store {:clock (constantly t0)})
        visible-during-audit (atom ::audit-not-written)
        spy (reify audit/AuditStore
              (append! [_ record]
                (reset! visible-during-audit (mem/query store (scope)))
                record)
              (entries [_] [])
              (entries-for-run [_ _] []))
        written (write-as store (record) :auditor (auditor spy))]

    (t/is (:ok? written) "the fixture write must succeed")
    (t/is (= [] @visible-during-audit)
          "the record must not be readable while its audit record is being written")
    (t/is (= 1 (count (mem/query store (scope))))
          "it is readable once the audit write returned")))

(t/deftest ev-3-the-audit-record-says-what-was-written-and-by-whom
  (let [store (mem/store {:clock (constantly t0)})
        log (audit/memory-store)
        r (record {:sensitivity :moca.sensitivity/CONFIDENTIAL})]
    (write-as store r :auditor (auditor log) :approval (approval-for r))
    (let [entry (first (audit/entries log))]
      (t/is (= :moca.event/MEMORY_WRITE (:event_type entry))
            "a memory write has its own audit event type")
      (t/is (= "alice" (:principal entry)))
      (t/is (= "tenant-a" (:tenant entry)))
      (t/is (= :moca.sensitivity/CONFIDENTIAL (:max_sensitivity entry))
            "the audit carries the label, not just the fact of a write"))))

(t/deftest ev-3-a-write-whose-audit-fails-is-refused-and-leaves-nothing
  (let [store (mem/store {:clock (constantly t0)})
        broken (reify audit/AuditStore
                 (append! [_ _] (throw (java.io.IOException. "disk full")))
                 (entries [_] [])
                 (entries-for-run [_ _] []))
        result (write-as store (record) :auditor (auditor broken))]
    (t/is (false? (:ok? result)))
    (t/is (= :moca.audit/AUDIT_WRITE_FAILED (:reason result))
          "the refusal names the audit failure, so it is not mistaken for a bad record")
    (t/is (= [] (mem/query store (scope)))
          "an unaudited record must not become readable")))

(t/deftest mm-3-a-write-without-an-auditor-is-refused
  (let [store (mem/store {:clock (constantly t0)})
        result (mem/write! store (record) {:principal "alice" :tenant "tenant-a"})]
    (t/is (false? (:ok? result)))
    (t/is (= :moca.memory/UNAUDITED_WRITE (:reason result))
          "an un-auditable write is not permitted, not silently unlogged")
    (t/is (= [] (mem/query store (scope))))))

;; ---- MM-3: approval for shared, sensitive and externally influential writes ----

(t/deftest mm-3-a-shared-sensitive-or-externally-influential-write-needs-approval
  (let [store (mem/store {:clock (constantly t0)})]
    (doseq [[why trigger r]
            [[:shared :shared (record {:shared? true})]
             [:confidential :sensitivity
              (record {:sensitivity :moca.sensitivity/CONFIDENTIAL})]
             [:restricted :sensitivity
              (record {:sensitivity :moca.sensitivity/RESTRICTED_PHI_PII})]
             [:externally-influential :externally-influential
              (record {:externally-influential? true})]]]
      (let [result (write-as store r)]
        (t/is (false? (:ok? result))
              (str "a " why " write must not proceed unapproved"))
        (t/is (= :moca.memory/APPROVAL_REQUIRED (:reason result))
              (str "the " why " refusal must be distinguishable from a bad record"))
        (t/is (some #{trigger} (get-in result [:detail :required-for]))
              (str "the " why " refusal must report " trigger
                   " as what made the write privileged"))))

    (t/is (= [] (mem/query store (scope)))
          "no unapproved write became readable")

    (t/testing "an ordinary internal write needs no approval"
      (t/is (nil? (mem/required-approval (record)))
            "unshared INTERNAL data is the principal's own business")
      (t/is (:ok? (write-as store (record)))
            "and it is written without one"))))

(t/deftest mm-3-the-required-approval-names-the-operation-it-covers
  (let [approval (mem/required-approval (record {:shared? true
                                                 :externally-influential? true}))]
    (t/is (= :moca.memory/WRITE (:operation approval))
          "a write approval is not a read approval")
    (t/is (= "memory_write" (:tool approval))
          "it names the explicit path's tool")
    (t/is (= "patient/1" (:target approval))
          "the target is the resource, so one approval cannot cover the store")
    (t/is (= #{"tenant-a"} (:data-scope approval))
          "the data scope is the tenant the record lives in")
    (t/is (= "alice" (:principal approval))
          "it is granted to a principal, not to everyone")
    (t/is (= :moca.sensitivity/INTERNAL (:sensitivity-level approval))
          "the label the approval was granted for is part of the tuple")))

(t/deftest mm-3-a-covering-approval-admits-a-privileged-write
  (let [store (mem/store {:clock (constantly t0)})
        r (record {:shared? true :sensitivity :moca.sensitivity/CONFIDENTIAL})
        result (write-as store r :approval (approval-for r))]
    (t/is (:ok? result)
          (str "an approval covering this exact write must admit it: "
               (pr-str result)))
    (t/is (= 1 (count (mem/query store (scope))))
          "and only then is the record readable")))

(t/deftest mm-3-an-approval-that-does-not-cover-the-write-is-refused
  (let [store (mem/store {:clock (constantly t0)})
        r (record {:shared? true})
        refused? (fn [approval]
                   (= :moca.memory/APPROVAL_REQUIRED
                      (:reason (write-as store r :approval approval))))]

    (t/is (refused? nil)
          "an absent approval is not an approval")
    (t/is (refused? (approval-for (record {:shared? true :resource "patient/2"})))
          "an approval for another target does not cover this record")
    (t/is (refused? (approval-for (record {:shared? true :tenant "tenant-b"})))
          "an approval granted in another tenant does not travel")
    (t/is (refused? (approval-for (record {:shared? true :owner "bob"})))
          "an approval granted to another principal does not travel")
    (t/is (refused? (approval-for (record {:shared? true
                                           :sensitivity
                                           :moca.sensitivity/CONFIDENTIAL})))
          "an approval for a public write does not cover a sensitive one")
    (t/is (refused? (approval-for r :expires-at (dec t0)))
          "an expired approval is not an approval")
    (t/is (refused? (assoc (approval-for r) :operation :moca.memory/READ))
          "an approval for a different operation does not cover a write")

    (t/is (= [] (mem/query store (scope)))
          "nothing that was refused became readable")))

(t/deftest mm-3-a-refused-write-leaves-no-audit-trace
  (let [store (mem/store {:clock (constantly t0)})
        log (audit/memory-store)
        result (write-as store (record {:shared? true}) :auditor (auditor log))]
    (t/is (= :moca.memory/APPROVAL_REQUIRED (:reason result)))
    (t/is (= [] (audit/entries log))
          (str "approval is decided before the audit write, so a refused write "
               "leaves no entry claiming it was allowed"))))

;; ---- MM-5: dedup and merge ----

(defn- stamped
  "A record as the store would hold it: identity, timestamps and label
   assigned. `merge-records` is pure, so its inputs are built, not written."
  [& {:as overrides}]
  (merge (record {:id "rec-a"
                  :created-at t0
                  :updated-at t0
                  :taint-sources #{"src-a"}})
         overrides))

(t/deftest t11-a-permitted-merge-keeps-the-union-of-taint-and-provenance
  (let [older (stamped {:id "rec-a"
                        :created-at t0
                        :updated-at t0
                        :taint-sources #{"src-a"}
                        :sensitivity :moca.sensitivity/INTERNAL
                        :provenance (types/provenance :source-type :user-stated
                                                      :source-id "msg-1"
                                                      :principal "alice"
                                                      :tenant "tenant-a")})
        newer (stamped {:id "rec-b"
                        :created-at (+ t0 1000)
                        :updated-at (+ t0 2000)
                        :content "alice prefers email over phone, and not SMS"
                        :taint-sources #{"src-b"}
                        :sensitivity :moca.sensitivity/CONFIDENTIAL
                        :provenance (types/provenance :source-type :tool-output
                                                      :source-id "msg-2"
                                                      :principal "alice"
                                                      :tenant "tenant-a")})
        merged (mem/merge-records older newer)]

    (t/is (:ok? merged)
          (str "the same tenant, owner and policy may merge: " (pr-str merged)))

    (let [r (:record merged)]
      (t/is (= #{"src-a" "src-b"} (:taint-sources r))
            "the union of taint: a merge cannot launder a source away")
      (t/is (= :moca.sensitivity/CONFIDENTIAL (:sensitivity r))
            "the highest label of the inputs")
      (t/is (= #{"msg-1" "msg-2"} (set (get-in r [:provenance :derived-from])))
            "provenance includes both sources")
      (t/is (= "rec-a" (:id r))
            "the older identity survives, so nothing pointing at it is orphaned")
      (t/is (= t0 (:created-at r))
            "and a merge does not reset when the fact was first recorded")
      (t/is (= (+ t0 2000) (:updated-at r))
            "but it does record that the fact changed")
      (t/is (= "alice prefers email over phone, and not SMS" (:content r))
            "the newest account of the fact is the one kept")))

  (t/testing "what a merge unions does not depend on argument order"
    (let [a (stamped {:id "rec-a" :created-at t0 :updated-at t0
                      :taint-sources #{"src-a"}})
          b (stamped {:id "rec-b" :created-at (+ t0 1000) :updated-at (+ t0 2000)
                      :taint-sources #{"src-b"}
                      :sensitivity :moca.sensitivity/CONFIDENTIAL})
          symmetric (fn [x y]
                      (select-keys (:record (mem/merge-records x y))
                                   [:taint-sources :sensitivity :updated-at
                                    :expires-at :review-at]))]
      (t/is (= (symmetric a b) (symmetric b a))
            "the union and the timestamps do not depend on which came first")
      (t/is (= "rec-a" (:id (:record (mem/merge-records a b))))
            "the record merged into keeps its identity")
      (t/is (= "rec-b" (:id (:record (mem/merge-records b a))))
            "so a merge never renames the record something points at"))))

(t/deftest mm-5-a-merge-cannot-cross-a-boundary
  (let [a (stamped {:id "rec-a"})]
    (doseq [[boundary other]
            [[:tenant (stamped {:id "rec-b" :tenant "tenant-b"})]
             [:owner (stamped {:id "rec-b" :owner "bob"})]
             [:policy-version (stamped {:id "rec-b" :policy-version "policy-2"})]]]
      (let [result (mem/merge-records a other)]
        (t/is (false? (:ok? result))
              (str "a merge across " boundary " must be refused"))
        (t/is (= :moca.memory/MERGE_BOUNDARY_CROSSED (:reason result))
              (str "the " boundary " refusal must be distinguishable"))
        (t/is (= boundary (get-in result [:detail :boundary]))
              (str "the refusal must name the " boundary " it would have crossed"))))))

(t/deftest mm-5-a-merge-does-not-extend-a-records-life
  (let [a (stamped {:id "rec-a" :expires-at (+ t0 1000) :review-at (+ t0 5000)})
        b (stamped {:id "rec-b" :created-at (+ t0 100) :expires-at (+ t0 9000)
                    :review-at (+ t0 9000)})
        r (:record (mem/merge-records a b))]
    (t/is (= (+ t0 1000) (:expires-at r))
          "the shorter life wins: merging is not a way to keep a stale fact alive")
    (t/is (= (+ t0 5000) (:review-at r))
          "nor a way to postpone a review the record is already due")))

(t/deftest mm-5-a-write-with-a-matching-dedup-key-merges-into-the-stored-record
  (let [store (mem/store {:clock (constantly t0)})
        log (audit/memory-store)
        first-write (write-as store (record {:dedup-key "pref"
                                             :taint-sources #{"src-a"}})
                              :auditor (auditor log))
        second-write (write-as store (record {:dedup-key "pref"
                                              :content "alice prefers email"
                                              :taint-sources #{"src-b"}})
                               :auditor (auditor log))]
    (t/is (:ok? first-write))
    (t/is (:merged? second-write)
          (str "the second write collapses into the first: " (pr-str second-write)))

    (let [records (mem/query store (scope))]
      (t/is (= 1 (count records)) "one record, not two")
      (t/is (= (:id (:record first-write)) (:id (first records)))
            "the stored identity is kept")
      (t/is (= #{"src-a" "src-b"} (:taint-sources (first records)))
            "the new taint is added to what was there, never instead of it")
      (t/is (= "alice prefers email" (:content (first records)))
            "and the newer content is what the record now says"))

    (t/is (= 2 (count (audit/entries log)))
          "both writes are audited: a merge is still a privileged write")))

(t/deftest mm-5-records-without-a-dedup-key-never-merge
  (let [store (mem/store {:clock (constantly t0)})]
    (write-as store (record {:content "alice prefers email over phone"}))
    (write-as store (record {:content "the quarterly budget was approved yesterday"}))
    (t/is (= 2 (count (mem/query store (scope))))
          "without a dedup-key, dissimilar records do not merge")))

(t/deftest mm-5-a-refused-merge-stores-the-candidate-separately
  (let [store (mem/store {:clock (constantly t0)})]
    (write-as store (record {:dedup-key "pref" :policy-version "policy-1"}))
    (let [result (write-as store (record {:dedup-key "pref"
                                          :policy-version "policy-2"
                                          :content "newer"}))]
      (t/is (:ok? result) "a refused merge is not a refused write")
      (t/is (false? (:merged? result)) "but it is not a merge either")
      (t/is (= 2 (count (mem/query store (scope))))
            (str "both records survive: the boundary that blocked the merge "
                 "is what keeps them apart")))))

(t/deftest mm-5-a-dead-record-is-not-a-merge-target
  (let [store (mem/store {:clock (constantly t0)})]
    (write-as store (record {:dedup-key "pref" :deleted? true}))
    (let [result (write-as store (record {:dedup-key "pref"}))]
      (t/is (false? (:merged? result))
            "merging into a deleted record would resurrect it")
      (t/is (= ["alice prefers email over phone"]
               (mapv :content (mem/query store (scope))))))))

(t/deftest mm-5-a-merge-is-approved-as-the-record-it-produces
  (let [store (mem/store {:clock (constantly t0)})
        sensitive (record {:dedup-key "pref"
                           :sensitivity :moca.sensitivity/CONFIDENTIAL})
        plain (record {:dedup-key "pref" :sensitivity :moca.sensitivity/INTERNAL})]
    (t/is (:ok? (write-as store sensitive :approval (approval-for sensitive))))

    (let [refused (write-as store plain)]
      (t/is (= :moca.memory/APPROVAL_REQUIRED (:reason refused))
            "this write produces a CONFIDENTIAL record, so it needs that approval")
      (t/is (= 1 (count (mem/query store (scope))))
            "and nothing was added or merged in"))

    (let [approved (write-as store plain :approval (approval-for sensitive))]
      (t/is (:merged? approved)
            "approval for the record it produces is what a merge needs")
      (t/is (= 1 (count (mem/query store (scope))))))))

;; ---- MM-6: sliding TTL, absolute max age, re-validation ----

(def ^:private a-day (* 24 3600 1000))

(defn- movable-clock
  "A store on a clock the test can move, since MM-6 is about time passing.
   `advance!` returns the new time."
  []
  (let [now (atom t0)]
    {:store (mem/store {:clock (fn [] @now)})
     :advance! (fn [ms] (swap! now + ms))}))

(t/deftest mm-6-the-configured-windows-are-the-documented-ones
  (t/is (= 7776000000 cfg/memory-sliding-ttl-ms)
        "the sliding window is 90 days")
  (t/is (= 31536000000 cfg/memory-absolute-max-age-ms)
        "the absolute ceiling is 365 days"))

(t/deftest mm-6-a-sliding-window-runs-out-when-nothing-retrieves-the-record
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (advance! a-day)
    (t/is (= 1 (count (mem/query store (scope))))
          "it is fresh on day one")
    (advance! cfg/memory-sliding-ttl-ms)
    (t/is (= [] (mem/query store (scope)))
          "a record nobody retrieved for the whole window is gone")))

(t/deftest mm-6-retrieval-refreshes-the-sliding-window
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (advance! (- cfg/memory-sliding-ttl-ms (* 10 a-day)))
    (t/is (= 1 (count (mem/retrieve store (scope))))
          "retrieved with ten days to spare")
    (advance! (* 20 a-day))
    (t/is (= 1 (count (mem/query store (scope))))
          "twenty days after the retrieval the window has not run out")
    (t/is (some? (:last-retrieved-at (first (mem/query store (scope)))))
          "retrieval is what the window counts from")))

(t/deftest mm-6-query-does-not-refresh-the-sliding-window
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (advance! (* 45 a-day))
    (t/is (= 1 (count (mem/query store (scope)))) "a query can read it")
    (advance! (* 46 a-day))
    (t/is (= [] (mem/query store (scope)))
          "but reading it through the explicit path does not keep it alive")))

(t/deftest t18-daily-retrieval-cannot-refresh-past-the-absolute-ceiling
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (dotimes [_ 200]
      (advance! a-day)
      (mem/retrieve store (scope)))
    (t/is (= 1 (count (mem/query store (scope))))
          "daily retrieval keeps the sliding window open, so it is not vacuous")

    (dotimes [_ 200]
      (advance! a-day)
      (mem/retrieve store (scope)))
    (t/is (= [] (mem/query store (scope)))
          "but the absolute ceiling is not refreshed by retrieving the record")
    (t/is (= 1 (count (mem/revalidation-required store (scope))))
          (str "it surfaces for re-validation instead of refreshing itself "
               "into immortality"))))

(t/deftest mm-6-revalidation-is-visible-and-not-a-silent-deletion
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (let [at (advance! cfg/memory-absolute-max-age-ms)
          due (mem/revalidation-required store (scope))]
      (t/is (= [] (mem/query store (scope))) "it is not returned as fresh")
      (t/is (= 1 (count due)))
      (t/is (true? (:revalidation-required (first due)))
            "so the caller can tell it apart from a fresh record")
      (t/is (= at (:revalidation-required-at (first due)))
            "and the moment it was flagged is recorded")
      (t/is (false? (:deleted? (first due)))
            "it is not deleted either: someone has to decide"))))

(t/deftest mm-6-the-revalidation-event-is-announced-once
  (let [now (atom t0)
        events (atom [])
        store (mem/store {:clock (fn [] @now)
                          :emit (fn [event] (swap! events conj event))})]
    (write-as store (record))
    (swap! now + cfg/memory-absolute-max-age-ms)
    (mem/revalidation-required store (scope))
    (mem/revalidation-required store (scope))
    (t/is (= 1 (count @events))
          "re-validation is announced once, not on every lookup")
    (t/is (= :moca.event/MEMORY_REVALIDATION_REQUIRED
             (:event-type (first @events))))
    (t/is (= "tenant-a" (:tenant (first @events)))
          "the event carries identifiers, never content")))

(t/deftest mm-6-the-revalidation-listing-is-still-authorized
  (let [{:keys [store advance!]} (movable-clock)]
    (write-as store (record))
    (advance! cfg/memory-absolute-max-age-ms)
    (t/is (= [] (mem/revalidation-required store (scope :tenant "tenant-b")))
          "stale is not the same as public: MM-1 still decides")
    (t/is (= []
             (mem/revalidation-required
              store (scope :max-sensitivity :moca.sensitivity/PUBLIC)))
          "nor above the caller's clearance")))

;; ---- MM-6: the relevance floor ----

(defn- scored-store
  "A store whose relevance seam always returns `score`, so the floor can be
   exercised without an embedding model."
  [score]
  (mem/store {:clock (constantly t0)
              :relevance (fn [_record _criteria] score)}))

(t/deftest mm-6-the-configured-relevance-floor-is-the-documented-one
  (t/is (= 0.70 cfg/memory-min-relevance)
        "records scoring below this are evicted rather than returned"))

(t/deftest mm-6-a-record-below-the-relevance-floor-is-not-returned
  (let [below (scored-store (- cfg/memory-min-relevance 0.01))
        at (scored-store cfg/memory-min-relevance)
        above (scored-store 0.95)]
    (doseq [store [below at above]]
      (write-as store (record)))

    (t/is (= [] (mem/query below (scope)))
          "below the floor the record is not surfaced at all")
    (t/is (= [] (mem/retrieve below (scope)))
          "the automatic path applies the same floor")
    (t/is (= 1 (count (mem/query at (scope))))
          "the floor is inclusive, so a record exactly at it survives")
    (t/is (= 1 (count (mem/query above (scope))))
          "and a clearly relevant record is returned")))

(t/deftest mm-6-the-relevance-seam-sees-the-lookup-it-scores
  (let [asked (atom nil)
        store (mem/store {:clock (constantly t0)
                          :relevance (fn [_record criteria]
                                       (reset! asked criteria)
                                       cfg/memory-min-relevance)})]
    (write-as store (record))
    (mem/query store (scope) {:resource "patient/1"})
    (t/is (= {:resource "patient/1"} @asked)
          "the scorer is asked about this lookup, not about relevance in the abstract")))

(t/deftest mm-6-an-unconfigured-store-does-not-apply-a-floor
  (let [store (mem/store {:clock (constantly t0)})]
    (write-as store (record))
    (t/is (= 1 (count (mem/query store (scope))))
          "with no scorer there is no score to judge, so nothing is evicted")))

;; ---- MM-1, ID-3, T10: authorization happens in the query ----

(t/deftest t10-a-tenant-b-query-does-not-yield-tenant-a-record
  (let [store (store-with [(record)])
        ;; Tenant B asks as the same principal, for the same resource.
        as-b  (scope :tenant "tenant-b")
        the-record (first (mem/query store (scope)))]

    (t/testing "the record is visible to its own tenant, so this is not vacuous"
      (t/is (= 1 (count (mem/query store (scope))))
            "the fixture record must exist for tenant A"))

    (t/testing "tenant B gets nothing"
      (t/is (= [] (mem/query store as-b))
            "a cross-tenant read must return no row, not a filtered one")
      (t/is (= [] (mem/query store as-b {:id (:id the-record)}))
            "naming the record id must not fetch it across tenants")
      (t/is (= [] (mem/query store as-b {:resource "patient/1"}))
            "naming a resource in scope must not fetch another tenant's row"))))

(t/deftest mm-1-a-record-above-clearance-is-not-yielded-at-all
  (let [store (store-with [(record {:sensitivity :moca.sensitivity/RESTRICTED_PHI_PII})])]
    (t/is (= [] (mem/query store (scope :max-sensitivity :moca.sensitivity/CONFIDENTIAL)))
          "the store must not yield a row the caller may not read, to be filtered later")
    (t/is (= 1 (count (mem/query store (scope :max-sensitivity
                                              :moca.sensitivity/RESTRICTED_PHI_PII))))
          "a caller with the clearance does get it")))

(t/deftest mm-1-a-deleted-or-expired-record-is-not-yielded
  (let [store (store-with [(record {:deleted? true})
                           (record {:content "expired" :expires-at (dec t0)})
                           (record {:content "live" :expires-at (inc t0)})])
        results (mem/query store (scope))]
    (t/is (= ["live"] (mapv :content results))
          "deleted and expired rows are absent, not flagged")))

(t/deftest mm-1-an-incomplete-scope-yields-nothing
  (let [store (store-with [(record)])]
    (t/is (= [] (mem/query store (scope :max-sensitivity nil)))
          "an unstated clearance is not an unlimited one")
    (t/is (= [] (mem/query store (scope :principal nil)))
          "an unstated principal reads nothing")
    (t/is (= [] (mem/query store (scope :tenant nil)))
          "an unstated tenant reads nothing")))

(t/deftest mm-1-a-record-is-visible-to-its-owner-or-when-shared
  (let [private-store (store-with [(record {:owner "bob"})])]
    (t/is (= [] (mem/query private-store (scope :principal "alice")))
          "another principal cannot read bob's private record")
    (t/is (= 1 (count (mem/query private-store (scope :principal "bob"))))
          "the owner reads their own record"))

  (let [shared-store (store-with [(record {:owner "bob" :shared? true})])]
    (t/is (= 1 (count (mem/query shared-store (scope :principal "alice"))))
          "a shared record is readable by another principal in the same tenant")
    (t/is (= [] (mem/query shared-store (scope :principal "alice"
                                               :tenant "tenant-b")))
          "sharing a record does not move it across the tenant boundary")))

(t/deftest mm-1-a-resource-outside-the-caller-scope-is-not-yielded
  (let [store (store-with [(record {:resource "patient/2"})])]
    (t/is (= [] (mem/query store (scope :resources #{"patient/1"})))
          "the caller's resource scope is what it may read")
    (t/is (= []
             (mem/query store (scope :resources #{"patient/1"})
                        {:resource "patient/2"}))
          "naming the resource in the query must not widen the scope")))

;; ---- #79: computed dedup identity and embedding-backed scoring ----

(defn- failing-scorer
  "A relevance scorer that always throws, standing in for a broken embedding
   model. Used to verify fail-closed behaviour."
  [record criteria]
  (throw (ex-info "embedding service unavailable" {})))

(t/deftest mm-79-computed-dedup-identity-same-fact-merges-without-key
  (t/testing "Two records stating the same fact merge without a dedup-key"
    (with-redefs [cfg/memory-similarity-threshold 0.5]
      (let [store (mem/store {:clock (constantly t0)})
            log (audit/memory-store)
            first-write (write-as store (record {:content "alice prefers email over phone"
                                                 :taint-sources #{"src-a"}})
                                  :auditor (auditor log))
            second-write (write-as store (record {:content "alice prefers email over phone call"
                                                  :taint-sources #{"src-b"}})
                                   :auditor (auditor log))]
        (t/is (:ok? first-write))
        (t/is (:merged? second-write)
              "similarity score above threshold means same fact")

        (let [records (mem/query store (scope))]
          (t/is (= 1 (count records)) "one record, not two")
          (t/is (= #{"src-a" "src-b"} (:taint-sources (first records)))
                "union of taint sources is kept")
          (t/is (= :moca.sensitivity/INTERNAL
                   (:sensitivity (first records)))
                "higher sensitivity label wins"))))))

(t/deftest mm-79-same-resource-vocabulary-does-not-merge
  (t/testing "Records sharing only a resource or vocabulary do not merge"
    (let [store (mem/store {:clock (constantly t0)})
          log (audit/memory-store)
          r1 (write-as store (record {:content "patient 123 is due for blood test"})
                       :auditor (auditor log))
          r2 (write-as store (record {:content "schedule blood test for patient 123"})
                       :auditor (auditor log))]
      (t/is (:ok? r1))
      (t/is (false? (:merged? r2))
            "shared vocabulary alone is below the similarity threshold")

      (t/is (= 2 (count (mem/query store (scope))))
            "two distinct records remain"))))

(t/deftest mm-79-scorer-failure-fails-closed
  (t/testing "A scorer that cannot answer fails closed: no merge attempted"
    (let [store (mem/store {:clock (constantly t0)
                            :relevance failing-scorer})
          log (audit/memory-store)
          first-write (write-as store (record {:content "alice prefers email"})
                                :auditor (auditor log))
          second-write (write-as store (record {:content "alice likes email"})
                                 :auditor (auditor log))]
      (t/is (:ok? first-write))
      (t/is (false? (:merged? second-write))
            "scorer failure means no merge target is found")

      (t/is (= 0 (count (mem/query store (scope))))
            "relevance floor fails closed: no records surfaced when scorer throws"))))

(t/deftest mm-79-relevance-floor-fails-closed-on-scorer-error
  (t/testing "A scorer that throws means the relevance floor is not silently skipped"
    (let [store (mem/store {:clock (constantly t0)
                            :relevance failing-scorer})
          log (audit/memory-store)]
      (write-as store (record {:content "some content"}) :auditor (auditor log))

      (t/is (= [] (mem/query store (scope)))
            "query returns nothing when the scorer cannot answer")
      (t/is (= [] (mem/retrieve store (scope)))
            "retrieve returns nothing when the scorer cannot answer"))))

(t/deftest mm-79-scoring-never-sees-unauthorized-record
  (t/testing "Similarity scoring only considers records the scope may read"
    (let [store (mem/store {:clock (constantly t0)})
          log (audit/memory-store)
          ;; Record in tenant-a with very similar content to what alice will write
          _ (write-as store (record {:owner "bob"
                                     :tenant "tenant-b"
                                     :content "alice prefers email over phone"})
                      :auditor (auditor log)
                      :principal "bob"
                      :tenant "tenant-b")
          alice-write (write-as store (record {:content "alice likes email better than phone"})
                                :auditor (auditor log))]
      (t/is (:ok? alice-write))
      (t/is (false? (:merged? alice-write))
            "the record in tenant-b is not considered for scoring (MM-1)")

      (t/is (= 1 (count (mem/query store (scope))))
            "only alice's record is visible to alice's scope"))))

;; ---- MM-7: deletion propagation ----

(defn- delete-as
  "Delete record with id `id` as `alice` in `tenant-a`, with an auditor unless overridden."
  [store id & {:as opts}]
  (mem/delete! store id (merge {:principal "alice"
                                :tenant "tenant-a"
                                :auditor (auditor)}
                               opts)))

(t/deftest mm-7-deletion-removes-record-from-query
  (t/testing "MM-7: a deleted record is not yielded by query"
    (let [store (store-with [(record {:id "rec-1"})
                             (record {:id "rec-2" :content "other record"})])]
      (t/is (= 2 (count (mem/query store (scope)))))

      (let [result (delete-as store "rec-1")]
        (t/is (:ok? result))

        (let [remaining (mem/query store (scope))]
          (t/is (= 1 (count remaining)))
          (t/is (= "rec-2" (:id (first remaining)))))))))

(t/deftest mm-7-deletion-is-cross-tenant-isolated
  (t/testing "MM-7: deletion under tenant A does not affect tenant B's records"
    (let [store (store-with [(record {:id "rec-a" :tenant "tenant-a"})
                             (record {:id "rec-b" :tenant "tenant-b"})])]
      (t/is (= 1 (count (mem/query store (scope :tenant "tenant-a"))))
            "tenant A sees one record")
      (t/is (= 1 (count (mem/query store (scope :tenant "tenant-b"))))
            "tenant B sees one record")

      (let [result (mem/delete! store "rec-a" {:principal "alice"
                                               :tenant "tenant-a"
                                               :auditor (auditor)})]
        (t/is (:ok? result))

        (t/is (= 0 (count (mem/query store (scope :tenant "tenant-a"))))
              "tenant A's record is gone")
        (t/is (= 1 (count (mem/query store (scope :tenant "tenant-b"))))
              "tenant B's record is unaffected")))))

(t/deftest mm-7-deletion-requires-acting-identity
  (t/testing "MM-7: a delete without an auditor is refused"
    (let [store (store-with [(record {:id "rec-1"})])
          result (mem/delete! store "rec-1" {:principal "alice" :tenant "tenant-a"})]
      (t/is (false? (:ok? result)))
      (t/is (= :moca.memory/UNAUDITED_DELETE (:reason result)))
      (t/is (= 1 (count (mem/query store (scope))))
            "nothing was deleted without an auditor"))))

(t/deftest mm-7-deletion-cross-tenant-delete-is-refused
  (t/testing "MM-7: a principal cannot delete another tenant's record"
    (let [store (mem/store {:clock (constantly t0)})
          log (audit/memory-store)
          _ (mem/write! store (record {:id "rec-a" :tenant "tenant-a" :owner "alice"})
                        {:principal "alice" :tenant "tenant-a" :auditor (auditor log)})
          _ (mem/write! store (record {:id "rec-b" :tenant "tenant-b" :owner "bob"})
                        {:principal "bob" :tenant "tenant-b" :auditor (auditor log)})
          result (mem/delete! store "rec-b" {:principal "alice"
                                              :tenant "tenant-a"
                                              :auditor (auditor)})]
      (t/is (false? (:ok? result)))
      (t/is (= :moca.memory/DELETE_OUT_OF_SCOPE (:reason result)))
      (t/is (= 1 (count (mem/query store (scope :tenant "tenant-b"
                                              :principal "bob"))))
            "tenant B's record still exists after refused cross-tenant delete"))))

(t/deftest mm-7-deleted-record-is-not-a-merge_target
  (t/testing "MM-7: a deleted record is not queryable and not resurrected by merge"
    (let [store (mem/store {:clock (constantly t0)})
          log (audit/memory-store)
          deleted (write-as store (record {:id "rec-1" :deleted? true})
                            :auditor (auditor log))
        result (write-as store (record {:id "rec-1" :content "new content"})
                         :auditor (auditor log))]
      (t/is (:ok? deleted))
      (t/is (:ok? result))
      (t/is (false? (:merged? result))
            "writing a deleted record's id does not merge into it")
      (t/is (= 1 (count (mem/query store (scope))))
            "only the new (non-deleted) record is queryable")
      (t/is (= "new content" (:content (first (mem/query store (scope)))))
            "the new record's content is what's visible"))))
