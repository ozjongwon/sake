(ns sake.provider-test
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [sake.provider :as provider]))

(defn- error-message
  [shell-result]
  (try
    (#'provider/extract-response shell-result)
    (catch clojure.lang.ExceptionInfo e
      (.getMessage e))))

(t/deftest failed-curl-without-output-reports-exit-code
  (let [message (error-message {:exit 28 :out "" :err ""})]
    (t/is (str/includes? message "curl exit 28"))
    (t/is (not= "API error: " message))))

(t/deftest failed-curl-preserves-response-body-when-stderr-is-empty
  (let [message (error-message {:exit 429 :out "rate limited" :err ""})]
    (t/is (str/includes? message "curl exit 429"))
    (t/is (str/includes? message "rate limited"))))

(t/deftest failed-curl-preserves-stderr-and-body
  (let [message (error-message {:exit 56 :out "provider detail" :err "curl: (56) receive failure"})]
    (t/is (str/includes? message "curl exit 56"))
    (t/is (str/includes? message "curl: (56) receive failure"))
    (t/is (str/includes? message "provider detail"))))

(t/deftest successful-response-content-is-unchanged
  (t/is (= "FINAL: ok"
           (#'provider/extract-response
            {:exit 0
             :out "{\"choices\":[{\"message\":{\"content\":\"FINAL: ok\"}}]}"
             :err ""}))))

(def reasoning-length-body
  "{\"choices\":[{\"message\":{\"content\":null,\"reasoning_content\":\"thinking about the answer\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":38,\"completion_tokens\":512,\"total_tokens\":550,\"completion_tokens_details\":{\"reasoning_tokens\":512}}}")

(t/deftest nil-content-with-length-fails-closed
  (t/testing "reasoning-only length truncation is not returned as nil"
    (let [message (error-message {:exit 0 :out reasoning-length-body :err ""})]
      (t/is (str/includes? message "completion budget exhausted"))
      (t/is (str/includes? message "finish_reason: length"))
      (t/is (str/includes? message "reasoning_tokens: 512"))
      (t/is (str/includes? message "thinking about the answer")))))

(t/deftest nil-content-without-length-fails-closed
  (t/testing "a message without content is a provider diagnostic, not nil"
    (let [message (error-message
                   {:exit 0
                    :out "{\"choices\":[{\"message\":{\"refusal\":null}}]}"
                    :err ""})]
      (t/is (str/includes? message "provider returned no content"))
      (t/is (str/includes? message "message keys: [")))))

(t/deftest blank-content-fails-closed
  (t/testing "blank content is treated like missing content"
    (let [message (error-message
                   {:exit 0
                    :out "{\"choices\":[{\"message\":{\"content\":\"   \"},\"finish_reason\":\"stop\"}]}"
                    :err ""})]
      (t/is (str/includes? message "provider returned no content")))))

(t/deftest missing-choices-fails-closed
  (t/testing "a successful body without choices is not silently empty"
    (let [message (error-message {:exit 0 :out "{}" :err ""})]
      (t/is (str/includes? message "provider returned no content")))))
