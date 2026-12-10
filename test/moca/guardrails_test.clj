(ns moca.guardrails-test
  (:require [clojure.test :as t]
            [moca.guardrails :as gr]))

(t/deftest gr-protocol-exists
  (t/testing "Guardrail protocol is defined"
    (t/is (not (nil? gr/Guardrail)))))

(t/deftest gr-guardrail-declares-violation-action
  (t/testing "GR-1: each guardrail declares its violation action"
    (let [g (gr/make-guardrail :redact-pii :redact)]
      (t/is (= :redact (:violation-action g))))))

(t/deftest gr-fail-closed-on-error
  (t/testing "GR-2: if a guardrail errors, fail closed (block)"
    (let [g (gr/make-guardrail :faulty :block
                               :check-fn (fn [_] (throw (ex-info "boom" {}))))
          result (gr/check g {:content "test"})]
      (t/is (= :BLOCK (:action result))))))

(t/deftest gr-capped-feedback-retries
  (t/testing "GR-3: Feed back retries are capped"
    (let [g (gr/make-guardrail :rate-limit :feed-back :max-retries 2)]
      (t/is (>= (:max-retries g) 1)))))

(t/deftest pm-allow-ask-deny-outcomes
  (t/testing "PM-1: permission outcomes are Allow / Ask / Deny"
    (t/is (= :ALLOW (:effect (gr/decision :effect :ALLOW))))
    (t/is (= :ASK (:effect (gr/decision :effect :ASK))))
    (t/is (= :DENY (:effect (gr/decision :effect :DENY))))))

(t/deftest pm-plan-mode-denies-writes
  (t/testing "PM-2: Plan mode denies write/destructive operations"
    (let [decision (gr/authorize :WRITE :Plan {:tool "write-file" :target "/tmp/x.txt"}
                                 []
                                 :side-effecting? true)]
      (t/is (= :DENY (:effect decision))))))

(t/deftest pm-edit-mode-allows-contained-writes
  (t/testing "PM-2: Edit mode allows contained non-external writes"
    (let [decision (gr/authorize :WRITE :Edit {:tool "write-file" :target "src/foo.clj"}
                                 [])]
      (t/is (= :ALLOW (:effect decision))))))

(t/deftest pm-deny-not-overridable
  (t/testing "PM-1: Deny for hard policy is not overridable by any mode"
    (let [decision (gr/authorize :EXTERNAL_EFFECT :Bypass {:tool "send-email" :target "ops@corp.com"}
                                 []
                                 :hard-policy? true)]
      (t/is (= :DENY (:effect decision))))))
