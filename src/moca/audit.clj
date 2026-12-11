(ns moca.audit
  "Audit store (§EV-3, §OB-4, §OB-5 of docs/ARCHITECTURE.md).

   The audit store is deliberately separate from run state, standard traces, and
   logs. It holds the security- and confidentiality-relevant events an incident
   is reconstructed from (OB-4), with its own retention and access control.

   Write-ahead (EV-3): a record MUST be durable before the action it describes
   proceeds. `write-ahead!` therefore fsyncs before returning, and throws when
   the store fails. `guarded` is the ergonomic wrapper: it runs the action only
   after the write succeeded, and otherwise returns a failed-closed result
   instead of an exception. Either way the action does not proceed, and the
   audit failure is itself recorded so the gap in the log stays observable.

   Tamper evidence (OB-4): records are hash-chained. Each record carries the
   hash of its predecessor, so an in-place edit is detectable by `verify-chain`.
   Detecting truncation or removal of trailing records needs an anchor held
   outside the log; pass the expected head hash to `verify-chain` for that."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File FileOutputStream OutputStreamWriter PrintWriter)
           (java.nio.file Files)
           (java.nio.file.attribute PosixFilePermissions)
           (java.security MessageDigest)))

;; ---- Canonical serialization and hashing ----

(defn- canonical
  "Deterministically order a value for hashing. Maps become key-sorted pairs so
   equal values hash equal whatever their insertion order was."
  [v]
  (cond
    (map? v) (mapv (fn [[k x]] [(pr-str k) (canonical x)])
                   (sort-by (comp pr-str key) v))
    (set? v) (vec (sort (map pr-str v)))
    (sequential? v) (mapv canonical v)
    :else v))

