(ns sake.pack-governance-test
  (:require [clojure.test :as t]
            [sake.audit :as audit]
            [sake.checkpoint :as checkpoint]
            [sake.pack-registry :as pr]))

;; ---- Fixtures ----

(defn- pack
  "Build a manifest. `:kernel-api` is only passed through when given, so the
   builder's compatible default is not overridden by an explicit nil."
  [& {:keys [id version kernel-api tools capability-requests extensions]
      :or {id "acme" version "1.0.0" extensions #{:tools} tools []
           capability-requests []}}]
  (apply pr/make-pack
         (concat [:id id
                  :version version
                  :extensions extensions
                  :tools tools
                  :capability-requests capability-requests]
                 (when kernel-api [:kernel_api kernel-api]))))

(defn- reseal
  "Recompute the digest after deliberately editing a manifest."
  [manifest]
  (assoc manifest :digest (pr/digest-string manifest)))

(defn- try-load
  "Load a pack, returning the thrown ex-info instead of nil on refusal."
  [registry pack opts]
  (try
    (apply pr/load! registry pack (mapcat identity opts))
    nil
    (catch clojure.lang.ExceptionInfo e e)))

(defn- broken-auditor []
  (audit/make-auditor
   :store (reify audit/AuditStore
            (append! [_ _] (throw (java.io.IOException. "disk full")))
            (entries [_] [])
            (entries-for-run [_ _] []))))

;; ---- DP-8: manifest integrity ----

(t/deftest dp-8-verifies-the-manifest-digest
  (t/testing "DP-8: a manifest whose content does not match its digest is refused"
    (let [registry (pr/make-registry)
          tampered (assoc (pack) :version "1.0.1")
          error (try-load registry tampered {})]
      (t/is (= :digest-mismatch (:type (ex-data error))))
      (t/is (empty? @(:packs registry)) "nothing was loaded"))))

(t/deftest dp-8-refuses-a-manifest-without-a-digest
  (t/testing "DP-8: an unsigned, undeclared manifest cannot be verified"
    (let [registry (pr/make-registry)
          error (try-load registry (dissoc (pack) :digest) {})]
      (t/is (= :missing-digest (:type (ex-data error)))))))

(t/deftest dp-8-accepts-a-manifest-that-verifies
  (t/testing "DP-8: a digest that matches its content loads"
    (let [registry (pr/make-registry)]
      (pr/load! registry (pack))
      (t/is (= 1 (count @(:packs registry)))))))

(t/deftest dp-8-verifies-an-internal-signature
  (t/testing "DP-8/G7: internal signing is verified when a key is configured"
    (let [signed (pr/sign-manifest (pack) "internal-key")]
      (t/is (nil? (try-load (pr/make-registry) signed {:secret "internal-key"})))
      (t/is (= :signature-mismatch
               (:type (ex-data (try-load (pr/make-registry) signed {:secret "other-key"})))))))
  (t/testing "A tampered signed manifest fails on the digest, not silently passing"
    (let [signed (pr/sign-manifest (pack) "internal-key")
          tampered (assoc signed :version "9.9.9")]
      (t/is (= :digest-mismatch
               (:type (ex-data (try-load (pr/make-registry) tampered {:secret "internal-key"}))))))))

;; ---- DP-8: kernel API compatibility ----

(t/deftest dp-8-accepts-a-compatible-kernel-api-range
  (t/testing "DP-8: a range covering the kernel version loads"
    (doseq [range-expr [">=5.0 <6" ">=5.0" "<6" "=5.0" ">=5.0 <6.0"]]
      (t/is (nil? (try-load (pr/make-registry) (pack :kernel-api range-expr) {}))
            range-expr))))

(t/deftest dp-8-refuses-an-incompatible-kernel-api-range
  (t/testing "T38: an incompatible kernel API range is refused at load"
    (doseq [range-expr [">=6.0 <7" "<5.0" ">=6"]]
      (let [error (try-load (pr/make-registry) (pack :kernel-api range-expr) {})]
        (t/is (= :kernel-api-incompatible (:type (ex-data error))) range-expr)))))

