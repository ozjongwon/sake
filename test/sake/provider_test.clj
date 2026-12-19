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

(t/deftest diagnostic-body-is-concise
  (t/testing "provider diagnostics truncate long response bodies"
    (let [body (str "{\"choices\":[{\"message\":{\"content\":null,\"reasoning_content\":\""
                    (apply str (repeat 3000 "x"))
                    "\"},\"finish_reason\":\"stop\"}]}")
          message (error-message {:exit 0 :out body :err ""})]
      (t/is (str/includes? message "body: "))
      (t/is (str/includes? message "…"))
      (t/is (< (count message) 1000)))))

(t/deftest default-completion-budget-supports-reasoning
  (t/testing "the default max_tokens leaves room after reasoning tokens"
    (with-redefs [provider/env-max-tokens (constantly nil)]
      (let [payload (#'provider/build-payload "test-model" "write code")]
        (t/is (str/includes? payload "\"max_tokens\":2048"))))))

(t/deftest env-max-tokens-overrides-default
  (t/testing "SAKE_MAX_TOKENS overrides the reasoning-safe default"
    (with-redefs [provider/env-max-tokens (constantly "4096")]
      (t/is (= 4096 (#'provider/completion-max-tokens))))))

(t/deftest invalid-env-max-tokens-fails-fast
  (t/testing "blank or non-numeric SAKE_MAX_TOKENS does not silently fall back"
    (with-redefs [provider/env-max-tokens (constantly "   ")]
      (t/is (thrown? NumberFormatException
                     (#'provider/completion-max-tokens))))
    (with-redefs [provider/env-max-tokens (constantly "many")]
      (t/is (thrown? NumberFormatException
                     (#'provider/completion-max-tokens))))))

(t/deftest build-payload-uses-configured-budget
  (t/testing "payload uses the configured completion budget"
    (with-redefs [provider/completion-max-tokens (constantly 4096)]
      (let [payload (#'provider/build-payload "test-model" "write code")]
        (t/is (str/includes? payload "\"max_tokens\":4096"))))))

(t/deftest default-http-timeout-supports-reasoning-completions
  (t/testing "the default HTTP timeout is longer than the old 15s curl limit"
    (with-redefs [provider/env-http-timeout-ms (constantly nil)]
      (t/is (= 60000 (#'provider/http-timeout-ms))))))

(t/deftest env-http-timeout-overrides-default
  (t/testing "SAKE_HTTP_TIMEOUT_MS overrides the default"
    (with-redefs [provider/env-http-timeout-ms (constantly "90000")]
      (t/is (= 90000 (#'provider/http-timeout-ms))))))

(t/deftest invalid-env-http-timeout-fails-fast
  (t/testing "blank or non-numeric SAKE_HTTP_TIMEOUT_MS does not silently fall back"
    (with-redefs [provider/env-http-timeout-ms (constantly "   ")]
      (t/is (thrown? NumberFormatException
                     (#'provider/http-timeout-ms))))
    (with-redefs [provider/env-http-timeout-ms (constantly "slow")]
      (t/is (thrown? NumberFormatException
                     (#'provider/http-timeout-ms))))))

(t/deftest nvidia-payload-disables-thinking
  (t/testing "NVIDIA reasoning template does not consume the content budget"
    (with-redefs [provider/env-max-tokens (constantly nil)]
      (let [payload (#'provider/build-payload
                     "nvidia/nemotron-3.5-super-vl-120b-a12b" "write code")]
        (t/is (str/includes? payload "\"chat_template_kwargs\":{\"enable_thinking\":false}"))))))

(t/deftest deepseek-payload-omits-nvidia-thinking-flag
  (t/testing "DeepSeek does not receive the NVIDIA chat-template switch"
    (with-redefs [provider/env-max-tokens (constantly nil)]
      (let [payload (#'provider/build-payload "deepseek-chat" "write code")]
        (t/is (not (str/includes? payload "chat_template_kwargs")))
        (t/is (str/includes? payload "\"max_tokens\":2048"))))))
