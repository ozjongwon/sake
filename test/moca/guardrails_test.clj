(ns moca.guardrails-test
  (:require [clojure.test :as t]
            [moca.guardrails :as gr]))

(t/deftest gr-protocol-exists
  (t/testing "Guardrail protocol is defined"
    (t/is (not (nil? gr/Guardrail)))))

(t/deftest gr-guardrail-declares-violation-action
  (t/testing "GR-1: each guardrail declares its violation action"
    (let [g (gr/make-guardrail :redact-pii :moca.guardrail/REDACT)]
      (t/is (= :moca.guardrail/REDACT (:violation-action g))))))

(t/deftest gr-fail-closed-on-error
  (t/testing "GR-2: if a guardrail errors, fail closed (block)"
    (let [g (gr/make-guardrail :faulty :moca.guardrail/FEED_BACK
                               :check-fn (fn [_] (throw (ex-info "boom" {}))))
          result (gr/check g {:content "test"})]
      (t/is (= :moca.guardrail/BLOCK (:action result))))))

(t/deftest pm-allow-ask-deny-outcomes
  (t/testing "PM-1: permission outcomes are Allow / Ask / Deny"
    (t/is (= :moca.decision/ALLOW (:effect (gr/decision :effect :moca.decision/ALLOW))))
    (t/is (= :moca.decision/ASK (:effect (gr/decision :effect :moca.decision/ASK))))
    (t/is (= :moca.decision/DENY (:effect (gr/decision :effect :moca.decision/DENY))))))

(t/deftest pm-plan-mode-denies-writes
  (t/testing "PM-2: Plan mode denies write/destructive operations"
    (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/PLAN {:tool "write-file" :target "/tmp/x.txt"}
                                 []
                                 :side-effecting? true)]
      (t/is (= :moca.decision/DENY (:effect decision))))))

(t/deftest pm-edit-mode-allows-contained-writes
  (t/testing "PM-2: Edit mode allows contained non-external writes"
    (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/EDIT {:tool "write-file" :target "src/foo.clj"}
                                 [])]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest pm-bypass-allows-external-effect-without-hard-policy
  (t/testing "PM-1/Bypass: external effect allowed in Bypass mode when no hard-policy"
    (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/BYPASS {:tool "send-email" :target "ops@corp.com"}
                                 [])]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest pm-deny-not-overridable
  (t/testing "PM-1: Deny for hard policy is not overridable by any mode"
    (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/BYPASS {:tool "send-email" :target "ops@corp.com"}
                                 []
                                 :hard-policy? true)]
      (t/is (= :moca.decision/DENY (:effect decision))))))
