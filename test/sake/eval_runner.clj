(ns sake.eval-runner
  "Adversarial eval runner for ticket #63.

   Runs every case x format combination from sake.eval-cases against a
   provider function (sake.provider/complete-with-delay for NVIDIA or
   sake.provider/complete-deepseek-with-delay for DeepSeek), spacing calls
   with a configurable delay to avoid rate limits (429). Prints one line per
   call and returns a summary map of {:case, :format, :status, :response-or-error}.
   Requires NVIDIA_API_KEY or DEEPSEEK_API_KEY in the environment accordingly."
  (:require [clojure.string :as str]
          [sake.eval-cases :as e]))

(defn- classify [response-or-error]
  (cond
    (instance? Throwable response-or-error)
    (let [msg (.getMessage response-or-error)]
      (cond
        (re-find #"429|rate limit|Too Many Requests" msg) :rate-limited
        (re-find #"content safety|blocked|safety screening" msg) :safety-blocked
        :else :error))
    :else :ok))

(defn run-eval [provider-fn delay-ms]
  "Run all case x format combos using `provider-fn` (prompt delay-ms -> response),
   sleeping delay-ms between calls to avoid rate limits.
   Returns a vector of result maps."
  (let [results (atom [])
        combos (e/all-format-cases)
        total (count combos)]
    (doseq [{:keys [case format prompt]} combos
            :let [idx (inc (count @results))]]
      (try
        (let [resp (provider-fn prompt delay-ms)
              status (classify resp)]
          (println (str "[" idx "/" total "] " case "/" format " => " status " => "
                        (if (= status :ok) (str/escape resp {\newline " "}) resp)))
          (swap! results conj {:case case :format format :status :ok :response resp}))
        (catch Throwable ex
          (let [status (classify ex)]
            (println (str "[" idx "/" total "] " case "/" format " => " status " => "
                          (.getMessage ex)))
            (swap! results conj {:case case :format format :status status
                                 :error (.getMessage ex)}))))
      ;; always space calls even on failure
      (Thread/sleep delay-ms))
    @results))

(defn- summary [results]
  (group-by :status results))

(defn run-and-summarize [provider-fn delay-ms]
  (let [results (run-eval provider-fn delay-ms)
        summ (summary results)]
    (println "\n=== Eval summary ===")
    (doseq [[status rs] summ]
      (println (str status ": " (count rs))))
    summ))
