(ns sake.example.coding-host-test
  (:require [clojure.test :as t]
            [sake.example.coding-host :as host]))

;; ---- Helpers ----

(defn t-is [actual expected]
  (t/is (= expected actual)))

;; ---- parse-llm-response ----

(t/deftest parse-final-answer
  (t/testing "FINAL: prefix produces FINAL_ANSWER kind"
    (let [result (host/parse-llm-response "FINAL: The answer is 42")]
      (t-is (:kind result) :sake.response/FINAL_ANSWER)
      (t-is (:answer result) "The answer is 42"))))

(t/deftest parse-final-answer-whitespace
  (t/testing "FINAL: with extra whitespace is trimmed"
    (let [result (host/parse-llm-response "  FINAL:   hello world  ")]
      (t-is (:kind result) :sake.response/FINAL_ANSWER)
      (t-is (:answer result) "hello world"))))

(t/deftest parse-tool-call
  (t/testing "CALL: prefix produces TOOL_CALL kind"
    (let [result (host/parse-llm-response "CALL: coding.read_file {\"path\": \"src/main.clj\"}")]
      (t-is (:kind result) :sake.response/TOOL_CALL)
      (t-is (:tool (:call result)) "read_file")
      (t-is (:args (:call result)) {:path "src/main.clj"}))))

(t/deftest parse-tool-call-multi-line-args
  (t/testing "CALL: with JSON args on a new line parses args correctly"
    (let [result (host/parse-llm-response "CALL: coding.write_file\n{\"path\": \"hello.py\"}")]
      (t-is (:kind result) :sake.response/TOOL_CALL)
      (t-is (:tool (:call result)) "write_file")
      (t-is (:args (:call result)) {:path "hello.py"}))))

(t/deftest parse-tool-call-no-args
  (t/testing "CALL: without args produces nil args"
    (let [result (host/parse-llm-response "CALL: coding.list_dir")]
      (t-is (:kind result) :sake.response/TOOL_CALL)
      (t-is (:tool (:call result)) "list_dir")
      (t-is (:args (:call result)) nil))))

(t/deftest parse-unknown-response-is-final
  (t/testing "non-FINAL/CALL response is treated as FINAL_ANSWER"
    (let [result (host/parse-llm-response "some random text")]
      (t-is (:kind result) :sake.response/FINAL_ANSWER)
      (t-is (:answer result) "some random text"))))

;; ---- initial-rs ----

(t/deftest initial-rs-has-running-status
  (t/testing "initial RunState starts RUNNING"
    (let [rs (host/initial-rs "run-1" "alice" "t1")]
      (t-is (:status rs) :sake.run/RUNNING)
      (t-is (:run-id rs) "run-1")
      (t-is (:principal rs) "alice")
      (t-is (:tenant rs) "t1")
      (t-is (:iteration rs) 0))))

(t/deftest initial-rs-is-edit-mode
  (t/testing "initial RunState is EDIT mode"
    (let [rs (host/initial-rs "run-1" "alice" "t1")]
      (t-is (:mode rs) :sake.mode/EDIT))))
