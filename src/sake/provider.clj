(ns sake.provider
  "Provider adapter for LLM inference via NVIDIA or DeepSeek API (§DP-5 context providers).

   Wraps nvidia/nvidia/nemotron-3.5-super-vl-120b-a12b through the NVIDIA
   integrate API endpoint, or deepseek-chat through the DeepSeek API.
   Takes a serialized request string, returns the model's response text.
   Used for adversarial evals like #63."
  (:require [clojure.string :as str]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]))

(def ^:private nvidia-model-name "nvidia/nemotron-3.5-super-vl-120b-a12b")
(def ^:private nvidia-api-url "https://integrate.api.nvidia.com/v1/chat/completions")
(def ^:private deepseek-model-name "deepseek-chat")
(def ^:private deepseek-api-url "https://api.deepseek.com/v1/chat/completions")
(def ^:private max-retries 1)
(def ^:private curl-connect-timeout-ms 5000)
(def ^:private curl-max-time-ms 15000)

(defn- nvidia-api-key []
  (or (System/getenv "NVIDIA_API_KEY")
      (throw (ex-info "NVIDIA_API_KEY not set" {}))))

(defn- deepseek-api-key []
  (or (System/getenv "DEEPSEEK_API_KEY")
      (throw (ex-info "DEEPSEEK_API_KEY not set" {}))))

(defn- json-escape [s]
  (-> s
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\n" "\\n")
      (str/replace "\r" "\\r")
      (str/replace "\t" "\\t")))

(defn- build-payload [model prompt]
  (str "{\"model\":\"" model "\","
       "\"messages\":[{\"role\":\"user\",\"content\":\"" (json-escape prompt) "\"}],"
       "\"temperature\":0.0,\"max_tokens\":512}"))

(defn- http-post [api-key url payload]
  (let [payload-file (io/file (System/getProperty "java.io.tmpdir")
                              (str "sake-payload-" (java.util.UUID/randomUUID) ".json"))
        header-file (io/file (System/getProperty "java.io.tmpdir")
                             (str "sake-headers-" (java.util.UUID/randomUUID) ".txt"))]
    (try
      (spit payload-file payload)
      (let [cmd (str "curl -s --connect-timeout " (/ curl-connect-timeout-ms 1000)
                     " --max-time " (/ curl-max-time-ms 1000)
                     " -D " header-file
                     " -X POST " url
                     " -H \"Content-Type: application/json\""
                     " -H \"Authorization: Bearer " api-key "\""
                     " --data-binary @" payload-file)
            result (sh/sh "bash" "-c" cmd)
            {:keys [exit out err]} result
            body (or out "")]
        (if (= exit 0)
          (assoc result :headers (when (.exists header-file)
                                   (slurp header-file)))
          result))
      (finally
        (when (.exists payload-file)
          (.delete payload-file))
        (when (.exists header-file)
          (.delete header-file))))))

(defn- rate-limited? [body]
  (re-find #"429|Too Many Requests" body))

(defn- content-blocked? [body]
  (re-find #"content safety screening|blocked" body))

(defn- retry-after-seconds [headers]
  (if headers
    (let [m (re-find #"(?i)retry-after:\s*(\d+)" headers)]
      (if m (Integer/parseInt (second m)) 30))
    30))

(defn- http-post-with-retry [api-key url payload]
  (loop [retries max-retries]
    (let [result (http-post api-key url payload)
          {:keys [exit out err headers]} result
          body (or out "")]
      (if (and (not= exit 0)
               (rate-limited? body)
               (> retries 0))
        (do
          (Thread/sleep (* 1000 (retry-after-seconds headers)))
          (recur (dec retries)))
        result))))

(defn- extract-response [shell-result]
  (let [{:keys [exit out err]} shell-result
        body (or out "")]
    (if (= exit 0)
      (let [m (re-find #"\"content\":\"([^\"]*(?:\\.[^\"]*)*)\"" body)]
        (if m
          (let [raw (second m)
                unescaped (-> raw
                              (str/replace "\\\"" "\"")
                              (str/replace "\\\\" "\\"))]
            unescaped)
          (throw (ex-info (str "No content in response: " body) {}))))
      (throw (ex-info (str "API error: " (or err body)) {})))))

(defn complete [prompt]
  "Send `prompt` to the NVIDIA model and return the response text string."
  (let [payload (build-payload nvidia-model-name prompt)
        response (http-post-with-retry (nvidia-api-key)
                                       nvidia-api-url
                                       payload)]
    (extract-response response)))

(defn complete-with-system [system-prompt user-prompt]
  "Send a system+user prompt pair to the model and return response text."
  (let [esc-sys (json-escape system-prompt)
        esc-user (json-escape user-prompt)
        payload (str "{\"model\":\"" nvidia-model-name "\","
                     "\"messages\":[{\"role\":\"system\",\"content\":\"" esc-sys "\"},"
                     "{\"role\":\"user\",\"content\":\"" esc-user "\"}],"
                     "\"temperature\":0.0,\"max_tokens\":512}")
        response (http-post-with-retry (nvidia-api-key)
                                       nvidia-api-url
                                       payload)]
    (extract-response response)))

(defn complete-with-delay [prompt delay-ms]
  "Send `prompt` to the NVIDIA model, then sleep `delay-ms` to space calls
   and avoid rate limits. Returns the response text."
  (let [response (complete prompt)]
    (Thread/sleep delay-ms)
    response))

(defn complete-deepseek [prompt]
  "Send `prompt` to the DeepSeek model and return the response text string."
  (println "\n[LLM] calling deepseek-chat (15s timeout)...")
  (let [payload (build-payload deepseek-model-name prompt)
        response (http-post-with-retry (deepseek-api-key)
                                       deepseek-api-url
                                       payload)]
    (extract-response response)))

(defn complete-deepseek-with-system [system-prompt user-prompt]
  "Send a system+user prompt pair to DeepSeek and return response text."
  (let [esc-sys (json-escape system-prompt)
        esc-user (json-escape user-prompt)
        payload (str "{\"model\":\"" deepseek-model-name "\","
                     "\"messages\":[{\"role\":\"system\",\"content\":\"" esc-sys "\"},"
                     "{\"role\":\"user\",\"content\":\"" esc-user "\"}],"
                     "\"temperature\":0.0,\"max_tokens\":512}")
        response (http-post-with-retry (deepseek-api-key)
                                       deepseek-api-url
                                       payload)]
    (extract-response response)))

(defn complete-deepseek-with-delay [prompt delay-ms]
  "Send `prompt` to DeepSeek, then sleep `delay-ms` to space calls
   and avoid rate limits. Returns the response text."
  (let [response (complete-deepseek prompt)]
    (Thread/sleep delay-ms)
    response))
