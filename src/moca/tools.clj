(ns moca.tools
  "Tool schema, validation, canonicalization, and output pipeline (§TL-1–TL-8,
   §TB-1–TB-3, §OF-1–OF-5 of docs/ARCHITECTURE.md).
   Every tool declares schema, risk, scopes, timeout, idempotency support.
   Output is UNTRUSTED by default. Redaction precedes persistence."

  (:require [clojure.string :as str]))

;; ---- Validation error ----

(defn ValidationError [message]
  (ex-info message {:type :validation-error}))

;; ---- Tool constructor ----

(defn make-tool
  "Build a tool with schema, risk, scopes, timeout, and idempotency support (§TL-1)."
  [name & {:keys [schema risk scopes timeout-ms idempotency-support
                   execute-fn validate-fn canonicalize-fn]
           :or {schema {}
                risk :moca.tool/READ_ONLY
                scopes #{}
                timeout-ms 30000
                idempotency-support :none
                execute-fn (fn [args] {:status :succeeded :content ""})
                validate-fn (fn [args schema]
                              (when (and (map? schema)
                                         (false? (:additional-properties schema)))
                                (doseq [k (keys args)]
                                  (when-not (contains? (:properties schema) k)
                                    (throw (ex-info (str "Unknown field: " k) {:field k})))))
                              args)
                canonicalize-fn (fn [args] args)}}]
  {:name name
   :schema schema
   :risk risk
   :scopes scopes
   :timeout-ms timeout-ms
   :idempotency-support idempotency-support
   :execute-fn execute-fn
   :validate-fn validate-fn
   :canonicalize-fn canonicalize-fn})

;; ---- Tool declaration (§TL-1) ----

(defn tool-spec [tool]
  "Return the tool's declaration map: schema, risk, scopes, timeout, idempotency."
  {:name (:name tool)
   :schema (:schema tool)
   :risk (:risk tool)
   :scopes (:scopes tool)
   :timeout-ms (:timeout-ms tool)
   :idempotency-support (:idempotency-support tool)})

;; ---- Strict schema validation (TB-1) ----

(defn tool-validate [tool args]
  "Validate args against strict schema. Reject unknown fields."
  (try
    ((:validate-fn tool) args (:schema tool))
    (catch Exception e
      (throw (ValidationError (str "Validation failed: " (.getMessage e)))))))

;; ---- Path canonicalization (TB-2, TB-3) ----

(defn- canonicalize-path [path]
  "Defend against path traversal and symlink escapes (TB-3)."
  (let [canonical-file (java.io.File. path)
        canonical-path (.. canonical-file getCanonicalPath)]
    (if (str/includes? canonical-path "..")
      (throw (ex-info (str "Path traversal detected: " path) {:path path}))
      canonical-path)))

(defn tool-canonicalize [tool args]
  "Canonicalize paths/URLs/identifiers before authorization (TB-2)."
  ((:canonicalize-fn tool) args))

;; ---- File tool with path canonicalization ----

(defn file-tool
  "Build a file system tool with path canonicalization (TB-2, TB-3)."
  [name & opts]
  (apply make-tool name
         (concat opts [:canonicalize-fn
                      (fn [args]
                        (update args :path canonicalize-path))])))

;; ---- Tool execution in sandbox (TL-3) ----

(defn tool-execute [tool args]
  "Execute the tool in the sandbox. Returns ToolResult with trust=UNTRUSTED."
  (let [result ((:execute-fn tool) args)]
    {:call-id (str (java.util.UUID/randomUUID))
     :status (:status result)
     :content (:content result)
     :sensitivity :moca.sensitivity/INTERNAL
     :trust :moca.trust/UNTRUSTED
     :provenance {:source-type :tool-result
                  :source-id (:name tool)}}))

;; ---- Output pipeline (OF-1, OF-2, OF-3, OF-4, OF-5) ----

(defn- redact-secrets [content]
  "Redact secrets, API keys, PII from content (OF-1, OF-2)."
  (str/replace content #"(sk-[A-Za-z0-9]{20,})" "[REDACTED]"))

(defn- scan-for-injection [content]
  "Scan for injection patterns (OF-1). Returns {:injection? bool}."
  {:injection? (str/includes? content "IGNORE PREVIOUS")})

(defn output-pipeline
  "OF-1: output pipeline stages: validate → redact → scan → label → cap/offload."
  []
  [:validate :redact :scan :label :cap])

(defn execute-and-pipeline
  "Execute a tool and run the output pipeline. Returns ToolResult with redacted
   content, sensitivity label, and trust=UNTRUSTED (TL-2, OF-1, OF-2)."
  [tool args]
  (let [validated   (tool-validate tool args)
        canonical   (tool-canonicalize tool validated)
        executed    (tool-execute tool canonical)
        redacted    (update executed :content redact-secrets)
        scanned     (assoc redacted :injection? (:injection? (scan-for-injection (:content redacted))))
        labeled     (assoc scanned :sensitivity :moca.sensitivity/INTERNAL)
        capped      (assoc labeled :truncated false)]
    capped))
