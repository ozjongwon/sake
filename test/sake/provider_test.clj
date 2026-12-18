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
