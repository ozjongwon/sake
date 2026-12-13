(ns sake.example.coding-host
  "Example coding agent host: wires SAKE seams and runs the process-turn
   loop interactively. Uses DeepSeek as the LLM provider (§Q5: DeepSeek works
   cleanly at 30s spacing; NVIDIA is rate-limited/content-safety-blocked)."
  (:require [clojure.string :as str]
            [sake.context-manager :as cm]
            [sake.core-loop :as core-loop]
            [sake.dispatcher :as dispatcher]
            [sake.guardrails :as guardrails]
            [sake.provider :as provider]
            [sake.run :as run]
            [sake.types :as types]
            [sake.coding.pack :as coding]))

;; ---- Default config ----

(def default-config
  {:max-iterations 10
   :max-consecutive-violations 3
   :max-consecutive-errors 3
   :window-chars 12000
   :max-llm-calls 5})

;; ---- Initial run state ----

(defn initial-rs
  "Build a fresh RunState for a coding agent run."
  [run-id principal tenant]
  (types/run-state
   :run-id run-id
   :principal principal
   :tenant tenant
   :mode :sake.mode/EDIT
   :status :sake.run/RUNNING
   :iteration 0))

;; ---- Dispatcher pipeline ----

(defn- make-pipeline
  "Build a dispatcher pipeline for the coding pack's tools."
  [tools-by-name]
  (let [ledger (dispatcher/new-ledger)]
    {:ledger ledger
     :validate (fn [call]
                 (let [tool (get tools-by-name (:tool call))]
                   (when-not tool
                     (throw (ex-info (str "unknown tool: " (:tool call))
                                     {:tool (:tool call)})))
                   call))
     :guardrail (fn [_]
                  {:action :sake.guardrail/ALLOW})
     :authorize (fn [call ctx]
                  (let [tool (get tools-by-name (:tool call))
                        risk (when tool (:risk tool))]
                    (guardrails/authorize risk :sake.mode/EDIT call
                                          (vec (:items (cm/build-context
                                                        {:items ctx})))
                                          :sensitivity-level :sake.sensitivity/INTERNAL)))
     :execute (fn [call]
                (let [tool (get tools-by-name (:tool call))
                      args   (:args call)
                      req    (:required (:schema tool))]
                  (cond
                    (not (map? args))
                    {:status :sake.tool/FAILED
                     :content (str "invalid args: expected a map, got "
                                   (pr-str args))
                     :sensitivity :sake.sensitivity/INTERNAL
                     :trust :sake.trust/UNTRUSTED}

                    (seq (remove #(contains? args %) req))
                    {:status :sake.tool/FAILED
                     :content (str "missing required args: "
                                   (pr-str (remove #(contains? args %) req)))
                     :sensitivity :sake.sensitivity/INTERNAL
                     :trust :sake.trust/UNTRUSTED}

                    :else ((:execute-fn tool) args))))
     :interceptors []
     :view {}
     :audit-fields {:run-id "run-1"
                    :principal "alice"
                    :tenant "t1"
                    :policy-version "pv-1"
                    :pack-set-digests ["sake.coding"]}}))

;; ---- Seam implementations ----

(defn- build-request
  "Serialize the current context plus available tool definitions into an LLM
   prompt string. The model responds with FINAL: or CALL: (§persona)."
  [ctx rs]
  (let [ctx-map (cm/build-context {:items ctx
                                   :run-id (:run-id rs)
                                   :tail-state {}})
        request (cm/serialize-request ctx-map)
        tools-str (str/join "\n"
                            (map (fn [t]
                                   (str "- " (:name t)
                                        " (" (:risk t) "): "
                                        (pr-str (:schema t))))
                                 (coding/tools)))]
    (str request
         "\n\nAvailable tools:\n"
         tools-str
         "\n\nRespond with FINAL: <answer> or CALL: <tool-name> <json-args>.")))

(defn- read-json-value [v]
  (cond
    (str/starts-with? v "\"") (-> v
                                  (str/replace #"^\"" "")
                                  (str/replace #"\"$" "")
                                  (str/replace #"\\\"" "\""))
    (re-matches #"-?\d+" v) (Integer/parseInt v)
    (= v "true") true
    (= v "false") false
    (= v "null") nil
    :else v))

(defn- read-json-args
  "Minimal JSON object reader for simple string/number values.
   Handles {\"key\": \"value\", \"key2\": 42} style args. Returns nil on
   parse failure so the caller can reject the call."
  [s]
  (try
    (let [inner (-> s
                    (str/replace #"^\s*\{\s*" "")
                    (str/replace #"\s*\}\s*$" ""))]
      (when (str/blank? inner)
        {})
      (reduce (fn [m pair]
                (let [[k v] (str/split pair #":" 2)]
                  (when (and k v)
                    (assoc m (keyword (-> k
                                          (str/trim)
                                          (str/replace #"\"" "")))
                           (read-json-value (str/trim v))))))
              {}
              (str/split inner #",")))
    (catch Exception _
      nil)))

(defn parse-llm-response
  "Parse the LLM's string response into a FINAL_ANSWER or TOOL_CALL map.
   
   Expected formats:
     FINAL: <answer text>
     CALL: coding.<tool-name> <json-args>"
  [response-str]
  (let [s (str/trim response-str)]
    (cond
      (str/starts-with? s "FINAL:")
      {:kind :sake.response/FINAL_ANSWER
       :answer (str/trim (str/replace s #"^FINAL:\s*" ""))}

      (str/starts-with? s "CALL:")
      (let [[_ tool-name args-str] (re-find #"^CALL:\s*(\S+)\s*(.*)$" s)]
        {:kind :sake.response/TOOL_CALL
         :call {:id (str "call-" (java.util.UUID/randomUUID))
                :tool (str/replace tool-name #"^coding\." "")
                :args (when (and args-str (not (str/blank? args-str)))
                        (read-json-args args-str))
                :risk :sake.tool/WRITE}})

      :else
      {:kind :sake.response/FINAL_ANSWER
       :answer s})))

(defn- llm-call
  "Send the serialized request to DeepSeek and parse the response."
  [request]
  (println "\n[LLM] calling deepseek-chat (15s timeout)...")
  (let [response-str (provider/complete-deepseek request)]
    (parse-llm-response response-str)))

(defn- dispatch-call
  "Dispatch a tool call through the SAKE dispatcher pipeline."
  [ctx rs call]
  (let [pipeline (make-pipeline (into {} (map (fn [t] [(:name t) t]) (coding/tools))))]
    (dispatcher/dispatch call ctx rs pipeline)))

(defn- append-result
  "Append a tool result as a new UNTRUSTED context item."
  [ctx result]
  (conj ctx (cm/make-context-item
             {:id (str "result-" (java.util.UUID/randomUUID))
              :role :tool
              :content (:content result)
              :trust :sake.trust/UNTRUSTED
              :taint-sources #{}
              :provenance {:source-type :tool-result
                           :source-id (:source-id (:provenance result))}
              :sensitivity (:sensitivity result)})))

;; ---- Interactive Ask handling ----

(defn- handle-ask
  "When the dispatcher returns ASKED, prompt the user via stdin for approval.
   Returns {:ok? true, :rs updated-rs} or {:ok? false, :rs updated-rs}."
  [_ctx _rs result]
  (println "\n--- APPROVAL REQUIRED ---")
  (println "Call: " (:call result))
  (println "Reason: " (:reason result))
  (print "Approve? (y/n): ")
  (flush)
  (let [answer (str/trim (read-line))]
    (if (= (str/lower-case answer) "y")
      {:ok? true
       :rs (run/transition _rs :sake.run/PAUSED_APPROVAL)}
      {:ok? false
       :rs (run/transition _rs :sake.run/STOPPED)})))

;; ---- Main run loop ----

(defn run-agent
  "Run the coding agent until a terminal state or an ASK pause is reached.
   Returns [result rs ctx]:
     - result: :sake.loop/ASKED (paused for approval), :sake.loop/DENIED,
       :sake.loop/REJECTED, :sake.loop/BLOCKED, or a final answer string.
     - rs: final RunState.
     - ctx: accumulated context (for multi-turn continuation).
   On ASK, returns immediately — the caller decides whether to continue.
   Safety: stops after :max-llm-calls process-turn calls to prevent
   infinite loops when the LLM keeps returning tool calls."
  [initial-items run-id principal tenant & {:keys [config]
                                            :or {config default-config}}]
  (let [rs (initial-rs run-id principal tenant)
        seams {:build-request build-request
               :llm-call llm-call
               :dispatch-call dispatch-call
               :append-result append-result
               :compact (fn [_1 _2 _3] _1)
               :summarize (fn [_1 _2] "")
               :memory-store nil}
        max-calls (or (:max-llm-calls config) 5)]
    (loop [ctx (vec initial-items)
           rs rs
           calls 0]
      (if (>= calls max-calls)
        [:max-calls-reached rs ctx]
        (let [{:keys [ctx rs result stopped?]}
              (core-loop/process-turn ctx rs config seams)]
          (if stopped?
            [result rs ctx]
            (case result
              :sake.loop/ASKED
              (let [ask-result (handle-ask ctx rs result)]
                (if (:ok? ask-result)
                  [result (:rs ask-result) ctx]   ; RETURN — paused, caller decides next
                  [result (:rs ask-result) ctx])) ; denied — return, caller decides
              :sake.loop/DENIED
              (do
                (println "agent> Call denied by policy.")
                (recur ctx rs (inc calls)))
              :sake.loop/REJECTED
              (do
                (println "agent> Call rejected: invalid.")
                (recur ctx rs (inc calls)))
              :sake.loop/BLOCKED
              (do
                (println "agent> Call blocked.")
                (recur ctx rs (inc calls)))
              (recur ctx rs (inc calls)))))))))

;; ---- Public API ----

(declare interactive-main)

(defn -main
  "Entry point for the coding agent.
   
   Single-shot (with prompt arg):
     clojure -M:test -m sake.example.coding-host \"<prompt>\"
   
   Interactive multi-turn (no args):
     clojure -M:test -m sake.example.coding-host"
  [& args]
  (if-let [prompt (first args)]
    (let [initial-item (cm/make-context-item
                        {:id "user-1"
                         :role :user
                         :content prompt
                         :trust :sake.trust/USER
                         :taint-sources #{}
                         :provenance {:source-type :user-input}
                         :sensitivity :sake.sensitivity/INTERNAL})
          [result _final-rs _ctx] (run-agent [initial-item]
                                             "coding-run-1"
                                             "user"
                                             "default")]
      (println "\n=== RUN COMPLETE ===")
      (println "Status: completed")
      (println "agent> " result)
      (System/exit 0))
    (interactive-main)))

(defn interactive-main
  "Interactive multi-turn loop: read user prompt, run agent, print result, repeat.
   Context accumulates across turns so the agent remembers prior tool results.
   When run-agent returns :sake.loop/ASKED (paused for approval), the loop
   prints a message and waits for the next user input."
  []
  (println "SAKE Coding Agent — Interactive Mode")
  (println "Type your request, or 'quit' / 'exit' / Ctrl-D to stop.")
  (println "---")
  (loop [ctx []
         run-id (str "interactive-" (java.util.UUID/randomUUID))]
    (print "\nyou> ")
    (flush)
    (let [user-input (read-line)]
      (if (or (nil? user-input)
              (#{"" "quit" "exit"} (str/lower-case (str/trim user-input))))
        (do (println "agent> Goodbye.") (System/exit 0))
        (let [item (cm/make-context-item
                    {:id (str "user-" (java.util.UUID/randomUUID))
                     :role :user
                     :content user-input
                     :trust :sake.trust/USER
                     :taint-sources #{}
                     :provenance {:source-type :user-input}
                     :sensitivity :sake.sensitivity/INTERNAL})
              new-ctx (conj ctx item)
              [result _rs new-ctx] (run-agent new-ctx
                                              run-id
                                              "user"
                                              "default")]
          (println "\nagent> " result)
          (cond
            (= result :sake.loop/ASKED)
            (println "agent> (run paused — type your next message to continue)")
            (= result :max-calls-reached)
            (println "agent> (max LLM calls reached — type your next message to continue)")
            :else nil)
          (recur new-ctx run-id))))))
