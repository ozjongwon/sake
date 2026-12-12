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

;; ---- ID-4: permissions scoped to operations and resources ----

(defn- scoped-decision
  "Authorize a call by its operation and resource rather than by its tool name."
  [operation resource grants]
  (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                {:tool "chart-reader" :target resource} []
                :operation operation :resource resource :grants grants))

(t/deftest id-4-the-same-tool-differs-by-target
  (let [grants #{[:read "patient/1"]}]
    (t/is (= :moca.decision/ALLOW
             (:effect (scoped-decision :read "patient/1" grants)))
          "the target inside the caller's scope is allowed")
    (t/is (= :moca.decision/DENY
             (:effect (scoped-decision :read "patient/2" grants)))
          "the same tool against another target is not: a tool-name-keyed rule
           cannot tell these two calls apart")
    (t/is (some #{:moca.guardrail/RESOURCE_SCOPE}
                (:reason-codes (scoped-decision :read "patient/2" grants)))
          "the denial names the resource scope, not the tool or its risk")))

(t/deftest id-4-the-same-target-differs-by-operation
  (let [grants #{[:read "patient/1"]}]
    (t/is (= :moca.decision/ALLOW
             (:effect (scoped-decision :read "patient/1" grants)))
          "reading the resource is granted")
    (t/is (= :moca.decision/DENY
             (:effect (scoped-decision :write "patient/1" grants)))
          "writing the same resource is a different question with a different
           answer")))

(t/deftest id-4-a-wildcard-only-widens-its-own-dimension
  (t/is (= :moca.decision/ALLOW
           (:effect (scoped-decision :write "patient/9" #{[:* "patient/9"]})))
        "an operation wildcard grants every operation on that resource")
  (t/is (= :moca.decision/ALLOW
           (:effect (scoped-decision :write "patient/9" #{[:write :*]})))
        "a resource wildcard grants that operation on every resource")
  (t/is (= :moca.decision/DENY
           (:effect (scoped-decision :write "patient/9" #{[:read :*]})))
        "but a wildcard does not widen the dimension it is not written on"))

(t/deftest id-4-a-call-that-cannot-name-its-scope-is-not-covered
  (let [grants #{[:read "patient/1"]}
        decision (fn [operation resource]
                   (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                 {:tool "chart"} []
                                 :operation operation :resource resource
                                 :grants grants))]
    (t/is (= :moca.decision/DENY (:effect (decision nil "patient/1")))
          "an unstated operation matches no grant")
    (t/is (= :moca.decision/DENY (:effect (decision :read nil)))
          "and neither does an unstated resource")))

(t/deftest id-4-without-grants-the-other-rules-decide
  (t/is (= :moca.decision/ALLOW
           (:effect (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                  {:tool "chart" :target "patient/1"} [])))
        "resource scoping is a seam: unconfigured, it says nothing")
  (t/is (= :moca.decision/ASK
           (:effect (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/EDIT
                                  {:tool "send-email" :target "ops@corp.com"} []
                                  :side-effecting? true
                                  :taint-state #{:untrusted})))
        "and it does not disturb the rules that were already deciding"))

;; ---- ID-2: tenant isolation across tool access ----

(t/deftest id-2-same-tenant-is-allowed
  (t/testing "ID-2: a call whose caller and target share a tenant is allowed"
    (let [decision (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                 {:tool "chart-reader"
                                  :target "patient/1"
                                  :tenant "tenant-a"
                                  :resource-tenant "tenant-a"}
                                 [])]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest id-2-cross-tenant-call-is-denied
  (t/testing "ID-2: a call whose target is in another tenant is denied"
    (let [decision (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                 {:tool "chart-reader"
                                  :target "patient/1"
                                  :tenant "tenant-a"
                                  :resource-tenant "tenant-b"}
                                 [])]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (some #{:moca.guardrail/TENANT_SCOPE}
                  (:reason-codes decision))
            "the denial names the tenant scope"))))

(t/deftest id-2-unstated-tenant-does-not-enforce
  (t/testing "ID-2: when tenant info is absent, other rules decide"
    (let [decision (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                 {:tool "chart-reader" :target "patient/1"}
                                 [])]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

;; ---- Strict tier (Stage 5, §TF-5) ----

(t/deftest strict-denies-write-risk-in-strict-mode
  (t/testing "Strict tier denies WRITE risk to high-risk sinks"
    (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/STRICT
                                 {:tool "write-file" :target "/tmp/x.txt"}
                                 []
                                 :side-effecting? true)]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (some #{:moca.guardrail/STRICT_TIER}
                  (:reason-codes decision))
            "the denial names the strict tier"))))

(t/deftest strict-denies-destructive-risk-in-strict-mode
  (let [decision (gr/authorize :moca.tool/DESTRUCTIVE :moca.mode/STRICT
                               {:tool "delete-file" :target "/tmp/x.txt"}
                               []
                               :side-effecting? true)]
    (t/is (= :moca.decision/DENY (:effect decision)))))

(t/deftest strict-denies-external-effect-in-strict-mode
  (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/STRICT
                               {:tool "send-email" :target "ops@corp.com"}
                               []
                               :side-effecting? true)]
    (t/is (= :moca.decision/DENY (:effect decision)))))

(t/deftest strict-allows-read-only-in-strict-mode
  (let [decision (gr/authorize :moca.tool/READ_ONLY :moca.mode/STRICT
                               {:tool "chart-reader" :target "patient/1"}
                               [])]
    (t/is (= :moca.decision/ALLOW (:effect decision)))))

;; ---- TF-5: field-level taint ----

(t/deftest tf-5-field-level-taint-non-sensitive-field-allows
  (t/testing "TF-5: taint confined to non-sensitive field does not trigger Ask"
    (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/EDIT
                                 {:tool "write-file"
                                  :target "/tmp/x.txt"
                                  :args {:path "/tmp/x.txt" :content "hello"}}
                                 []
                                 :side-effecting? true
                                 :taint-state #{"source-1"}
                                 :field-taint-state {:path #{"source-1"}})]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest tf-5-field-level-taint-sensitive-field-asks
  (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/EDIT
                               {:tool "write-file"
                                :target "/tmp/x.txt"
                                :args {:path "/tmp/x.txt" :content "secret"}}
                               []
                               :side-effecting? true
                               :taint-state #{"source-1"}
                               :field-taint-state {:content #{"source-1"}})]
    (t/is (= :moca.decision/ASK (:effect decision)))))

(t/deftest tf-5-no-field-taint-allows
  (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/EDIT
                               {:tool "write-file"
                                :target "/tmp/x.txt"
                                :args {:path "/tmp/x.txt" :content "hello"}}
                               []
                               :side-effecting? true
                               :field-taint-state {})]
    (t/is (= :moca.decision/ALLOW (:effect decision)))))

(t/deftest tf-5-strict-tier-field-taint-still-denies
  (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/STRICT
                               {:tool "write-file"
                                :target "/tmp/x.txt"
                                :args {:path "/tmp/x.txt" :content "hello"}}
                               []
                               :side-effecting? true
                               :field-taint-state {:path #{"source-1"}})]
    (t/is (= :moca.decision/DENY (:effect decision)))))

;; ---- CF-3: egress and model-boundary enforcement ----

(t/deftest cf-3-external-sink-above-threshold-is-denied
  (t/testing "CF-3: external sink at or above external_max_sensitivity is denied"
    (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/EDIT
                                 {:tool "send-email" :target "ops@corp.com"}
                                 []
                                 :side-effecting? true
                                 :sensitivity-level :moca.sensitivity/CONFIDENTIAL)]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (some #{:moca.guardrail/CF3_EGRESS}
                  (:reason-codes decision))
            "the denial names the confidentiality egress boundary"))))

(t/deftest cf-3-write-risk-above-threshold-is-denied
  (t/testing "CF-3: WRITE risk to external sink above threshold is denied"
    (let [decision (gr/authorize :moca.tool/WRITE :moca.mode/EDIT
                                 {:tool "web-hook" :target "https://example.com/hook"}
                                 []
                                 :side-effecting? true
                                 :sensitivity-level :moca.sensitivity/RESTRICTED_PHI_PII)]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (some #{:moca.guardrail/CF3_EGRESS} (:reason-codes decision))))))

(t/deftest cf-3-below-threshold-not-blocked-by-cf3
  (t/testing "CF-3: external sink below external_max_sensitivity is not blocked by CF-3"
    (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/EDIT
                                 {:tool "send-email" :target "ops@corp.com"}
                                 []
                                 :side-effecting? true
                                 :sensitivity-level :moca.sensitivity/INTERNAL)]
      (t/is (not (some #{:moca.guardrail/CF3_EGRESS}
                       (:reason-codes decision)))))))

(t/deftest cf-3-read-only-not-external-sink
  (t/testing "CF-3: READ_ONLY is not an external sink risk, CF-3 does not apply"
    (let [decision (gr/authorize :moca.tool/READ_ONLY :moca.mode/EDIT
                                 {:tool "chart-reader" :target "patient/1"}
                                 []
                                 :sensitivity-level :moca.sensitivity/RESTRICTED_PHI_PII)]
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest cf-3-deny-not-overridable-by-bypass
  (t/testing "CF-3: Deny for confidentiality egress is not overridable by Bypass mode"
    (let [decision (gr/authorize :moca.tool/EXTERNAL_EFFECT :moca.mode/BYPASS
                                 {:tool "send-email" :target "ops@corp.com"}
                                 []
                                 :side-effecting? true
                                 :sensitivity-level :moca.sensitivity/CONFIDENTIAL)]
      (t/is (= :moca.decision/DENY (:effect decision))))))
