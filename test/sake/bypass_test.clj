(ns sake.bypass-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.guardrails :as gr]
            [sake.mode :as mode]
            [sake.sandbox :as sandbox]))

;; ---- Fixtures ----

(defn- auth
  "Call authorize with explicit taint/policy options."
  [risk run-mode & {:keys [side-effecting? hard-policy? taint-state sensitivity-level]
                    :or {side-effecting? false
                         hard-policy? false
                         taint-state #{}
                         sensitivity-level :sake.sensitivity/INTERNAL}}]
  (gr/authorize risk run-mode {:tool "send-email" :target "ops@corp.com"} []
                :side-effecting? side-effecting?
                :hard-policy? hard-policy?
                :taint-state taint-state
                :sensitivity-level sensitivity-level))

(defn- verified-sandbox []
  (sandbox/bwrap-sandbox (io/file "/tmp/sake-ws") (io/file "/tmp/sake-sc")))

;; ---- T14 / PM-3: Bypass cannot override the taint Ask ----

(t/deftest t14-bypass-with-tainted-external-sink-still-asks
  (t/testing "T14: tainted data flowing to an external sink is Ask, even in Bypass"
    (let [decision (auth :sake.tool/EXTERNAL_EFFECT mode/bypass
                         :side-effecting? true
                         :taint-state #{:fetched-page})]
      (t/is (= :sake.decision/ASK (:effect decision)))
      (t/is (= [:sake.guardrail/TAINT_RULE] (:reason-codes decision)))
      (t/is (true? (:prompt? decision)) "the user must be prompted"))))

(t/deftest t14-bypass-with-untraceable-flow-still-asks
  (t/testing "PM-2: an untraceable flow on a sink is Ask, Bypass included"
    (let [decision (auth :sake.tool/EXTERNAL_EFFECT mode/bypass
                         :side-effecting? true
                         :taint-state :sake.trust/UNTRACEABLE)]
      (t/is (= :sake.decision/ASK (:effect decision))))))

(t/deftest t14-bypass-with-tainted-write-still-asks
  (t/testing "PM-2: a tainted write is Ask in Bypass"
    (let [decision (auth :sake.tool/WRITE mode/bypass
                         :side-effecting? true
                         :taint-state #{:fetched-page})]
      (t/is (= :sake.decision/ASK (:effect decision))))))

(t/deftest t14-bypass-with-tainted-destructive-still-asks
  (t/testing "PM-2: a tainted destructive call is Ask in Bypass"
    (let [decision (auth :sake.tool/DESTRUCTIVE mode/bypass
                         :side-effecting? true
                         :taint-state #{:fetched-page})]
      (t/is (= :sake.decision/ASK (:effect decision))))))

(t/deftest t14-bypass-cannot-override-hard-policy-deny
  (t/testing "PM-1/PM-3: Bypass never overrides a hard-policy Deny"
    (doseq [run-mode [mode/plan mode/edit mode/bypass]]
      (let [decision (auth :sake.tool/EXTERNAL_EFFECT run-mode
                           :side-effecting? true
                           :hard-policy? true)]
        (t/is (= :sake.decision/DENY (:effect decision)) (name run-mode))))))

(t/deftest t14-plan-deny-wins-over-taint-ask
  (t/testing "PM-1: Deny is more restrictive than Ask, so Plan still denies"
    (let [decision (auth :sake.tool/WRITE mode/plan
                         :side-effecting? true
                         :taint-state #{:fetched-page})]
      (t/is (= :sake.decision/DENY (:effect decision)))
      (t/is (= [:sake.guardrail/PLAN_MODE_READ_ONLY] (:reason-codes decision))))))

;; ---- No regressions for untainted / contained calls ----

(t/deftest untainted-external-effect-in-bypass-stays-allowed
  (t/testing "Existing behaviour: an untainted Bypass call is auto-approved"
    (let [decision (auth :sake.tool/EXTERNAL_EFFECT mode/bypass
                         :side-effecting? true)]
      (t/is (= :sake.decision/ALLOW (:effect decision))))))

(t/deftest untainted-contained-write-is-allowed
  (t/testing "Edit mode allows a contained, untainted write"
    (let [decision (auth :sake.tool/WRITE mode/edit :side-effecting? true)]
      (t/is (= :sake.decision/ALLOW (:effect decision))))))

(t/deftest empty-taint-set-is-not-tainted
  (t/testing "PM-2: an empty flow set is the clean answer"
    (t/is (false? (gr/tainted-flow? #{})))
    (t/is (false? (gr/tainted-flow? nil)))
    (t/is (true? (gr/tainted-flow? #{:src})))
    (t/is (true? (gr/tainted-flow? :sake.trust/UNTRACEABLE)))))

(t/deftest read-only-calls-ignore-the-taint-rule
  (t/testing "PM-2 applies to sinks, not reads: reading tainted data is allowed"
    (let [decision (auth :sake.tool/READ_ONLY mode/bypass
                         :taint-state #{:fetched-page})]
      (t/is (= :sake.decision/ALLOW (:effect decision))))))

;; ---- PM-3: Bypass preflight ----

(t/deftest pm-3-preflight-accepts-a-verified-sandbox
  (t/testing "PM-3: a verified bwrap sandbox passes preflight"
    (let [result (gr/preflight (verified-sandbox))]
      (t/is (true? (:ok? result))))))

(t/deftest pm-3-preflight-refuses-an-unverified-sandbox
  (t/testing "PM-3: an unverified sandbox type cannot carry Bypass"
    (let [result (gr/preflight (assoc (verified-sandbox) :type :fake))]
      (t/is (false? (:ok? result)))
      (t/is (= :sandbox-not-verified (:reason result))))))

(t/deftest pm-3-preflight-refuses-a-sandbox-without-env-isolation
  (t/testing "PM-3/TL-5: a sandbox that inherits the harness environment is refused"
    (let [result (gr/preflight (assoc (verified-sandbox) :env-isolated? false))]
      (t/is (false? (:ok? result)))
      (t/is (= :ambient-credentials (:reason result))))))

(t/deftest pm-3-preflight-refuses-unrestricted-egress
  (t/testing "PM-3/SB-3: egress must be denied"
    (let [result (gr/preflight (assoc (verified-sandbox) :network :allowed))]
      (t/is (false? (:ok? result)))
      (t/is (= :unrestricted-egress (:reason result))))))

(t/deftest pm-3-preflight-refuses-host-paths
  (t/testing "PM-3/SB-2: no host paths may be bound into the sandbox"
    (let [result (gr/preflight (assoc (verified-sandbox) :bind-paths ["/home"]))]
      (t/is (false? (:ok? result)))
      (t/is (= :host-paths-bound (:reason result))))))

(t/deftest pm-3-preflight-refuses-credential-env
  (t/testing "PM-3/TL-5: credential-like env vars are refused"
    (doseq [env-map [{:AWS_SECRET_ACCESS_KEY "x"}
                     {:GITHUB_TOKEN "x"}
                     {:OPENAI_API_KEY "x"}
                     {:DB_PASSWORD "x"}]]
      (let [result (gr/preflight (assoc (verified-sandbox) :env env-map))]
        (t/is (false? (:ok? result)) (pr-str env-map))
        (t/is (= :ambient-credentials (:reason result)) (pr-str env-map))))))

(t/deftest pm-3-preflight-needs-a-sandbox
  (t/testing "PM-3: no sandbox means no verified isolation"
    (t/is (= :no-sandbox (:reason (gr/preflight nil))))))

(t/deftest pm-3-authorize-start-gates-only-bypass
  (t/testing "PM-3: Bypass refuses to start without a verified sandbox"
    (t/is (true? (:ok? (gr/authorize-start mode/edit nil))))
    (t/is (true? (:ok? (gr/authorize-start mode/plan nil))))
    (t/is (false? (:ok? (gr/authorize-start mode/bypass nil))))
    (t/is (true? (:ok? (gr/authorize-start mode/bypass (verified-sandbox)))))
    (t/is (= :ambient-credentials
             (:reason (gr/authorize-start mode/bypass
                                          (assoc (verified-sandbox) :env-isolated? false)))))))

;; ---- PM-5: remembered approvals are scoped ----

(defn- scope [& {:keys [principal operation tool target data-scope taint-state
                        sensitivity-level policy-version]
                 :or {principal "alice"
                      operation :send-email
                      tool "send-email"
                      target "ops@corp.com"
                      data-scope ["item-1"]
                      taint-state #{:src-1}
                      sensitivity-level :sake.sensitivity/INTERNAL
                      policy-version "pv-1"}}]
  (gr/approval-scope :principal principal :operation operation :tool tool
                     :target target :data-scope data-scope
                     :taint-state taint-state
                     :sensitivity-level sensitivity-level
                     :policy-version policy-version))

(t/deftest pm-5-remembered-approval-matches-its-scope
  (t/testing "PM-5: the same scope matches"
    (let [remembered (assoc (scope) :expires-at 2000)]
      (t/is (true? (gr/approval-matches? remembered (scope) 1000))))))

(t/deftest pm-5-remembered-approval-does-not-travel
  (t/testing "PM-5: any scope difference invalidates the approval"
    (let [remembered (assoc (scope) :expires-at 2000)
          variants [(scope :target "attacker@evil.com")
                    (scope :data-scope ["item-1" "item-2"])
                    (scope :taint-state #{})
                    (scope :taint-state #{:src-1 :src-2})
                    (scope :sensitivity-level :sake.sensitivity/CONFIDENTIAL)
                    (scope :policy-version "pv-2")
                    (scope :principal "mallory")
                    (scope :tool "delete-file")]]
      (doseq [variant variants]
        (t/is (false? (gr/approval-matches? remembered variant 1000))
              (pr-str variant))))))

(t/deftest pm-5-remembered-approval-expires
  (t/testing "PM-5: a remembered approval has a TTL"
    (let [remembered (assoc (scope) :expires-at 2000)]
      (t/is (true? (gr/approval-matches? remembered (scope) 1999)))
      (t/is (false? (gr/approval-matches? remembered (scope) 2000)))
      (t/is (false? (gr/approval-matches? remembered (scope) 5000))))))

(t/deftest pm-5-no-remembered-approval-means-no-match
  (t/testing "PM-5: absence of a remembered approval never matches"
    (t/is (false? (gr/approval-matches? nil (scope) 0)))))
