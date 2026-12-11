(ns moca.audit-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [moca.audit :as audit]))

;; ---- Fixtures ----

(defn- tmp-file
  "A unique audit log path under the system temp dir."
  [name]
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     "moca-audit-test"
                     (str (java.util.UUID/randomUUID)))]
    (.mkdirs dir)
    (io/file dir name)))

(defn- rec
  ([event-type] (rec event-type "run-1"))
  ([event-type run-id]
   (audit/record :event-type event-type
                 :run-id run-id
                 :principal "p1"
                 :tenant "t1"
                 :policy-version "pv-1")))

(defn- broken-store
  "An AuditStore whose writes always fail, standing in for a full disk."
  []
  (reify audit/AuditStore
    (append! [_ _] (throw (java.io.IOException. "disk full")))
    (entries [_] [])
    (entries-for-run [_ _] [])))

;; ---- EV-3: write-ahead ordering ----

(t/deftest ev-3-record-is-durable-before-the-action
  (t/testing "EV-3: the audit record is already durable when the action runs"
    (let [store   (audit/memory-store)
          auditor (audit/make-auditor :store store)
          visible (atom nil)
          {:keys [blocked? value]}
          (audit/guarded auditor
                         (rec :moca.event/SIDE_EFFECT)
                         (fn []
                           (reset! visible (audit/entries store))
                           :executed))]
      (t/is (false? blocked?))
      (t/is (= :executed value))
      (t/is (= 1 (count @visible)))
      (t/is (= :moca.event/SIDE_EFFECT (:event_type (first @visible)))))))

;; ---- T13: audit failure blocks the action ----

(t/deftest t13-audit-write-failure-blocks-the-action
  (t/testing "T13: a failed audit write blocks the side-effecting action"
    (let [auditor  (audit/make-auditor :store (broken-store))
          executed (atom false)
          result   (audit/guarded auditor
                                   (rec :moca.event/SIDE_EFFECT)
                                   (fn [] (reset! executed true) :sent))]
      (t/is (true? (:blocked? result)))
      (t/is (= :audit-write-failed (:reason result)))
      (t/is (false? @executed) "the action must not run"))))

(t/deftest t13-audit-write-failure-is-recorded
  (t/testing "T13: the audit failure itself is recorded so the gap is observable"
    (let [auditor (audit/make-auditor :store (broken-store))]
      (audit/guarded auditor (rec :moca.event/SIDE_EFFECT "run-9") (fn [] :sent))
      (let [failures (audit/audit-failures auditor)]
        (t/is (= 1 (count failures)))
        (t/is (= :moca.event/SIDE_EFFECT (:attempted_event_type (first failures))))
        (t/is (= "run-9" (:run_id (first failures))))
        (t/is (str/includes? (:error (first failures)) "disk full"))))))

(t/deftest t13-write-ahead-throws-on-store-failure
  (t/testing "EV-3: write-ahead! throws rather than returning quietly"
    (let [auditor (audit/make-auditor :store (broken-store))
          caught  (try
                    (audit/write-ahead! auditor (rec :moca.event/SIDE_EFFECT))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? caught))
      (t/is (= :moca.audit/AUDIT_WRITE_FAILED (:type (ex-data caught)))))))

(t/deftest guarded-does-not-swallow-caller-errors
  (t/testing "A non-audit error propagates instead of looking like a block"
    (let [auditor (audit/make-auditor :store (audit/memory-store))]
      (t/is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"tool bug"
             (audit/guarded auditor (rec :moca.event/SIDE_EFFECT)
                            (fn [] (throw (ex-info "tool bug" {})))))))))

;; ---- OB-2 / OB-5: record content ----

(t/deftest ob-2-records-carry-the-required-fields
  (t/testing "OB-2: records carry the required audit fields"
    (let [r (audit/record :event-type :moca.event/APPROVAL_REQUIRED
                          :run-id "run-1"
                          :trace-id "trace-1"
                          :principal "p1"
                          :tenant "t1"
                          :tool-name "send-email"
                          :sanitized-params-ref "params-hash"
                          :duration-ms 12
                          :token-spend 7
                          :decision :moca.decision/ASK
                          :taint-status :tainted
                          :max-sensitivity :moca.sensitivity/INTERNAL
                          :policy-version "pv-1"
                          :pack-set-digests ["d1"])]
      (doseq [k [:event_type :run_id :trace_id :principal :tenant :tool_name
                 :sanitized_params_ref :duration_ms :token_spend :decision
                 :taint_status :max_sensitivity :policy_version
                 :pack_set_digests]]
        (t/is (contains? r k) (str "missing " k))))))

(t/deftest ob-5-policy-and-pack-versions-are-recorded
  (t/testing "OB-5: policy version and pack digests are recorded for reconstruction"
    (let [path    (tmp-file "audit.log")
          auditor (audit/make-auditor :store (audit/fs-audit-store path))]
      (audit/write-ahead! auditor
                          (audit/record :event-type :moca.event/PACK_LOADED
                                        :run-id "run-1"
                                        :policy-version "pv-42"
                                        :pack-set-digests ["sha256:aaa" "sha256:bbb"]))
      (let [r (first (audit/entries (:store auditor)))]
        (t/is (= "pv-42" (:policy_version r)))
        (t/is (= ["sha256:aaa" "sha256:bbb"] (:pack_set_digests r)))))))

