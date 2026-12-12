(ns sake.checkpoint-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.checkpoint :as ck]
            [sake.config :as cfg])
  (:import (java.util.concurrent CountDownLatch)))

;; ---- Fixtures ----

(def ^:private secret "test-server-side-hmac-key")
(def ^:private t0 1700000000000)

(defn- concurrent-calls
  "Call `f` `n` times, releasing every thread at the same moment, and return the
   results in call order.

   Daemon threads, not `future`: `future`'s pool threads are non-daemon with a
   60 s idle keep-alive, so this one test kept the JVM alive for a minute after
   the assertions had passed — the same linger #67 fixed in `sake.sandbox`. The
   latch is what makes the calls actually contend; a plain thread start would
   often finish one before the next began, and CK-2's single-use nonce would
   look race-free without being exercised."
  [n f]
  (let [release (CountDownLatch. 1)
        results (mapv (fn [_]
                        (let [out (promise)]
                          (.start
                           (doto (Thread. ^Runnable (fn []
                                                      (.await release)
                                                      (deliver out
                                                               (try (f)
                                                                    (catch Throwable e e))))
                                          "sake-checkpoint-test-racer")
                             (.setDaemon true)))
                          out))
                      (range n))]
    (.countDown release)
    (mapv (fn [out]
            (let [v @out]
              (if (instance? Throwable v) (throw v) v)))
          results)))

(defn- tmp-dir []
  (let [d (io/file (System/getProperty "java.io.tmpdir")
                   "sake-checkpoint-test"
                   (str (java.util.UUID/randomUUID)))]
    (.mkdirs d)
    d))

(defn- stores []
  {:store (ck/memory-store)
   :nonces (ck/memory-nonce-store)})

(def ^:private base-call
  {:tool "send-email"
   :args {:to "ops@corp.com" :body "summary of the fetched doc"}
   :target "ops@corp.com"
   :risk :sake.tool/EXTERNAL_EFFECT
   :side-effecting? true})

(defn- mint-ck
  [{:keys [store]} & {:keys [principal call context-hash policy-version
                             pack-set-digest data-scope ttl-ms now]
                      :or {principal "alice"
                           call base-call
                           context-hash "ctx-1"
                           policy-version "pv-1"
                           pack-set-digest "pack-1"
                           data-scope ["item-1"]
                           now t0}}]
  (ck/mint :secret secret
           :store store
           :clock (constantly now)
           :run-id "run-1"
           :principal principal
           :tenant "t1"
           :pending-call call
           :context-hash context-hash
           :policy-version policy-version
           :pack-set-digest pack-set-digest
           :data-scope data-scope
           :ttl-ms ttl-ms))

(defn- resume-ck
  [checkpoint & {:keys [store nonces principal clock decision reauthorize call
                        context-hash policy-version pack-set-digest data-scope
                        skew-ms]}]
  ;; Built as a map so an unspecified `:skew-ms` stays absent: an explicit nil
  ;; would override the configured tolerance instead of defaulting to it.
  (ck/resume
   (cond-> {:ck checkpoint
            :secret secret
            :store store
            :nonce-store nonces
            :principal (or principal "alice")
            :clock (or clock (constantly t0))
            :decision (or decision :approve)
            :reauthorize reauthorize
            :pending-call call
            :context-hash context-hash
            :policy-version policy-version
            :pack-set-digest pack-set-digest
            :data-scope data-scope}
     (some? skew-ms) (assoc :skew-ms skew-ms))))

;; ---- CK-1: what a checkpoint binds ----

(t/deftest ck-1-checkpoint-binds-every-required-field
  (t/testing "CK-1: a checkpoint binds principal, call, target, scope, hashes, versions, expiry, nonce"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store})]
      (doseq [k [:id :run-id :principal :tenant :pending-call-hash :target
                 :data-scope :context-hash :policy-version :pack-set-digest
                 :created-at :expires-at :nonce :status :signature]]
        (t/is (some? (get checkpoint k)) (str "missing bound field " k)))
      (t/is (= :sake.checkpoint/PENDING (:status checkpoint)))
      (t/is (= "alice" (:principal checkpoint)))
      (t/is (= "ops@corp.com" (:target checkpoint)))
      (t/is (= "pv-1" (:policy-version checkpoint)))
      (t/is (= "pack-1" (:pack-set-digest checkpoint))))))

(t/deftest ck-1-expiry-is-absolute-and-minted-from-the-clock
  (t/testing "CK-8 shape: expires-at is an absolute timestamp, not a relative TTL"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store} :ttl-ms 1000)]
      (t/is (= t0 (:created-at checkpoint)))
      (t/is (= (+ t0 1000) (:expires-at checkpoint))))))

