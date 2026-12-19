(ns sake.provider
  "Provider adapter for LLM inference via NVIDIA or DeepSeek API (§DP-5 context providers).

   Wraps nvidia/nvidia/nemotron-3.5-super-vl-120b-a12b through the NVIDIA
   integrate API endpoint, or deepseek-chat through the DeepSeek API.
   Takes a serialized request string, returns the model's response text.
   Used for adversarial evals like #63."
  (:require [clojure.string :as str]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]))

(def ^:private nvidia-model-name "nvidia/nemotron-3.5-super-vl-120b-a12b")
(def ^:private nvidia-api-url "https://integrate.api.nvidia.com/v1/chat/completions")
(def ^:private deepseek-model-name "deepseek-chat")
(def ^:private deepseek-api-url "https://api.deepseek.com/v1/chat/completions")
(def ^:private max-retries 1)
(def ^:private curl-connect-timeout-ms 5000)
(def ^:private default-curl-max-time-ms 60000)
(def ^:private default-max-completion-tokens 2048)

(defn env-http-timeout-ms
  "Read the optional SAKE_HTTP_TIMEOUT_MS environment override (#8)."
  []
  (System/getenv "SAKE_HTTP_TIMEOUT_MS"))

(defn http-timeout-ms
  "Return the total HTTP timeout. Reasoning completions can exceed the old
   15-second limit; an explicitly configured blank/invalid value fails fast."
  []
  (let [raw (env-http-timeout-ms)]
    (if (nil? raw)
      default-curl-max-time-ms
      (Integer/parseInt (str/trim raw)))))

(defn env-max-tokens
  "Read the optional SAKE_MAX_TOKENS environment override (#8)."
  []
  (System/getenv "SAKE_MAX_TOKENS"))

(defn completion-max-tokens
  "Return the completion budget. The default leaves room for reasoning plus
   final content; an explicitly configured blank/invalid value fails fast."
  []
  (let [raw (env-max-tokens)]
    (if (nil? raw)
      default-max-completion-tokens
      (Integer/parseInt (str/trim raw)))))

(defn- nvidia-api-key []
  (or (System/getenv "NVIDIA_API_KEY")
      (throw (ex-info "NVIDIA_API_KEY not set" {}))))

(defn- deepseek-api-key []
  (or (System/getenv "DEEPSEEK_API_KEY")
      (throw (ex-info "DEEPSEEK_API_KEY not set" {}))))

(def ^:private enable-thinking
  "NVIDIA reasoning models can spend the entire completion budget on
   reasoning_content. MOCA consumes only final content, so disable thinking
   for the NVIDIA chat template (#8)."
  false)

(defn- request-payload
  "Build a chat-completions payload. Disabling thinking applies only to the
   NVIDIA model whose template supports it (#8)."
  [model messages]
  (cond-> {:model model
           :messages messages
           :temperature 0.0
           :max_tokens (completion-max-tokens)}
    (= model nvidia-model-name)
    (assoc :chat_template_kwargs {:enable_thinking enable-thinking})))

(defn- build-payload [model prompt]
  (json/write-str (request-payload model
                                   [{:role "user" :content prompt}])))

(defn- http-post [api-key url payload]
  (let [payload-file (io/file (System/getProperty "java.io.tmpdir")
                              (str "sake-payload-" (java.util.UUID/randomUUID) ".json"))
        header-file (io/file (System/getProperty "java.io.tmpdir")
                             (str "sake-headers-" (java.util.UUID/randomUUID) ".txt"))]
    (try
      (spit payload-file payload)
      (let [cmd (str "curl -s --connect-timeout " (/ curl-connect-timeout-ms 1000)
                     " --max-time " (/ (http-timeout-ms) 1000)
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

(def ^:private max-diagnostic-body-length 500)
(def ^:private secret-pattern
  #"(?i)(sk-[A-Za-z0-9_-]{8,}|Bearer\s+[A-Za-z0-9._-]+)")

(defn- redact-secrets [s]
  (str/replace s secret-pattern "[redacted]"))

(defn- diagnostic-body [body]
  (let [redacted (redact-secrets (or body ""))]
    (if (> (count redacted) max-diagnostic-body-length)
      (str (subs redacted 0 max-diagnostic-body-length) "…")
      redacted)))

(defn- usage-details
  "Summarize provider usage without dumping nested provider objects."
  [usage]
  (when (map? usage)
    (remove nil?
            [(when (contains? usage :prompt_tokens)
               (str "prompt_tokens: " (:prompt_tokens usage)))
             (when (contains? usage :completion_tokens)
               (str "completion_tokens: " (:completion_tokens usage)))
             (when (contains? usage :total_tokens)
               (str "total_tokens: " (:total_tokens usage)))
             (when-let [reasoning (get-in usage [:completion_tokens_details :reasoning_tokens])]
               (str "reasoning_tokens: " reasoning))])))

(defn- missing-content-error
  "Build a fail-closed error for a successful HTTP response without usable
   content. finish_reason=length means the completion budget was exhausted,
   not that the transport timed out (#7)."
  [parsed body]
  (let [choice  (first (:choices parsed))
        message (:message choice)
        finish  (:finish_reason choice)
        usage   (:usage parsed)
        length? (= "length" finish)
        base    (if length?
                  "LLM completion budget exhausted before content"
                  "LLM provider returned no content")
        details (cond-> [base]
                  finish (conj (str "finish_reason: " finish))
                  (map? usage) (into (usage-details usage))
                  (map? message) (conj (str "message keys: "
                                            (pr-str (vec (keys message)))))
                  true (conj (str "body: " (diagnostic-body body))))]
    (ex-info (str/join "; " details)
             {:type (if length?
                      :sake.provider/LENGTH_EXHAUSTED
                      :sake.provider/NO_CONTENT)
              :finish-reason finish
              :usage usage
              :body (diagnostic-body body)})))

(defn- extract-response [shell-result]
  (let [{:keys [exit out err]} shell-result
        body (or out "")]
    (if (= exit 0)
      (let [parsed   (json/read-str body :key-fn keyword)
            choices  (:choices parsed)
            message  (when (seq choices) (:message (first choices)))
            content  (:content message)]
        (if (and (string? content) (not (str/blank? content)))
          content
          (throw (missing-content-error parsed body))))
      (let [details (cond-> [(str "curl exit " exit)]
                      (not (str/blank? err)) (conj (str "stderr: " err))
                      (not (str/blank? body)) (conj (str "body: " body)))]
        (throw (ex-info (str "API error: " (str/join "; " details)) {}))))))

(defn complete [prompt]
  "Send `prompt` to the NVIDIA model and return the response text string."
  (let [payload (build-payload nvidia-model-name prompt)
        response (http-post-with-retry (nvidia-api-key)
                                       nvidia-api-url
                                       payload)]
    (extract-response response)))

(defn complete-with-system [system-prompt user-prompt]
  "Send a system+user prompt pair to the model and return response text."
  (let [payload (json/write-str
                 (request-payload
                  nvidia-model-name
                  [{:role "system" :content system-prompt}
                   {:role "user" :content user-prompt}]))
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
  (let [payload (json/write-str
                 (request-payload
                  deepseek-model-name
                  [{:role "system" :content system-prompt}
                   {:role "user" :content user-prompt}]))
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