(t/deftest ev-3-critical-event-types-are-enumerated
  (t/testing "EV-3: the audit-critical event types are exported"
    (t/is (set? audit/critical-event-types))
    (t/is (audit/audit-critical? :moca.event/APPROVAL_RESOLVED))
    (t/is (audit/audit-critical? :moca.event/SIDE_EFFECT))
    (t/is (not (audit/audit-critical? :moca.event/LLM_REQUEST)))))

;; ---- OB-4: store behaviour and tamper evidence ----

(t/deftest ob-4-fs-store-appends-and-scopes-by-run
  (t/testing "OB-4: the FS store is append-only and scopes records by run"
    (let [path    (tmp-file "audit.log")
          store   (audit/fs-audit-store path)
          auditor (audit/make-auditor :store store)]
      (audit/write-ahead! auditor (rec :moca.event/TOOL_BLOCKED "run-1"))
      (audit/write-ahead! auditor (rec :moca.event/TOOL_BLOCKED "run-2"))
      (t/is (= 2 (count (audit/entries store))))
      (t/is (= 1 (count (audit/entries-for-run store "run-1"))))
      (t/is (= "run-2" (:run_id (second (audit/entries store))))
            "the second append must not clobber the first"))))

(t/deftest ob-4-hash-chain-verifies-and-detects-tampering
  (t/testing "OB-4: an in-place edit breaks the hash chain"
    (let [path    (tmp-file "audit.log")
          store   (audit/fs-audit-store path)
          auditor (audit/make-auditor :store store)]
      (audit/write-ahead! auditor (rec :moca.event/APPROVAL_REQUIRED))
      (audit/write-ahead! auditor (rec :moca.event/APPROVAL_RESOLVED))
      (audit/write-ahead! auditor (rec :moca.event/SIDE_EFFECT))
      (t/is (:ok? (audit/verify-chain (audit/entries store))))

      (let [records  (audit/entries store)
            tampered (update-in records [1 :decision]
                                (constantly :moca.decision/ALLOW))]
        (spit path (str (str/join "\n" (map pr-str tampered)) "\n"))
        (let [result (audit/verify-chain (audit/entries store))]
          (t/is (false? (:ok? result)))
          (t/is (= 1 (:broken_at result)))
          (t/is (= :hash-mismatch (:reason result))))))))

(t/deftest ob-4-truncation-detected-with-an-external-anchor
  (t/testing "OB-4: truncation is detectable when the head hash is anchored"
    (let [path    (tmp-file "audit.log")
          store   (audit/fs-audit-store path)
          auditor (audit/make-auditor :store store)]
      (audit/write-ahead! auditor (rec :moca.event/APPROVAL_REQUIRED))
      (audit/write-ahead! auditor (rec :moca.event/APPROVAL_RESOLVED))
      (audit/write-ahead! auditor (rec :moca.event/SIDE_EFFECT))
      (let [head    (:hash (last (audit/entries store)))
            records (audit/entries store)]
        (spit path (str (str/join "\n" (map pr-str (butlast records))) "\n"))
        (t/is (:ok? (audit/verify-chain (audit/entries store)))
              "a shortened log is internally consistent")
        (let [result (audit/verify-chain (audit/entries store) head)]
          (t/is (false? (:ok? result)))
          (t/is (= :truncated (:reason result))))))))

(t/deftest ob-4-unparseable-line-is-reported-not-hidden
  (t/testing "OB-4: a corrupted line is reported rather than making the log unreadable"
    (doseq [garbage ["this-is-not-edn" "{:broken"]]
      (let [path    (tmp-file "audit.log")
            store   (audit/fs-audit-store path)
            auditor (audit/make-auditor :store store)]
        (audit/write-ahead! auditor (rec :moca.event/TOOL_BLOCKED))
        (spit path (str garbage "\n") :append true)
        (let [result (audit/verify-chain (audit/entries store))]
          (t/is (false? (:ok? result)) (str "garbage: " garbage))
          (t/is (= :unparseable (:reason result)) (str "garbage: " garbage)))))))

(t/deftest ob-4-fs-store-restricts-permissions
  (t/testing "OB-4: the audit log is owner-only where POSIX permissions exist"
    (let [path  (tmp-file "audit.log")
          _     (audit/fs-audit-store path)
          perms (try
                  ;; varargs: pass an empty LinkOption array explicitly
                  (java.nio.file.Files/getPosixFilePermissions
                   (.toPath path)
                   (make-array java.nio.file.LinkOption 0))
                  (catch Exception _ nil))]
      (when perms
        (t/is (= #{"OWNER_READ" "OWNER_WRITE"}
                 (set (map str perms))))))))