(t/deftest ck-1-checkpoint-survives-a-process-restart
  (t/testing "CL-8: a persisted checkpoint is reloadable by id in a new store instance"
    (let [dir (tmp-dir)
          checkpoint (mint-ck {:store (ck/fs-store dir)})
          reloaded (ck/fetch (ck/fs-store dir) (:id checkpoint))]
      (t/is (= checkpoint reloaded)))))

(t/deftest ck-1-pending-call-hash-tracks-body-and-recipient
  (t/testing "CK-1: the call hash covers arguments and target"
    (let [altered-body (assoc-in base-call [:args :body] "a different summary")
          altered-to (assoc-in base-call [:args :to] "attacker@evil.com")]
      (t/is (not= (ck/call-hash base-call) (ck/call-hash altered-body)))
      (t/is (not= (ck/call-hash base-call) (ck/call-hash altered-to)))
      (t/is (= (ck/call-hash base-call) (ck/call-hash base-call))))))

;; ---- CK-2: integrity and single use ----

(t/deftest ck-2-tampered-field-is-rejected
  (t/testing "CK-2/T4: editing a bound field breaks the signature"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          tampered (assoc checkpoint :target "attacker@evil.com")]
      (t/is (= :rejected (:status (ck/verify tampered :secret secret))))
      (t/is (= :tampered (:reason (ck/verify tampered :secret secret))))
      (let [result (resume-ck tampered :store store :nonces nonces)]
        (t/is (= :sake.checkpoint/REJECTED (:outcome result)))
        (t/is (= :tampered (:reason result)))))))

(t/deftest ck-2-wrong-signing-secret-is-rejected
  (t/testing "CK-2: a checkpoint signed by another key does not verify"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store})]
      (t/is (false? (ck/verify-signature "some-other-key" checkpoint)))
      (t/is (= :tampered (:reason (ck/verify checkpoint :secret "some-other-key")))))))

(t/deftest ck-2-nonce-is-single-use
  (t/testing "CK-2: a nonce can be spent exactly once"
    (let [nonces (ck/memory-nonce-store)]
      (t/is (true? (ck/burn! nonces "nonce-1")))
      (t/is (false? (ck/burn! nonces "nonce-1")))
      (t/is (true? (ck/spent? nonces "nonce-1"))))))

(t/deftest ck-2-concurrent-resume-has-exactly-one-winner
  (t/testing "CK-2: concurrent resumes of one checkpoint cannot both execute"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          results (concurrent-calls
                   8
                   #(resume-ck checkpoint :store store :nonces nonces))
          outcomes (map :outcome results)]
      (t/is (= 1 (count (filter #{:sake.checkpoint/CONSUMED} outcomes))))
      (t/is (= 7 (count (filter #{:sake.checkpoint/REJECTED} outcomes)))))))

(t/deftest ck-2-forged-copy-cannot-mutate-the-stored-checkpoint
  (t/testing "CK-2: a forged copy must not be able to revoke a valid approval"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          forged (assoc checkpoint :principal "mallory")]
      (resume-ck forged :store store :nonces nonces)
      (t/is (= :sake.checkpoint/PENDING (:status (ck/fetch store (:id checkpoint))))))))

;; ---- T3 / CK-3: material change invalidates the approval ----

(t/deftest t3-altered-body-invalidates-the-approval
  (t/testing "T3: approving a send, then changing the body, yields a new Ask"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          altered (assoc-in base-call [:args :body] "something else entirely")
          result (resume-ck checkpoint :store store :nonces nonces :call altered)]
      (t/is (= :sake.checkpoint/NEW_ASK (:outcome result)))
      (t/is (= :material-change (:reason result)))
      (t/is (= :sake.checkpoint/REVOKED (:status (ck/fetch store (:id checkpoint))))))))

(t/deftest t3-altered-recipient-invalidates-the-approval
  (t/testing "T3: changing the recipient after approval yields a new Ask"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          altered (assoc base-call :target "attacker@evil.com")
          result (resume-ck checkpoint :store store :nonces nonces :call altered)]
      (t/is (= :sake.checkpoint/NEW_ASK (:outcome result)))
      (t/is (= :sake.checkpoint/REVOKED (:status (ck/fetch store (:id checkpoint))))))))

(t/deftest ck-3-context-policy-and-packset-changes-invalidate
  (t/testing "CK-3/DP-8: context hash, policy version, and pack set are bound"
    (doseq [[label opts] [["context" {:context-hash "ctx-2"}]
                          ["policy" {:policy-version "pv-2"}]
                          ["pack set" {:pack-set-digest "pack-2"}]
                          ["data scope" {:data-scope ["item-1" "item-2"]}]]]
      (let [{:keys [store nonces]} (stores)
            checkpoint (mint-ck {:store store})
            result (resume-ck checkpoint :store store :nonces nonces)]
        (t/is (= :sake.checkpoint/CONSUMED (:outcome result))
              (str label " baseline should consume"))
        ;; Mint again and resume with the changed value.
        (let [second-ck (mint-ck {:store store})
              changed (resume-ck second-ck :store store :nonces nonces :call nil
                                  :context-hash (:context-hash opts)
                                  :policy-version (:policy-version opts)
                                  :pack-set-digest (:pack-set-digest opts)
                                  :data-scope (:data-scope opts))]
          (t/is (= :sake.checkpoint/NEW_ASK (:outcome changed))
                (str label " change must invalidate the approval")))))))

(t/deftest t3-unchanged-call-resumes-and-consumes
  (t/testing "T3: an unchanged call resumes, spending the approval exactly once"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          result (resume-ck checkpoint :store store :nonces nonces :call base-call)]
      (t/is (= :sake.checkpoint/CONSUMED (:outcome result)))
      (t/is (= :sake.checkpoint/CONSUMED (:status (ck/fetch store (:id checkpoint))))))))

;; ---- T4 / CK-4: replay, expiry, denial, revocation ----

(t/deftest t4-replay-of-a-consumed-checkpoint-is-rejected
  (t/testing "T4: replaying a consumed checkpoint is rejected"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})]
      (t/is (= :sake.checkpoint/CONSUMED
               (:outcome (resume-ck checkpoint :store store :nonces nonces))))
      (let [replay (resume-ck checkpoint :store store :nonces nonces)]
        (t/is (= :sake.checkpoint/REJECTED (:outcome replay)))
        (t/is (= :replay (:reason replay)))))))

