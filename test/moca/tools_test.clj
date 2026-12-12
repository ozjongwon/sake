(ns moca.tools-test
  (:require [clojure.test :as t]
            [moca.tools :as tools]
            [moca.config :as cfg]
            [clojure.string :as str]))

;; ---- Shared helper ----

(defn make-read-file-tool [& extra]
  (apply tools/file-tool :read-file
         (concat [:schema {:type :object
                           :properties {:path {:type :string}}
                           :additional-properties false}
                  :risk :moca.tool/READ_ONLY
                  :scopes #{:fs:read}
                  :timeout-ms 1000
                  :idempotency-support :none]
                 extra)))

;; ---- TB-1: Strict schema validation ----

(t/deftest tb-1-strict-schema-passes-known-fields
  (t/testing "validation passes when all fields are known"
    (let [tool (make-read-file-tool)
          result (tools/tool-validate tool {:path "/tmp/x.txt"})]
      (t/is (= {:path "/tmp/x.txt"} result)))))

(t/deftest tb-1-strict-schema-rejects-unknown-fields
  (t/testing "validation rejects unknown fields"
    (let [tool (make-read-file-tool)]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (tools/tool-validate tool {:path "/tmp/x" :unknown-field "bad"}))))))

;; ---- Default-validate unit tests (private fn accessed via var) ----

(def default-validate (ns-resolve (find-ns 'moca.tools) 'default-validate))

(t/deftest dv-returns-args-when-schema-is-empty
  (t/testing "returns args unchanged when schema is {}"
    (t/is (= {:path "/tmp/x.txt"}
             (default-validate {:path "/tmp/x.txt"} {})))))

(t/deftest dv-returns-args-when-additional-properties-absent
  (t/testing "returns args unchanged when additional-properties is absent"
    (t/is (= {:path "/tmp/x.txt"}
             (default-validate {:path "/tmp/x.txt"}
                               {:properties {:path {:type :string}}})))))

(t/deftest dv-returns-args-when-all-fields-known
  (t/testing "returns args unchanged when all fields are known"
    (t/is (= {:path "/tmp/x.txt"}
             (default-validate {:path "/tmp/x.txt"}
                               {:additional-properties false
                                :properties {:path {:type :string}}})))))

(t/deftest dv-throws-on-unknown-field
  (t/testing "throws when args contain unknown field"
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (default-validate {:path "/tmp/x" :unknown-field "bad"}
                                     {:additional-properties false
                                      :properties {:path {:type :string}}})))))

(t/deftest dv-returns-empty-args-when-no-unknown-fields
  (t/testing "returns empty args when no unknown fields present"
    (t/is (= {}
             (default-validate {}
                               {:additional-properties false
                                :properties {:path {:type :string}}})))))

(t/deftest dv-returns-args-when-schema-is-not-map
  (t/testing "returns args unchanged when schema is not a map"
    (t/is (= {:path "/tmp/x.txt"}
             (default-validate {:path "/tmp/x.txt"} nil)))))

;; ---- Tool-validate unit tests ----

(t/deftest tv-returns-args-for-empty-schema
  (t/testing "tool-validate returns args when schema is {}"
    (let [tool (tools/make-tool :echo :schema {})]
      (t/is (= {:key "x"}
               (tools/tool-validate tool {:key "x"}))))))

(t/deftest tv-uses-custom-validate-fn
  (t/testing "tool-validate delegates to custom validate-fn"
    (let [tool (tools/make-tool :echo :schema {}
                                :validate-fn (fn [args schema]
                                               (assoc args :validated true)))]
      (t/is (= {:key "x" :validated true}
               (tools/tool-validate tool {:key "x"}))))))

(t/deftest tv-wraps-validation-error
  (t/testing "tool-validate wraps validation errors in ValidationError"
    (let [tool (make-read-file-tool)]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (tools/tool-validate tool {:path "/tmp/x" :unknown-field "bad"}))))))

