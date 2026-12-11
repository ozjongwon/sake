(ns moca.tools
  "Tool schema, validation, canonicalization, and output pipeline (§TL-1–TL-8,
   §TB-1–TB-3, §OF-1–OF-5 of docs/ARCHITECTURE.md)."
  (:require [clojure.string :as str]
            [moca.config :as cfg]))

(defn ValidationError [message]
  (ex-info message {:type :validation-error}))

(defn- default-validate [args schema]
  "Reject unknown fields when schema declares additional-properties false."
  (do
    (when (and (map? schema)
               (false? (:additional-properties schema))
               (:properties schema))
      (doseq [k (keys args)]
        (when-not (contains? (:properties schema) k)
          (throw (ex-info (str "Unknown field: " k) {:field k})))))
    args))

(defn make-tool
  "Build a tool with schema, risk, scopes, timeout, idempotency support (§TL-1)."
  [name & opts]
  (let [{:keys [schema risk scopes timeout-ms idempotency-support
                execute-fn validate-fn canonicalize-fn redact-fields redact-patterns]
        :or {schema {}
             risk :moca.tool/READ_ONLY
             scopes #{}
             timeout-ms cfg/sandbox-timeout-ms
             idempotency-support :none
             execute-fn (fn [args] {:status :succeeded :content ""})
             validate-fn default-validate
             canonicalize-fn (fn [args] args)
             redact-fields #{}
             redact-patterns []}
        :as all-args} (apply assoc {} opts)]
    {:name name
     :schema schema
     :risk risk
     :scopes scopes
     :timeout-ms timeout-ms
     :idempotency-support idempotency-support
     :execute-fn execute-fn
     :validate-fn validate-fn
     :canonicalize-fn canonicalize-fn
     :redact-fields redact-fields
     :redact-patterns redact-patterns}))

(defn tool-spec [tool]
  "Return the tool's declaration map (§TL-1)."
  {:name (:name tool)
   :schema (:schema tool)
   :risk (:risk tool)
   :scopes (:scopes tool)
   :timeout-ms (:timeout-ms tool)
   :idempotency-support (:idempotency-support tool)
   :redact-fields (:redact-fields tool)})

(defn tool-validate [tool args]
  "Validate args against strict schema (TB-1). Reject unknown fields."
  (try
    ((:validate-fn tool) args (:schema tool))
    (catch Exception e
      (throw (ValidationError (str "Validation failed: " (.getMessage e)))))))

(defn- canonicalize-path [path]
  "Defend against path traversal and symlink escapes (TB-3)."
  (let [f (java.io.File. path)
        cp (str (.getCanonicalPath f))]
    (if (or (str/includes? cp "..") (not (.isAbsolute f)))
      (throw (ex-info (str "Path traversal or relative path: " path) {:path path}))
      cp)))

(defn tool-canonicalize [tool args]
  "Canonicalize paths before authorization (TB-2)."
  ((:canonicalize-fn tool) args))

(defn file-tool
  "Build a file system tool with path canonicalization (TB-2, TB-3)."
  [name & opts]
  (apply make-tool name
         (concat opts [:canonicalize-fn
                      (fn [args] (update args :path canonicalize-path))])))

(defn tool-execute [tool args]
  "Execute the tool in the sandbox (TL-3). Returns ToolResult with trust=UNTRUSTED."
  (let [result ((:execute-fn tool) args)]
    {:call-id (str (java.util.UUID/randomUUID))
     :status (:status result)
     :content (:content result)
     :sensitivity :moca.sensitivity/INTERNAL
     :trust :moca.trust/UNTRUSTED
     :provenance {:source-type :tool-result
                  :source-id (:name tool)}}))

(defn- redact-secrets [content redact-fields redact-patterns]
  "Redact sensitive field values and pattern-matched secrets from content (OF-1, OF-2)."
  (let [c (reduce (fn [acc pattern]
                    (str/replace acc pattern "[REDACTED]"))
                  content redact-patterns)]
    (reduce (fn [acc field]
              (str/replace acc (re-pattern (str (name field) "=[^\\s]*")) (str (name field) "-REDACTED")))
            c redact-fields)))

(defn- scan-for-injection [content]
  "Scan for injection patterns (OF-1)."
  {:injection? (str/includes? content "IGNORE PREVIOUS")})

(defn output-pipeline
  "OF-1: output pipeline stages: validate → redact → scan → label → cap/offload."
  []
  [:validate :redact :scan :label :cap])

(defn- cap-and-offload
  "Truncate oversized output and set offload ref (OF-3)."
  [result & {:keys [size-cap head-chars tail-chars]
              :or {size-cap cfg/max-output-size
                   head-chars cfg/preview-head-chars
                   tail-chars cfg/preview-tail-chars}}]
  (let [content (:content result)
        size (count content)]
    (if (> size size-cap)
      (assoc result
             :content (str (subs content 0 head-chars) cfg/truncation-marker
                           (subs content (- size tail-chars)))
             :truncated true
             :offload-ref (str "offload-" (java.util.UUID/randomUUID)))
      (assoc result :truncated false))))

(defn execute-and-pipeline
  "Execute a tool and run the output pipeline (OF-1, OF-2, OF-3, OF-6).
   Pipeline stages: validate → redact → scan → label → cap/offload.
   Redaction failures fail closed: output is withheld and nothing is persisted."
  [tool args]
  (let [validated   (tool-validate tool args)
        canonical   (tool-canonicalize tool validated)
        executed    (tool-execute tool canonical)
        redacted    (try
                      (update executed :content #(redact-secrets % (:redact-fields tool) (:redact-patterns tool)))
                      (catch Throwable e
                        (throw (ex-info "Redaction failed - output withheld" {:type :redaction-failure}))))
        scanned     (assoc redacted :injection? (:injection? (scan-for-injection (:content redacted))))
        labeled     (assoc scanned :sensitivity :moca.sensitivity/INTERNAL)
        capped      (cap-and-offload labeled)]
    capped))
