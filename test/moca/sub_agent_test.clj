(ns moca.sub-agent-test
  (:require [clojure.test :as t]
            [moca.sub-agent :as sa]
            [moca.config :as cfg]))

;; ---- SA-1: Narrowing only — sub-agent receives a strict subset ----

(t/deftest sa-1-sub-agent-tools-must-be-subset-of-parent
  (t/testing "a sub-agent cannot request tools outside parent's narrowed scope"
    (let [parent-tools #{:chart-reader :write-file}
          sub-requested #{:chart-reader :delete-file}]
      (t/is (false? (sa/tools-narrowed? sub-requested parent-tools))
            "delete-file is not in parent's tool set"))))

(t/deftest sa-1-sub-agent-tools-within-parent-succeeds
  (t/testing "sub-agent tools within parent's scope are allowed"
    (let [parent-tools #{:chart-reader :write-file}
          sub-requested #{:chart-reader}]
      (t/is (true? (sa/tools-narrowed? sub-requested parent-tools))))))

(t/deftest sa-1-sub-agent-scopes-must-be-subset-of-parent
  (t/testing "sub-agent scopes must be within parent's grants"
    (let [parent-scopes #{[:read "patient/1"] [:write "patient/2"]}
          sub-requested #{[:read "patient/1"]}]
      (t/is (true? (sa/scopes-narrowed? sub-requested parent-scopes))))))

(t/deftest sa-1-sub-agent-cannot-escalate-scope
  (t/testing "parent cannot delegate authority it does not hold"
    (let [parent-scopes #{[:read "patient/1"]}
          sub-requested #{[:write "patient/2"]}]
      (t/is (false? (sa/scopes-narrowed? sub-requested parent-scopes))))))

;; ---- SA-4: Budget isolation with max delegation depth ----

(t/deftest sa-4-subagent-max-depth-configured
  (t/testing "subagent_max_depth defaults to 1"
    (t/is (= 1 cfg/subagent-max-depth))))

(t/deftest sa-4-cannot-spawn-beyond-max-depth
  (t/testing "sub-agent at max depth cannot spawn further sub-agents"
    (t/is (false? (sa/can-spawn? cfg/subagent-max-depth))
          "at max depth, no further sub-agent spawning")))

(t/deftest sa-4-can-spawn-below-max-depth
  (t/testing "sub-agent below max depth can spawn"
    (t/is (true? (sa/can-spawn? 0))
          "depth 0 is below max depth 1")))

;; ---- SA-2 & SA-5: Result is UNTRUSTED with inherited sensitivity ----

(t/deftest sa-5-sub-agent-result-is-untrusted
  (t/testing "sub-agent result trust is UNTRUSTED"
    (let [result (sa/process-result {:report_markdown "..."}
                                    {:input-sensitivities #{:moca.sensitivity/INTERNAL}})]
      (t/is (= :moca.trust/UNTRUSTED (:trust result))))))

(t/deftest sa-5-result-inherits-max-sensitivity
  (t/testing "sub-agent result inherits max sensitivity of inputs (CF-2)"
    (let [result (sa/process-result {:report_markdown "..."}
                                    {:input-sensitivities #{:moca.sensitivity/INTERNAL
                                                            :moca.sensitivity/CONFIDENTIAL}})]
      (t/is (= :moca.sensitivity/CONFIDENTIAL (:sensitivity result))))))

(t/deftest sa-5-result-passes-through-guardrails
  (t/testing "sub-agent result passes through guardrails with provenance"
    (let [result (sa/process-result {:report_markdown "..."}
                                    {:input-sensitivities #{:moca.sensitivity/PUBLIC}
                                     :provenance {:source-type :sub-agent
                                                  :source-id "sub-1"}})]
      (t/is (= {:source-type :sub-agent :source-id "sub-1"} (:provenance result))))))

;; ---- SA-8: Ask routes to human principal, not sub-agent self-approval ----

(t/deftest sa-8-ask-routes-to-human-principal
  (t/testing "sub-agent cannot approve its own Ask; routes to human principal"
    (let [result (sa/route-ask "sub-agent-1" "alice")]
      (t/is (= "alice" (:principal result))
            "Ask routes to the human principal bound to the parent run")
      (t/is (false? (:self-approved? result))
            "sub-agent cannot self-approve"))))

(t/deftest sa-8-sub-agent-cannot-self-approve
  (t/testing "sub-agent asking with itself as principal is rejected"
    (let [result (sa/route-ask "sub-agent-1" "sub-agent-1")]
      (t/is (false? (:allowed? result))
            "sub-agent cannot approve its own Ask"))))

;; ---- SA-7: Isolated identity ----

(t/deftest sa-7-sub-agent-has-isolated-identity
  (t/testing "sub-agent runs under its own isolated identity"
    (let [identity (sa/execution-identity "sub-agent-1" {:principal "alice" :tenant "tenant-a"})]
      (t/is (not= :moca.execution/UNSTATED (:kind identity)))
      (t/is (= :sub-agent (:kind identity)))
      (t/is (= "sub-agent-1" (:source-id identity))))))

;; ---- DP-11: Domain sub-agent profiles ----

(t/deftest dp-11-profile-instantiation-narrows-through-sa-1
  (t/testing "DP-11: profile instantiation narrows tools through SA-1"
    (let [parent-tools #{:fs:read :fs:write}
          profile-tools #{:fs:read}]
      (t/is (true? (sa/profile-tools-narrowed? profile-tools parent-tools))))))

(t/deftest dp-11-profile-instantiation-cannot-widen-tools
  (t/testing "DP-11: profile instantiation refuses tools beyond parent's scope"
    (let [parent-tools #{:fs:read}
          profile-tools #{:fs:read :fs:write}]
      (t/is (false? (sa/profile-tools-narrowed? profile-tools parent-tools))))))

(t/deftest dp-11-profile-result-is-untrusted-with-inherited-sensitivity
  (t/testing "DP-11: profile result is UNTRUSTED with inherited sensitivity"
    (let [processed (sa/process-profile-result {:report_markdown "summary"}
                                               {:input-sensitivities #{:moca.sensitivity/INTERNAL
                                                                       :moca.sensitivity/CONFIDENTIAL}})
          result (:result processed)]
      (t/is (true? (:valid? processed)))
      (t/is (= :moca.trust/UNTRUSTED (:trust result)))
      (t/is (= :moca.sensitivity/CONFIDENTIAL (:sensitivity result))))))

(t/deftest dp-11-profile-result-validated-against-schema
  (t/testing "DP-11: profile result validated against declared schema"
    (let [schema {:type :map :required #{:report_markdown}}
          processed (sa/process-profile-result {:report_markdown "summary"}
                                               {:schema schema
                                                :input-sensitivities #{:moca.sensitivity/PUBLIC}})
          result (:result processed)]
      (t/is (true? (:valid? processed)))
      (t/is (= "summary" (:report_markdown result)))
      (t/is (= :moca.trust/UNTRUSTED (:trust result))))))

(t/deftest dp-11-profile-result-with-missing-required-field-is-rejected
  (t/testing "DP-11: profile result missing required schema field is rejected"
    (let [schema {:type :map :required #{:report_markdown}}
          processed (sa/process-profile-result {:artifact_refs ["ref1"]}
                                               {:schema schema
                                                :input-sensitivities #{:moca.sensitivity/PUBLIC}})]
      (t/is (false? (:valid? processed)))
      (t/is (= [:report_markdown] (get-in processed [:missing]))))))

(t/deftest dp-11-profile-cannot-self-approve-ask
  (t/testing "DP-11: profile cannot self-approve its Ask"
    (let [result (sa/route-ask "profile-explorer" "profile-explorer")]
      (t/is (false? (:allowed? result))))))
