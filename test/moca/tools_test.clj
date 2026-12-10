(ns moca.tools-test
  (:require [clojure.test :as t]
            [moca.tools :as tools]
            [clojure.string :as str]))

(t/deftest tl-1-tool-declaration
  (t/testing "TL-1: tool declares schema, risk, scopes, timeout, idempotency"
    (let [tool (tools/make-tool :read-file
                                :schema {:type :object :properties {:path {:type :string}}}
                                :risk :moca.tool/READ_ONLY
                                :scopes #{:fs:read}
                                :timeout-ms 5000
                                :idempotency-support :none)]
      (t/is (= :moca.tool/READ_ONLY (:risk tool)))
      (t/is (= #{:fs:read} (:scopes tool)))
      (t/is (= 5000 (:timeout-ms tool)))
      (t/is (= :none (:idempotency-support tool))))))

(t/deftest tl-2-output-untrusted-by-default
  (t/testing "TL-2: tool output is UNTRUSTED by default"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{}:timeout-ms 1000 :idempotency-support :none)
          result (tools/tool-execute tool {:msg "hello"})]
      (t/is (= :moca.trust/UNTRUSTED (:trust result))))))

(t/deftest tb-1-strict-schema-rejects-unknown-fields
  (t/testing "TB-1: strict schema validation rejects unknown fields"
    (let [tool (tools/make-tool :read-file
                                :schema {:type :object :properties {:path {:type :string}}
                                         :additional-properties false}
                                :risk :moca.tool/READ_ONLY
                                :scopes #{:fs:read} :timeout-ms 1000
                                :idempotency-support :none)]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (tools/tool-validate tool {:path "/tmp/x" :unknown-field "bad"}))))))

(t/deftest tb-2-canonicalize-before-authorization
  (t/testing "TB-2: paths are canonicalized before authorization"
    (let [tool (tools/file-tool :read-file
                                :schema {:type :object :properties {:path {:type :string}}}
                                :risk :moca.tool/READ_ONLY
                                :scopes #{:fs:read} :timeout-ms 1000
                                :idempotency-support :none)
          canonical (tools/tool-canonicalize tool {:path "/tmp/../etc/passwd"})]
      (t/is (not (str/includes? (:path canonical) ".."))))))

(t/deftest of-1-output-pipeline-order
  (t/testing "OF-1: output pipeline validate → redact → scan → label → cap/offload"
    (let [pipeline (tools/output-pipeline)]
      (t/is (= [:validate :redact :scan :label :cap] pipeline)))))

(t/deftest of-2-only-redacted-content-persisted
  (t/testing "OF-2: only redacted content is persisted to context"
    (let [tool (tools/make-tool :echo :schema {} :risk :moca.tool/READ_ONLY
                                :scopes #{}:timeout-ms 1000 :idempotency-support :none)
          result (tools/execute-and-pipeline tool {:msg "secret: sk-12345678901234567890"})]
      (t/is (not (str/includes? (:content result) "sk-12345"))))))