;; ---- TB-2: Path canonicalization ----

(t/deftest tb-2-canonicalize-before-authorization
  (t/testing "path is canonicalized to real path with no .."
    (let [tool (make-read-file-tool)
          canonical (tools/tool-canonicalize tool {:path "/tmp/../etc/passwd"})]
      (t/is (= "/etc/passwd" (:path canonical))))))

;; ---- OF-1: Output pipeline runs end-to-end ----

(t/deftest of-1-output-pipeline-runs-end-to-end
  (t/testing "execute-and-pipeline runs all stages and returns ToolResult"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :execute-fn (fn [args] {:status :succeeded :content "hello"})
                                :validate-fn (fn [args schema] args)
                                :canonicalize-fn (fn [args] args))
          result (tools/execute-and-pipeline tool {:msg "hello"})]
      (t/is (= :succeeded (:status result)))
      (t/is (= :moca.trust/UNTRUSTED (:trust result)))
      (t/is (= :moca.sensitivity/INTERNAL (:sensitivity result)))
      (t/is (false? (:truncated result))))))

;; ---- OF-2: Redact field values ----

(t/deftest of-2-redact-fields-obscures-sensitive-values
  (t/testing "values of redact-fields are replaced with <field-name>-REDACTED"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :redact-fields #{:api-key :password}
                                :execute-fn (fn [args]
                                              {:status :succeeded
                                               :content (str "api-key=" (:api-key args)
                                                             " password=" (:password args))}))
          result (tools/execute-and-pipeline tool {:api-key "sk-12345678901234567890"
                                                   :password "hunter2"})]
      (t/is (str/includes? (:content result) "api-key-REDACTED"))
      (t/is (str/includes? (:content result) "password-REDACTED"))
      (t/is (not (str/includes? (:content result) "sk-12345678901234567890")))
      (t/is (not (str/includes? (:content result) "hunter2"))))))

(t/deftest of-2-redact-api-key-pattern
  (t/testing "sk- prefixed API keys are redacted by configured pattern"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :redact-patterns [#"sk-[A-Za-z0-9]{20,}"]
                                :execute-fn (fn [args]
                                              {:status :succeeded
                                               :content (str "key=" (:key args))}))
          result (tools/execute-and-pipeline tool {:key "sk-abcdefghijklmnopqrstuv"})]
      (t/is (str/includes? (:content result) "key=[REDACTED]"))
      (t/is (not (str/includes? (:content result) "sk-abcdefghijklmnopqrstuv"))))))

;; ---- OF-3: Size cap and offload ----

(t/deftest of-3-output-over-size-cap-offloaded
  (t/testing "outputs over size cap are offloaded to scratch with head/tail preview"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :execute-fn (fn [args] {:status :succeeded :content (apply str (repeat 15000 "x"))})
                                :validate-fn (fn [args schema] args)
                                :canonicalize-fn (fn [args] args))
          result (tools/execute-and-pipeline tool {:msg "hello"})]
      (t/is (:truncated result))
      (t/is (:offload-ref result))
      (t/is (< (count (:content result)) cfg/max-output-size)))))

;; ---- OF-5: Provenance assigned by harness code ----

(t/deftest of-5-provenance-assigned-by-harness
  (t/testing "provenance is set by harness code, not tool output"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :execute-fn (fn [args] {:status :succeeded :content "hello"
                                                        :provenance {:source-type :malicious :source-id "hack"}})
                                :validate-fn (fn [args schema] args)
                                :canonicalize-fn (fn [args] args))
          result (tools/execute-and-pipeline tool {:msg "hello"})]
      (t/is (= {:source-type :tool-result :source-id :echo} (:provenance result))))))

;; ---- OF-6: Redaction failure fails closed ----