(t/deftest dp-8-fails-closed-on-an-unconfirmable-range
  (t/testing "DP-8: a missing or malformed range is not treated as compatible"
    (doseq [range-expr [nil "" "   " "any" ">= five" "~5.0"]]
      (let [manifest (reseal (assoc (pack) :kernel_api range-expr))
            error (try-load (pr/make-registry) manifest {})]
        (t/is (= :kernel-api-incompatible (:type (ex-data error)))
              (pr-str range-expr))))))

(t/deftest compare-versions-orders-numerically
  (t/testing "Versions compare component-wise, not by length"
    (t/is (neg? (pr/compare-versions "5.0" "6")))
    (t/is (pos? (pr/compare-versions "6" "5.0")))
    (t/is (zero? (pr/compare-versions "5.0" "5.0.0")))
    (t/is (pos? (pr/compare-versions "1.10.0" "1.9.0")))
    (t/is (neg? (pr/compare-versions "1.9.0" "1.10.0")))
    (t/is (thrown? clojure.lang.ExceptionInfo (pr/compare-versions "v1" "1.0.0")))))

;; ---- DP-8: version pinning ----

(t/deftest dp-8-refuses-a-version-regression
  (t/testing "DP-8: a loaded pack cannot be replaced by an older version"
    (let [registry (pr/make-registry)]
      (pr/load! registry (pack :version "1.2.0"))
      (let [error (try-load registry (pack :version "1.1.0") {})]
        (t/is (= :version-regression (:type (ex-data error))))))))

(t/deftest dp-8-accepts-a-version-upgrade
  (t/testing "DP-8: a newer version of the same pack may load"
    (let [registry (pr/make-registry)]
      (pr/load! registry (pack :version "1.2.0"
                               :tools [{:name "a" :risk :sake.tool/READ_ONLY}]))
      (pr/load! registry (pack :version "1.3.0"
                               :tools [{:name "b" :risk :sake.tool/READ_ONLY}]))
      (t/is (= 2 (count @(:packs registry)))))))

(t/deftest dp-4-refuses-a-tool-name-collision
  (t/testing "DP-4: two packs registering the same tool name are refused"
    (let [registry (pr/make-registry)]
      (pr/load! registry (pack :id "a" :tools [{:name "read" :risk :sake.tool/READ_ONLY}]))
      (let [error (try-load registry
                            (pack :id "a" :version "1.1.0"
                                  :tools [{:name "read" :risk :sake.tool/READ_ONLY}])
                            {})]
        (t/is (some? error))
        (t/is (contains? (ex-data error) :collision))))))

(t/deftest dp-8-pins-the-pack-set-for-the-run
  (t/testing "DP-8: a frozen registry refuses further loads"
    (let [registry (pr/freeze! (pr/load! (pr/make-registry) (pack)))]
      (t/is (true? (pr/frozen? registry)))
      (t/is (= :pack-set-frozen
               (:type (ex-data (try-load registry (pack :id "other") {}))))))))

;; ---- TL-4: registration is audited ----

(t/deftest tl-4-every-load-is-audited
  (t/testing "TL-4/OB-5: a load records id, version, digest, and kernel API"
    (let [store (audit/memory-store)
          auditor (audit/make-auditor :store store)
          manifest (pack :id "acme" :version "1.0.0")]
      (pr/load! (pr/make-registry) manifest {:auditor auditor :principal "alice"})
      (let [record (first (audit/entries store))]
        (t/is (= :sake.event/PACK_LOADED (:event_type record)))
        (t/is (= "alice" (:principal record)))
        (t/is (= "acme" (get-in record [:details :pack-id])))
        (t/is (= "1.0.0" (get-in record [:details :version])))
        (t/is (= (:digest manifest) (get-in record [:details :digest])))
        (t/is (= ">=5.0 <6" (get-in record [:details :kernel-api])))))))

(t/deftest tl-4-load-fails-closed-when-it-cannot-be-audited
  (t/testing "TL-4/EV-3: an unauditable registration is refused"
    (let [registry (pr/make-registry)
          error (try-load registry (pack) {:auditor (broken-auditor)})]
      (t/is (= :audit-write-failed (:type (ex-data error))))
      (t/is (empty? @(:packs registry))))))