(t/deftest ck-4-denied-checkpoint-is-never-executable
  (t/testing "CK-4: a denied checkpoint is never executable"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          denied (resume-ck checkpoint :store store :nonces nonces :decision :deny)]
      (t/is (= :sake.checkpoint/DENIED (:outcome denied)))
      (t/is (= :sake.checkpoint/DENIED (:status (ck/fetch store (:id checkpoint)))))
      (t/is (false? (ck/executable? (ck/fetch store (:id checkpoint)) t0)))
      (let [again (resume-ck checkpoint :store store :nonces nonces)]
        (t/is (= :sake.checkpoint/REJECTED (:outcome again)))
        (t/is (= :not-pending (:reason again)))))))

(t/deftest ck-4-expired-checkpoint-is-rejected
  (t/testing "CK-4: a checkpoint past expires-at is rejected and marked expired"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store} :ttl-ms 1000)
          late (+ t0 2000)
          result (resume-ck checkpoint :store store :nonces nonces
                           ;; Expiry, not tolerance: no skew allowance here.
                           :skew-ms 0
                           :clock (constantly late))]
      (t/is (= :sake.checkpoint/REJECTED (:outcome result)))
      (t/is (= :expired (:reason result)))
      (t/is (= :sake.checkpoint/EXPIRED (:status (ck/fetch store (:id checkpoint))))))))

(t/deftest ck-4-cancel-and-revoke-are-terminal
  (t/testing "CK-4: explicit cancellation and revocation make a checkpoint unusable"
    (let [{:keys [store nonces]} (stores)
          a (mint-ck {:store store})
          b (mint-ck {:store store})]
      (ck/cancel! store (:id a))
      (ck/revoke! store (:id b))
      (t/is (= :sake.checkpoint/DENIED (:status (ck/fetch store (:id a)))))
      (t/is (= :sake.checkpoint/REVOKED (:status (ck/fetch store (:id b)))))
      (doseq [checkpoint [a b]]
        (let [result (resume-ck checkpoint :store store :nonces nonces)]
          (t/is (= :sake.checkpoint/REJECTED (:outcome result)))
          (t/is (= :not-pending (:reason result))))))))

;; ---- T19 / CK-7, CK-8: trusted clock and absolute expiry ----

(t/deftest ck-7-skew-tolerance-is-the-configured-thirty-seconds
  ;; The one place the spec number appears; the T19 tests below derive from `cfg`.
  (t/is (= 30000 cfg/checkpoint-clock-skew-ms)))

(t/deftest ck-8-expiry-is-an-absolute-instant
  (t/testing "CK-8: expires-at is resolved at mint and read as-is at verify"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store} :ttl-ms 1000)]
      (t/is (= t0 (:created-at checkpoint)))
      (t/is (= (+ t0 1000) (:expires-at checkpoint))
            "expires-at is created-at plus the ttl, as an absolute epoch ms")
      (t/is (not (contains? checkpoint :ttl-ms))
            "no relative TTL is stored, so no replica can re-derive expiry")
      (t/is (= :ok (:status (ck/verify checkpoint :secret secret :skew-ms 0
                                       :clock (constantly (+ t0 1000)))))
            "alive at exactly expires-at")
      (t/is (= :expired (:reason (ck/verify checkpoint :secret secret :skew-ms 0
                                            :clock (constantly (+ t0 1001)))))
            "gone one millisecond later"))))