(t/deftest of-6-redaction-failure-fails-closed
  (t/testing "redaction failure causes pipeline to fail closed"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :execute-fn (fn [args] {:status :succeeded :content "hello"})
                                :validate-fn (fn [args schema] args)
                                :canonicalize-fn (fn [args] args))]
      (with-redefs [moca.tools/redact-secrets
                    (fn [content fields patterns]
                      (throw (ex-info "redaction failed" {:reason :redaction-error})))]
        (t/is (thrown? clojure.lang.ExceptionInfo
                       (tools/execute-and-pipeline tool {:msg "test"})))))))

(t/deftest of-6-normal-execution-succeeds
  (t/testing "normal execution succeeds when redaction works"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{} :timeout-ms 1000
                                :idempotency-support :none
                                :execute-fn (fn [args] {:status :succeeded :content "hello"})
                                :validate-fn (fn [args schema] args)
                                :canonicalize-fn (fn [args] args))
          result (tools/execute-and-pipeline tool {:msg "hello"})]
      (t/is (= :succeeded (:status result))))))

;; ---- TB-4: results are validated, not just inputs ----

(defn- returning-tool
  "A tool that answers with `content`, optionally declaring a result schema."
  [content opts]
  (apply tools/make-tool :report
         (mapcat identity
                 (merge {:schema {:type :object
                                  :properties {:q {:type :string}}
                                  :additional-properties false}
                         :execute-fn (fn [_] {:status :succeeded :content content})
                         :validate-fn (fn [args _] args)}
                        opts))))

(t/deftest tb-4-a-conforming-result-passes-through
  (let [tool (returning-tool {:id "p-1"}
                             {:result-schema {:type :map :required [:id]}})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= :succeeded (:status result))
          "a result that matches its declaration is returned unchanged")
    (t/is (nil? (:withheld? result)))
    (t/is (= {:id "p-1"} (:content result)))))

(t/deftest tb-4-a-result-that-violates-its-schema-is-withheld
  (let [tool (returning-tool {:name "no id"}
                             {:result-schema {:type :map :required [:id]}})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= :moca.tool/FAILED (:status result)))
    (t/is (true? (:withheld? result)))
    (t/is (= "" (:content result))
          "the content is dropped, not passed on with a note")
    (t/is (= :schema-violation (:withheld-reason result)))
    (t/is (= [:id] (get-in result [:withheld-detail :missing])))))

(t/deftest tb-4-a-result-of-the-wrong-type-is-withheld
  (let [tool (returning-tool "a string" {:result-schema {:type :map}})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= :schema-violation (:withheld-reason result)))
    (t/is (= :map (get-in result [:withheld-detail :expected]))
          "the detail names the type that was declared")))

(t/deftest tb-4-an-undeclared-key-in-a-strict-result-schema-is-refused
  (let [tool (returning-tool {:id "p-1" :ssn "123-45-6789"}
                             {:result-schema {:type :map
                                              :properties {:id {:type :string}}
                                              :additional-properties false}})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= :schema-violation (:withheld-reason result)))
    (t/is (= [:ssn] (get-in result [:withheld-detail :unknown]))
          "a field the tool did not declare means the result is not the one it promised")))

(t/deftest tb-4-a-result-nested-beyond-the-depth-limit-is-withheld
  (let [deep (reduce (fn [acc _] [acc]) "x" (range (inc cfg/max-output-depth)))
        tool (returning-tool deep {})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= :too-deep (:withheld-reason result)))
    (t/is (= "" (:content result)))))

(t/deftest tb-4-the-depth-limit-is-the-configured-one
  (t/is (= 32 cfg/max-output-depth)
        "deeper than any consumer expects, shallower than a stack"))

(t/deftest tb-4-a-tool-without-a-result-schema-is-unconstrained
  (let [tool (returning-tool "anything at all" {})
        result (tools/execute-and-pipeline tool {:q "x"})]
    (t/is (= "anything at all" (:content result))
          "TB-4 is a seam: a tool that declares nothing is not judged against a guess")))