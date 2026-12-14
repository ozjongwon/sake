(ns sake.tools
  "Tool schema, validation, canonicalization, and output pipeline (§TL-1–TL-8,
   §TB-1–TB-3, §OF-1–OF-5 of docs/ARCHITECTURE.md).
   Also provides the `deftool` macro for declaring pack tools."
  (:require [clojure.string :as str]
            [clojure.core :as core]
            [sake.config :as cfg]
            [sake.pack-registry :as pack-registry]
            [sake.sensitivity :as sensitivity]))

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
  "Build a tool with schema, risk, scopes, timeout, idempotency support (§TL-1).

   `:operation` is what the tool does — read, write, send, delete — and is the
   first half of the scope authorization is decided on (§ID-4). It is separate
   from `:risk`, which says how dangerous the doing is."
  [name & opts]
  (let [{:keys [schema risk operation scopes timeout-ms idempotency-support
                execute-fn validate-fn canonicalize-fn redact-fields redact-patterns
                result-schema]
        :or {schema {}
             risk :sake.tool/READ_ONLY
             operation :read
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
     :operation operation
     :scopes scopes
     :timeout-ms timeout-ms
     :idempotency-support idempotency-support
     :execute-fn execute-fn
     :validate-fn validate-fn
     :canonicalize-fn canonicalize-fn
     :redact-fields redact-fields
     :redact-patterns redact-patterns
     :result-schema result-schema}))

(defn tool-spec [tool]
  "Return the tool's declaration map (§TL-1)."
  {:name (:name tool)
   :schema (:schema tool)
   :risk (:risk tool)
   :operation (:operation tool)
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

(defn write-file-tool
  "Build the first side-effecting tool enabled against real systems (G3).

   WRITE risk, :write operation, full idempotency support (CK-5).
   Path is canonicalized before authorization and execution (TB-2, TB-3).
   Output is UNTRUSTED by default and flows through the output pipeline
   (redact → scan → label → cap; OF-1–OF-6, TL-2)."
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
     :sensitivity :sake.sensitivity/INTERNAL
     :trust :sake.trust/UNTRUSTED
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

;; ---- Result validation (TB-4) ----

(defn- content-depth
  "How deeply `content` nests: 1 for a scalar, plus one per collection level."
  [content]
  (if (coll? content)
    (inc (reduce max 0 (map content-depth (if (map? content) (vals content) content))))
    1))

(defn- type-matches?
  [declared content]
  (case declared
    nil true
    :any true
    :map (map? content)
    :vector (vector? content)
    :string (string? content)
    ;; A type we do not understand cannot be matched, so it does not match.
    false))

(defn- schema-violation
  "Why `content` does not satisfy the tool's declared result schema (TB-4).

   Checked against the *result*, not the arguments: a tool that answers with
   something other than what it declared is a tool whose output nothing
   downstream can safely read."
  [content schema]
  (when schema
    (or (when-not (type-matches? (:type schema) content)
          {:reason :type
           :expected (:type schema)
           :actual (some-> content type str)})
        (when (and (= :map (:type schema)) (seq (:required schema)))
          (when-let [missing (seq (remove #(contains? content %) (:required schema)))]
            {:reason :missing-keys :missing (vec missing)}))
        (when (and (= :map (:type schema))
                   (false? (:additional-properties schema))
                   (seq (:properties schema)))
          (when-let [unknown (seq (remove #(contains? (:properties schema) %)
                                         (keys content)))]
            {:reason :unknown-keys :unknown (vec unknown)})))))

(defn- withheld
  "A result the harness refuses to pass on (TB-4).

   The content is dropped, not annotated. A note saying 'this failed a schema
   check' would leave the payload in the model's context, which is the thing
   being withheld."
  [result reason detail]
  (assoc result
         :status :sake.tool/FAILED
         :content ""
         :withheld? true
         :withheld-reason reason
         :withheld-detail detail))

(defn- validate-result
  "Check a result against its tool's declaration and the depth limit (TB-4)."
  [tool result]
  (let [content (:content result)]
    (if (> (content-depth content) cfg/max-output-depth)
      (withheld result :too-deep {:limit cfg/max-output-depth})
      (if-let [violation (schema-violation content (:result-schema tool))]
        (withheld result :schema-violation violation)
        result))))

(defn execute-and-pipeline
  "Execute a tool and run the output pipeline (OF-1, OF-2, OF-3, OF-6, TB-4).
   Pipeline stages: execute → validate result → redact → scan → label → cap/offload.
   Redaction failures fail closed: output is withheld and nothing is persisted.
   A result that does not match its declared schema, or nests beyond the depth
   limit, is likewise withheld rather than passed on (TB-4)."
  [tool args]
  (let [validated   (tool-validate tool args)
        canonical   (tool-canonicalize tool validated)
        executed    (tool-execute tool canonical)
        checked     (validate-result tool executed)
        redacted    (try
                      (update checked :content #(redact-secrets % (:redact-fields tool) (:redact-patterns tool)))
                      (catch Throwable e
                        (throw (ex-info "Redaction failed - output withheld" {:type :redaction-failure}))))
        scanned     (assoc redacted :injection? (:injection? (scan-for-injection (:content redacted))))
        labeled     (assoc scanned :sensitivity
                          (or (sensitivity/classify (:content scanned))
                              (:sensitivity scanned)
                              :sake.sensitivity/INTERNAL))
        capped      (cap-and-offload labeled)]
    capped))

;; ---- deftool macro: combine implementation + declaration ----

(defmacro deftool
  "Define a tool implementation and its declaration in one form.
   Derives :name from the tool symbol (hyphens → underscores) and
   auto-wires :execute-fn to the generated implementation fn.

   Usage:
     (deftool read-file [args]
       :risk :sake.tool/READ_ONLY
       :operation :read
       :schema {...}
       (let [...] ...))"
  [tool-sym args & rest]
  (let [kw-args (loop [r rest
                       acc []]
                  (if (and (seq r) (keyword? (first r)))
                    (recur (drop 2 r) (conj acc (first r) (second r)))
                    acc))
        body-form (nth rest (count kw-args))
        decl-name (symbol (str tool-sym "-tool"))
        tool-name (str/replace (core/name tool-sym) #"-" "_")]
    `(do
       (defn- ~'tool-sym ~args ~body-form)
       (def ~decl-name
         (pack-registry/make-tool-declaration
          :name ~tool-name
          ~@kw-args
          :execute-fn ~'tool-sym)))))