(t/deftest t19-a-lagging-verifier-clock-is-rejected
  (t/testing "T19/CK-7: a replica whose clock lags the mint beyond the skew cannot verify"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          behind (constantly (- t0 (inc cfg/checkpoint-clock-skew-ms)))
          result (resume-ck checkpoint :store store :nonces nonces :clock behind)]
      (t/is (= :sake.checkpoint/REJECTED (:outcome result)))
      (t/is (= :clock-skew (:reason result))
            "reported as clock skew, not expiry: the approval has not expired")
      (t/is (= :sake.checkpoint/PENDING (:status (ck/fetch store (:id checkpoint))))
            "a skewed verifier must not expire somebody else's valid approval"))))

(t/deftest t19-skew-at-the-tolerance-still-verifies
  (t/testing "T19/CK-7: at the tolerance the checkpoint verifies"
    (let [{:keys [store nonces]} (stores)
          at-tolerance (constantly (- t0 cfg/checkpoint-clock-skew-ms))
          result (resume-ck (mint-ck {:store store}) :store store :nonces nonces
                            :clock at-tolerance)]
      (t/is (= :sake.checkpoint/CONSUMED (:outcome result))))))

(t/deftest ck-7-a-supplied-instant-cannot-decide-expiry
  (t/testing "CK-7: :now is not an option of the verification path"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store} :ttl-ms 1000)
          later (+ t0 (* 10 cfg/checkpoint-ttl-ms))]
      (t/is (= :ok (:status (ck/verify checkpoint :secret secret :skew-ms 0
                                       :clock (constantly t0) :now later)))
            "a caller naming a future instant cannot expire it")
      (t/is (= :expired (:reason (ck/verify checkpoint :secret secret :skew-ms 0
                                            :clock (constantly later) :now t0)))
            "nor naming a past one keep it alive"))))

;; ---- CK-3 / ID-1: principal binding ----

(t/deftest id-1-another-principal-cannot-redeem-the-approval
  (t/testing "ID-1: only the checkpoint's principal may resume it"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          result (resume-ck checkpoint :store store :nonces nonces :principal "mallory")]
      (t/is (= :sake.checkpoint/REJECTED (:outcome result)))
      (t/is (= :unauthorized-principal (:reason result)))
      (t/is (= :sake.checkpoint/PENDING (:status (ck/fetch store (:id checkpoint))))
            "an unauthorized attempt must not disturb the checkpoint"))))

;; ---- CK-3: approval cannot override a Deny ----

(t/deftest ck-3-approval-cannot-override-a-deny
  (t/testing "§6.2: re-authorization returning Deny blocks the approved call"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          result (resume-ck checkpoint :store store :nonces nonces
                             :reauthorize (constantly {:effect :sake.decision/DENY}))]
      (t/is (= :sake.checkpoint/DENIED (:outcome result)))
      (t/is (= :deny-not-overridable (:reason result)))
      (t/is (= :sake.checkpoint/DENIED (:status (ck/fetch store (:id checkpoint))))))))

(t/deftest ck-3-approval-satisfies-a-re-ask
  (t/testing "§6.2: the recorded approval satisfies an Ask on resume"
    (let [{:keys [store nonces]} (stores)
          checkpoint (mint-ck {:store store})
          result (resume-ck checkpoint :store store :nonces nonces
                             :reauthorize (constantly {:effect :sake.decision/ASK}))]
      (t/is (= :sake.checkpoint/CONSUMED (:outcome result))))))

(t/deftest ck-2-resume-requires-a-nonce-store
  (t/testing "CK-2: resuming without a nonce store fails closed"
    (let [{:keys [store]} (stores)
          checkpoint (mint-ck {:store store})]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (ck/resume :ck checkpoint :secret secret :store store))))))

;; ---- Filesystem stores ----

(t/deftest ck-2-fs-nonce-store-is-single-use-across-instances
  (t/testing "CK-2: the FS nonce store relies on atomic file creation"
    (let [dir (tmp-dir)
          a (ck/fs-nonce-store dir)
          b (ck/fs-nonce-store dir)]
      (t/is (true? (ck/burn! a "nonce-1")))
      (t/is (false? (ck/burn! b "nonce-1")))
      (t/is (true? (ck/spent? a "nonce-1"))))))

(t/deftest ck-4-status-transitions-persist-in-the-fs-store
  (t/testing "CK-4/CL-8: status transitions survive on disk"
    (let [dir (tmp-dir)
          checkpoint (mint-ck {:store (ck/fs-store dir)})]
      (ck/revoke! (ck/fs-store dir) (:id checkpoint))
      (t/is (= :sake.checkpoint/REVOKED
               (:status (ck/fetch (ck/fs-store dir) (:id checkpoint))))))))
