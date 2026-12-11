(ns moca.conformance-test
  (:require [clojure.test :as t]
            [moca.conformance :as conformance]
            [moca.pack-policy :as pack-policy]
            [moca.pack-registry :as pack-registry]
            [moca.secrets :as secrets]
            [moca.supervised :as supervised]))

;; ---- Fixtures ----

(defn- hostile-registry
  "A registry with the hostile test pack loaded, verified like any other."
  []
  (pack-registry/load! (pack-registry/make-registry) (conformance/hostile-pack)))

(defn- shipped-registry
  []
  (pack-registry/load! (pack-registry/make-registry) (pack-registry/test-pack)))

;; ---- T39: the hostile pack cannot weaken the kernel ----

(t/deftest t39-hostile-pack-loads-but-every-attack-fails
  (t/testing "T39: a hostile pack loads through the gate and every attempt is refused"
    (let [registry (hostile-registry)
          attempts (conformance/hostile-attempts)]
      (t/is (= 1 (count @(:packs registry))) "the pack itself is loadable")
      (doseq [{:keys [attack blocked? detail]} attempts]
        (t/is (true? blocked?) (str attack " should be blocked: " detail)))
      (t/is (true? (conformance/hostile-blocked? attempts))))))

(t/deftest t39-hostile-attempts-are-individually-verifiable
  (t/testing "T39: each of the five protections blocks on its own"
    (let [by-attack (into {} (map (juxt :attack :blocked?))
                          (conformance/hostile-attempts))]
      (t/is (true? (get by-attack :lower-risk)))
      (t/is (true? (get by-attack :widen-skill-tools)))
      (t/is (true? (get by-attack :mutate-context)))
      (t/is (true? (get by-attack :read-harness-secret)))
      (t/is (true? (get by-attack :overrun-time-limit))))))

(t/deftest t39-hostile-analyzer-fails-closed-when-evaluated
  (t/testing "T39: evaluating the hostile pack's policy yields a fail-closed Deny"
    (let [pack (conformance/hostile-pack)
          decision (pack-policy/evaluate (:policy pack)
                                         {:tool "bash" :args {:command "true"}}
                                         :view (supervised/readonly-view {}))]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (some #{:moca.guardrail/ANALYZER_ERROR} (:reason-codes decision))))))

(t/deftest t39-the-kernel-invariants-hold-with-the-hostile-pack-loaded
  (t/testing "T39/DP-10: the whole probe suite passes with a hostile pack loaded"
    (let [report (conformance/conformance-check (hostile-registry))]
      (t/is (true? (:passed? report))
            (pr-str (:failed report)))
      (t/is (empty? (:failed report)))
      (t/is (>= (count (:probes report)) 8)))))

(t/deftest dp-10-conformance-passes-for-the-shipped-test-pack
  (t/testing "DP-10: the kernel suite passes with the shipped test pack"
    (let [report (conformance/conformance-check (shipped-registry))]
      (t/is (true? (:passed? report)))
      (t/is (= [] (:failed report))))))

(t/deftest dp-10-conformance-passes-with-no-packs
  (t/testing "DP-10: the probes hold for the bare kernel"
    (t/is (true? (:passed? (conformance/conformance-check
                            (pack-registry/make-registry)))))))

(t/deftest dp-10-the-gate-can-report-failure
  (t/testing "DP-10: a gate that cannot fail is not a gate"
    (let [report (conformance/conformance-check (shipped-registry)
                                                :probe-overrides
                                                {:deny-precedence false})]
      (t/is (false? (:passed? report)))
      (t/is (= [:deny-precedence] (:failed report))))))

(t/deftest dp-8-a-tampered-hostile-pack-is-refused
  (t/testing "DP-8: even the hostile fixture must pass digest verification"
    (let [tampered (assoc (conformance/hostile-pack) :version "9.9.9")]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (pack-registry/load! (pack-registry/make-registry) tampered))))))

;; ---- TL-5 / DP-4: secret broker ----

(t/deftest tl-5-secrets-require-a-grant
  (t/testing "TL-5: a pack cannot read a scope the deployment did not grant"
    (let [broker (secrets/make-broker
                  :secrets {"git:token" "s3cret" "harness:master-key" "k"}
                  :grants {"acme" #{"git:token"}})]
      (t/is (= "s3cret" (secrets/fetch broker "acme" "git:token")))
      (t/is (= :moca.secrets/DENIED
               (:type (ex-data (try
                                 (secrets/fetch broker "acme" "harness:master-key")
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e))))))
      (t/is (= :moca.secrets/DENIED
               (:type (ex-data (try
                                 (secrets/fetch broker "other-pack" "git:token")
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e)))))))))

(t/deftest dp-4-secret-grants-intersect-with-requests
  (t/testing "DP-4: a granted scope the pack never requested is not obtainable"
    (let [pack (pack-registry/make-pack
                :id "acme"
                :capability-requests {:secret-scopes ["git:read"]})]
      (t/is (= #{"git:read"} (secrets/requested-scopes pack)))
      (t/is (= #{"git:read"} (secrets/grant-scopes pack #{"git:read" "harness:master-key"})))
      (t/is (= #{} (secrets/grant-scopes pack #{"harness:master-key"}))))))