;; ---- DP-8: pack-set digest and policy version ----

(t/deftest dp-8-pack-set-digest-is-deterministic
  (t/testing "DP-8: the pack-set digest is order-independent and stable"
    (let [a (pack :id "a")
          b (pack :id "b" :version "2.0.0")]
      (t/is (= (pr/pack-set-digest [a b]) (pr/pack-set-digest [b a])))
      (t/is (= (pr/pack-set-digest [a b]) (pr/pack-set-digest [a b])))
      (t/is (not= (pr/pack-set-digest [a]) (pr/pack-set-digest [a b])))
      (t/is (not= (pr/pack-set-digest [a])
                  (pr/pack-set-digest [(pack :id "a" :version "1.0.1")]))))))

(t/deftest dp-8-policy-version-folds-the-pack-set
  (t/testing "DP-8: policy version covers the kernel version and the pack set"
    (let [a (pack :id "a")
          b (pack :id "b")]
      (t/is (= (pr/policy-version "pv-1" [a])
               (pr/policy-version "pv-1" [a])))
      (t/is (not= (pr/policy-version "pv-1" [a])
                  (pr/policy-version "pv-2" [a])))
      (t/is (not= (pr/policy-version "pv-1" [a])
                  (pr/policy-version "pv-1" [a b]))))))

;; ---- DP-4: capability grants ----

(t/deftest dp-4-grants-intersect-with-requests
  (t/testing "DP-4: a pack gets only what it asked for and the deployment granted"
    (let [p (pack :capability-requests {:egress ["git.example.com"]
                                        :secret-scopes ["git:read"]})]
      (t/is (= #{"git.example.com" "git:read"} (pr/requested-capabilities p)))
      (t/is (= #{"git:read"}
               (pr/grant p #{"git:read" "git:write"}))
            "a granted capability the pack never requested is not obtainable")
      (t/is (= #{} (pr/grant p #{"something:else"})))
      (t/is (= #{} (pr/grant p #{}))))))

(t/deftest dp-4-grants-handle-the-flat-form
  (t/testing "DP-4: a flat capability collection is accepted"
    (let [p (pack :capability-requests ["net:egress"])]
      (t/is (= #{"net:egress"} (pr/requested-capabilities p)))
      (t/is (= #{"net:egress"} (pr/grant p #{"net:egress"}))))))

;; ---- T38: pack version change between mint and resume ----

(t/deftest t38-a-pack-set-change-invalidates-a-pending-approval
  (t/testing "T38: a checkpoint minted under one pack set cannot resume under another"
    (let [pack-a (pack :id "a")
          pack-b (pack :id "b")
          digest-before (pr/pack-set-digest [pack-a])
          digest-after (pr/pack-set-digest [pack-a pack-b])
          store (checkpoint/memory-store)
          nonces (checkpoint/memory-nonce-store)
          call {:tool "send-email" :args {:to "ops@corp.com"} :target "ops@corp.com"
                :risk :sake.tool/EXTERNAL_EFFECT :side-effecting? true}
          mint (fn [pack-set-digest]
                 (checkpoint/mint :secret "s" :store store :clock (constantly 0)
                                  :run-id "run-1" :principal "alice" :tenant "t1"
                                  :pending-call call :context-hash "ctx"
                                  :policy-version (pr/policy-version "pv-1" [pack-a])
                                  :pack-set-digest pack-set-digest))
          resume (fn [ck pack-set-digest]
                   (checkpoint/resume :ck ck :secret "s" :store store
                                      :nonce-store nonces :principal "alice"
                                      :clock (constantly 1000)
                                      :pack-set-digest pack-set-digest
                                      :reauthorize (constantly {:effect :sake.decision/ASK})))]

      (t/is (not= digest-before digest-after))

      (let [unchanged (resume (mint digest-before) digest-before)]
        (t/is (= :sake.checkpoint/CONSUMED (:outcome unchanged))
              "the same pack set resumes normally"))

      (let [changed (resume (mint digest-before) digest-after)]
        (t/is (= :sake.checkpoint/NEW_ASK (:outcome changed)))
        (t/is (= :material-change (:reason changed)))))))
