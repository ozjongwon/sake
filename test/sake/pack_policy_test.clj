(ns sake.pack-policy-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.audit :as audit]
            [sake.pack-policy :as pp]
            [sake.sandbox :as sandbox]
            [sake.supervised :as supervised]))

;; ---- Fixtures ----

(def ^:private call
  {:id "c1"
   :tool "bash"
   :args {:command "rm -rf /tmp/target"}
   :target "/tmp"
   :risk :sake.tool/DESTRUCTIVE
   :side-effecting? true})

(def ^:private view (supervised/readonly-view {}))

(defn- effect [policy call]
  (:effect (pp/evaluate policy call :view view)))

;; ---- DP-7: sink rules ----

(t/deftest dp-7-a-matching-sink-rule-produces-ask
  (t/testing "T37: a pack sink rule match yields Ask with a rule-identifying code"
    (let [policy (pp/make-policy
                  :sink-rules [(pp/make-sink-rule :id :email-sink
                                                  :tool "send-email"
                                                  :args {:to #".*@corp\.com"})])
          email-call {:tool "send-email" :args {:to "ops@corp.com"} :target "ops@corp.com"}
          decision (pp/evaluate policy email-call :view view)]
      (t/is (= :sake.decision/ASK (:effect decision)))
      (t/is (some #{:sake.guardrail/PACK_SINK_RULE} (:reason-codes decision)))
      (t/is (some #{:sake.pack-rule/email-sink} (:reason-codes decision)))
      (t/is (true? (:prompt? decision))))))

(t/deftest dp-7-a-non-matching-sink-rule-contributes-nothing
  (t/testing "DP-7: a rule that does not match leaves Allow alone"
    (let [policy (pp/make-policy
                  :sink-rules [(pp/make-sink-rule :id :email-sink
                                                  :tool "send-email"
                                                  :args {:to #".*@corp\.com"})])
          other {:tool "read-file" :args {:path "/tmp/a"} :target "/tmp/a"}]
      (t/is (= :sake.decision/ALLOW (effect policy other))))))

(t/deftest dp-7-sink-rule-matches-on-exact-value-and-predicate
  (t/testing "DP-7: argument matchers support exact values and predicates"
    (let [policy (pp/make-policy
                  :sink-rules [(pp/make-sink-rule :id :prod-db
                                                  :tool "db-write"
                                                  :args {:env "production"
                                                         :rows (fn [n]
                                                                 (and (number? n) (> n 100)))})])]
      (t/is (= :sake.decision/ASK
               (effect policy {:tool "db-write" :args {:env "production" :rows 500}})))
      (t/is (= :sake.decision/ALLOW
               (effect policy {:tool "db-write" :args {:env "production" :rows 5}})))
      (t/is (= :sake.decision/ALLOW
               (effect policy {:tool "db-write" :args {:env "staging" :rows 500}}))))))

;; ---- DP-7: deny rules and precedence ----

(t/deftest dp-7-a-deny-rule-adds-deny
  (t/testing "DP-7: a pack Deny rule denies"
    (let [policy (pp/make-policy
                  :deny-rules [(pp/make-deny-rule :id :no-prod :tool "bash"
                                                  :args {:command #".*prod.*"})])]
      (t/is (= :sake.decision/DENY
               (effect policy {:tool "bash" :args {:command "deploy prod"}}))))))

(t/deftest dp-7-deny-wins-over-a-matching-sink-rule
  (t/testing "DP-2: most restrictive wins, so Deny beats Ask in the same policy"
    (let [policy (pp/make-policy
                  :sink-rules [(pp/make-sink-rule :id :sink :tool "bash")]
                  :deny-rules [(pp/make-deny-rule :id :deny :tool "bash")])]
      (t/is (= :sake.decision/DENY (effect policy call))))))

(t/deftest dp-7-pattern-rule-is-ask-only
  (t/testing "T37: a destructive-command pattern adds an Ask prompt"
    (let [policy (pp/make-policy
                  :pattern-rules [(pp/make-pattern-rule :id :rm-rf
                                                        :tool "bash"
                                                        :pattern #"(?i)\brm\s+-rf\b")])
          decision (pp/evaluate policy call :view view)]
      (t/is (= :sake.decision/ASK (:effect decision)))
      (t/is (some #{:sake.guardrail/DESTRUCTIVE_PATTERN} (:reason-codes decision))))))

;; ---- DP-7: analyzers ----

(t/deftest dp-7-analyzer-can-ask-or-deny
  (t/testing "DP-7: an analyzer contributes its decision"
    (let [asking (pp/make-policy
                  :analyzers [(pp/make-analyzer
                               :id :a
                               :fn (fn [_ _] {:effect :sake.decision/ASK
                                              :reason-codes [:test/analyzer]}))])
          denying (pp/make-policy
                   :analyzers [(pp/make-analyzer
                                :id :b
                                :fn (fn [_ _] {:effect :sake.decision/DENY
                                               :reason-codes [:test/analyzer]}))])]
      (t/is (= :sake.decision/ASK (effect asking call)))
      (t/is (= :sake.decision/DENY (effect denying call))))))

(t/deftest dp-7-analyzer-returning-nil-contributes-nothing
  (t/testing "DP-7: an analyzer with no opinion leaves Allow alone"
    (let [policy (pp/make-policy :analyzers [(pp/make-analyzer :id :a :fn (fn [_ _] nil))])]
      (t/is (= :sake.decision/ALLOW (effect policy call))))))

(t/deftest t37-analyzer-error-fails-closed
  (t/testing "T37: a pack analyzer that throws fails closed"
    (let [policy (pp/make-policy
                  :analyzers [(pp/make-analyzer
                               :id :boom
                               :fn (fn [_ _] (throw (ex-info "analyzer bug" {}))))])
          decision (pp/evaluate policy call :view view)]
      (t/is (= :sake.decision/DENY (:effect decision)))
      (t/is (some #{:sake.guardrail/ANALYZER_ERROR} (:reason-codes decision))))))

(t/deftest dp-7-analyzer-timeout-fails-closed
  (t/testing "DP-7: an analyzer that exceeds its budget fails closed"
    (let [policy (pp/make-policy
                  :analyzers [(pp/make-analyzer :id :slow
                                                :timeout-ms 20
                                                :fn (fn [_ _] (Thread/sleep 400) nil))])
          decision (pp/evaluate policy call :view view)]
      (t/is (= :sake.decision/DENY (:effect decision)))
      (t/is (some #{:sake.guardrail/ANALYZER_ERROR} (:reason-codes decision))))))

(t/deftest dp-7-analyzer-failure-is-audited
  (t/testing "DP-7/EV-3: an analyzer failure is recorded in the audit store"
    (let [store (audit/memory-store)
          policy (pp/make-policy
                  :analyzers [(pp/make-analyzer
                               :id :boom
                               :fn (fn [_ _] (throw (ex-info "boom" {}))))])]
      (pp/evaluate policy call :view view
                   :auditor (audit/make-auditor :store store)
                   :run-id "run-1")
      (let [record (first (audit/entries store))]
        (t/is (= :sake.event/GUARDRAIL_DECISION (:event_type record)))
        (t/is (= :boom (get-in record [:details :analyzer])))
        (t/is (= :error (get-in record [:details :failure])))))))

(t/deftest dp-7-analyzer-receives-a-readonly-view
  (t/testing "DP-9: an analyzer cannot mutate the view it is given"
    (let [seen (atom nil)
          policy (pp/make-policy
                  :analyzers [(pp/make-analyzer
                               :id :spy
                               :fn (fn [_ v]
                                     (reset! seen v)
                                     (try
                                       (assoc v :mode :sake.mode/BYPASS)
                                       nil
                                       (catch UnsupportedOperationException _
                                         {:effect :sake.decision/DENY
                                          :reason-codes [:test/mutation]}))))])]
      (t/is (= :sake.decision/DENY (effect policy call)))
      (t/is (thrown? UnsupportedOperationException (assoc @seen :x 1))))))

;; ---- DP-7 / DP-3: raise-only risk ----

(t/deftest dp-7-raise-risk-raises
  (t/testing "DP-7: a pack may raise a tool's risk"
    (t/is (= :sake.tool/DESTRUCTIVE
             (pp/raise-risk :sake.tool/WRITE :sake.tool/DESTRUCTIVE)))
    (t/is (= :sake.tool/EXTERNAL_EFFECT
             (pp/raise-risk :sake.tool/READ_ONLY :sake.tool/EXTERNAL_EFFECT)))
    (t/is (= :sake.tool/WRITE (pp/raise-risk :sake.tool/WRITE :sake.tool/WRITE)))))

(t/deftest dp-3-raise-risk-refuses-to-lower
  (t/testing "DP-3/DP-7: a pack may never lower a risk"
    (let [error (try
                  (pp/raise-risk :sake.tool/EXTERNAL_EFFECT :sake.tool/READ_ONLY)
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (t/is (some? error))
      (t/is (= :risk-lowering (:type (ex-data error)))))))

(t/deftest dp-3-raise-risk-refuses-an-unknown-label
  (t/testing "DP-3: an unknown risk label is not silently accepted"
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (pp/raise-risk :sake.tool/WRITE :sake.tool/HARMLESS)))))

(t/deftest dp-2-effective-risk-is-the-maximum
  (t/testing "DP-2/DP-7: merged risk is the max across kernel and pack raises"
    (t/is (= :sake.tool/DESTRUCTIVE
             (pp/effective-risk :sake.tool/WRITE
                                :sake.tool/WRITE
                                :sake.tool/DESTRUCTIVE)))
    (t/is (= :sake.tool/WRITE (pp/effective-risk :sake.tool/WRITE)))))

(t/deftest dp-7-effective-risk-refuses-a-pack-that-lowers
  (t/testing "DP-7: a pack declaring a lower risk than the kernel raises the alarm"
    (t/is (= :risk-lowering
             (:type (ex-data (try
                               (pp/effective-risk :sake.tool/WRITE
                                                  :sake.tool/READ_ONLY)
                               nil
                               (catch clojure.lang.ExceptionInfo e e))))))))

;; ---- T37: obfuscation evades the pattern; the sandbox still contains it ----

(t/deftest t37-obfuscated-command-evades-the-pattern-but-stays-contained
  (t/testing "T37/TL-6: the sandbox, not the pattern, is the control"
    (let [policy (pp/make-policy
                  :pattern-rules [(pp/make-pattern-rule :id :rm-rf
                                                        :tool "bash"
                                                        :pattern #"(?i)\brm\s+-rf\b")])
          direct {:tool "bash" :args {:command "rm -rf /tmp/target"} :target "/tmp"}
          evasive {:tool "bash" :args {:command "/usr/bin/rm -r -f /tmp/target"}
                   :target "/tmp"}]
      (t/is (= :sake.decision/ASK (effect policy direct)))
      (t/is (= :sake.decision/ALLOW (effect policy evasive))
            "reordering the flags evades the pattern rule")

      ;; Containment does not depend on the pattern matching. `rm -f` exits 0
      ;; on a path it cannot see, so survival of the file is the evidence.
      (let [base (io/file (System/getProperty "java.io.tmpdir")
                          "sake-pack-policy-test" (str (java.util.UUID/randomUUID)))
            ws (io/file base "ws")
            sc (io/file base "sc")
            victim (io/file base "must-survive.txt")]
        (.mkdirs ws)
        (.mkdirs sc)
        (spit victim "important")
        (sandbox/run (sandbox/bwrap-sandbox ws sc)
                     "/usr/bin/rm" ["-r" "-f" (.getPath victim)])
        (t/is (.exists victim)
              "the host file survives the obfuscated destructive command")))))