(defn- sha256 [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes s "UTF-8"))]
    (str/join (map #(format "%02x" (bit-and 0xff %)) digest))))

(defn record-hash
  "Content hash of an audit record, excluding the hash itself. The hash covers
   the predecessor link, so re-ordering or editing any record breaks the chain."
  [record]
  (sha256 (pr-str (canonical (dissoc record :hash)))))

;; ---- Audit-critical event types (EV-3) ----

(def critical-event-types
  "Events that MUST be written synchronously and durably before the action they
   describe proceeds (§EV-3). Enumerated here so a caller cannot invent an
   un-audited critical path."
  #{:moca.event/APPROVAL_REQUIRED
    :moca.event/APPROVAL_RESOLVED
    :moca.event/TOOL_BLOCKED
    :moca.event/SIDE_EFFECT
    :moca.event/TAINT_TRANSITION
    :moca.event/SENSITIVITY_TRANSITION
    :moca.event/PACK_LOADED
    :moca.event/PACK_REVOKED
    :moca.event/AUDIT_WRITE_FAILED})

(defn audit-critical?
  "True if this event type must be audit-written ahead of its action (EV-3)."
  [event-type]
  (contains? critical-event-types event-type))

;; ---- Record construction ----

(defn record
  "Build an audit record carrying the OB-2 fields plus the OB-5 policy and pack
   version fields. `details` MUST already be redacted and sensitivity-filtered
   by the caller (§OB-3): the audit store does not redact."
  [& {:keys [event-type run-id trace-id principal tenant tool-name
             sanitized-params-ref duration-ms token-spend decision
             taint-status max-sensitivity policy-version pack-set-digests
             details]
      :or {pack-set-digests []}}]
  {:id (str (java.util.UUID/randomUUID))
   :event_type event-type
   :run_id run-id
   :trace_id trace-id
   :principal principal
   :tenant tenant
   :tool_name tool-name
   :sanitized_params_ref sanitized-params-ref
   :duration_ms duration-ms
   :token_spend token-spend
   :decision decision
   :taint_status taint-status
   :max_sensitivity max-sensitivity
   :policy_version policy-version
   :pack_set_digests (vec pack-set-digests)
   :details details})

;; ---- Store protocol ----

(defprotocol AuditStore
  "Append-only, access-controlled, tamper-evident record store (§OB-4).
   `append!` MUST make the record durable before returning: EV-3 relies on it."
  (append! [store record]
           "Append one record durably. Throws on failure.")
  (entries [store]
           "All records, oldest first.")
  (entries-for-run [store run-id]
                   "Records belonging to one run, oldest first."))

(defn- filter-by-run
  "Records belonging to one run, oldest first."
  [records run-id]
  (filterv #(= run-id (:run_id %)) records))

;; ---- In-memory store (tests, short-lived auditors) ----

(defn memory-store
  "In-memory AuditStore. Not durable: use for tests and for short-lived
   auditors, never as the production audit sink."
  []
  (let [records (atom [])]
    (reify AuditStore
      (append! [_ record]
        (swap! records conj record)
        record)
      (entries [_] @records)
      (entries-for-run [_ run-id] (filter-by-run @records run-id)))))

;; ---- Filesystem store ----

(defn- restrict-permissions!
  "Owner-only access (§OB-4). Silently skipped on filesystems without POSIX
   permissions rather than failing the audit write."
  [^File f]
  (try
    (Files/setPosixFilePermissions (.toPath f)
                                  (PosixFilePermissions/fromString "rw-------"))
    (catch Exception _ nil)))

(defn- append-line!
  "One record per line, fsynced before returning."
  [^File f line]
  (with-open [fos (FileOutputStream. f true)
              w (PrintWriter. (OutputStreamWriter. fos "UTF-8"))]
    (.println w line)
    (.flush w)
    (.sync (.getFD fos)))
  nil)

(defn- parse-line [line]
  (let [parsed (try
                 (edn/read-string line)
                 (catch Throwable _
                   ::corrupt))]
    (if (map? parsed)
      parsed
      ;; Keep the raw line so `verify-chain` can report the damage instead of
      ;; the whole log becoming unreadable. A line that parses to a non-map
      ;; (a bare symbol, a number, unbalanced EDN) is not a record either.
      {:corrupt true :raw line})))

(defn- read-records [^File f]
  (if (.exists f)
    (with-open [r (io/reader f)]
      (mapv parse-line (remove str/blank? (line-seq r))))
    []))

(defn fs-audit-store
  "Append-only file-backed AuditStore. Each record is one EDN line, fsynced
   before `append!` returns. Existing records are never rewritten."
  [path]
  (let [f (if (instance? File path) path (io/file path))]
    (when-let [parent (.getParentFile f)]
      (.mkdirs parent))
    (when-not (.exists f)
      (spit f "")
      (restrict-permissions! f))
    (reify AuditStore
      (append! [_ record]
        (append-line! f (pr-str record))
        record)
      (entries [_] (read-records f))
      (entries-for-run [_ run-id] (filter-by-run (read-records f) run-id)))))

;; ---- Auditor: write-ahead discipline ----

(defn make-auditor
  "Build an auditor around an AuditStore.

   :store        the AuditStore (required)
   :failure-sink atom holding audit-write failures; defaults to a fresh atom
   :clock        fn returning epoch millis; defaults to system time

   `audit-failures` reads the failure sink: a broken primary store must not
   make its own failures invisible."
  [& {:keys [store failure-sink clock]}]
  {:store store
   :failure-sink (or failure-sink (atom []))
   :clock (or clock #(System/currentTimeMillis))
   :head (atom nil)})

(defn audit-failures
  "Audit writes that failed, oldest first."
  [auditor]
  @(:failure-sink auditor))

(defn- head-hash
  "Hash of the newest record, cached so a write-ahead does not re-read the log."
  [auditor]
  (let [cached @(:head auditor)]
    (if (some? cached)
      cached
      (let [h (:hash (last (entries (:store auditor))))]
        (reset! (:head auditor) h)
        h))))

(defn- record-failure!
  "Record a failed audit write. Never throws: the failure path must not itself
   fail and mask the original error."
  [auditor record ^Throwable t]
  (try
    (swap! (:failure-sink auditor) conj
           {:timestamp ((:clock auditor))
            :event_type :moca.event/AUDIT_WRITE_FAILED
            :attempted_event_type (:event_type record)
            :run_id (:run_id record)
            :principal (:principal record)
            :error (.getMessage t)})
    (catch Throwable _ nil)))

(defn write-ahead!
  "Synchronously and durably record an audit event BEFORE the action it
   describes proceeds (§EV-3).

   Returns the persisted record. Throws ex-info `:moca.audit/AUDIT_WRITE_FAILED`
   when the store fails, after recording the failure itself."
  [auditor audit-record]
  (let [stamped (assoc audit-record
                       :timestamp (or (:timestamp audit-record)
                                      ((:clock auditor)))
                       :prev_hash (head-hash auditor))
        sealed (assoc stamped :hash (record-hash stamped))]
    (try
      (append! (:store auditor) sealed)
      (reset! (:head auditor) (:hash sealed))
      sealed
      (catch Throwable t
        (record-failure! auditor audit-record t)
        (throw (ex-info "Audit write failed - action blocked (§EV-3)"
                        {:type :moca.audit/AUDIT_WRITE_FAILED
                         :event-type (:event_type audit-record)}
                        t))))))

(defn guarded
  "Run `thunk` only after a successful write-ahead audit.

   Returns {:blocked? false, :audit <record>, :value <thunk result>} or
   {:blocked? true, :reason :audit-write-failed, :error <ex>}. Errors other
   than an audit failure propagate: a caller bug must not look like a block."
  [auditor audit-record thunk]
  (try
    (let [written (write-ahead! auditor audit-record)]
      {:blocked? false
       :audit written
       :value (thunk)})
    (catch clojure.lang.ExceptionInfo e
      (if (= :moca.audit/AUDIT_WRITE_FAILED (:type (ex-data e)))
        {:blocked? true :reason :audit-write-failed :error e}
        (throw e)))))

;; ---- Verification ----

(defn verify-chain
  "Verify the hash chain over `records` (oldest first).

   Detects in-place tampering, re-ordering, and unparseable lines. Pass the
   expected head hash as `expected-head` to also detect truncation or removal
   of trailing records: without an anchor outside the log, a shortened log is
   internally consistent.

   Returns {:ok? true} or {:ok? false, :broken_at <index>, :reason <kw>}."
  ([records] (verify-chain records nil))
  ([records expected-head]
   (loop [rs (seq records) prev nil idx 0]
     (if-not rs
       (if (and expected-head (not= expected-head prev))
         {:ok? false :broken_at idx :reason :truncated}
         {:ok? true})
       (let [r (first rs)]
         (cond
           (:corrupt r)
           {:ok? false :broken_at idx :reason :unparseable}

           (not= (:prev_hash r) prev)
           {:ok? false :broken_at idx :reason :prev-hash-mismatch}

           (not= (:hash r) (record-hash r))
           {:ok? false :broken_at idx :reason :hash-mismatch}

           :else
           (recur (next rs) (:hash r) (inc idx))))))))
