(ns sake.coding.pack
  "Coding agent Domain Pack (§12 of docs/ARCHITECTURE.md).
   Declares tools, skills/persona, and policy for a coding assistant agent.
   Tools are namespaced `coding.*` (§DP-4). All file access is sandboxed."
  (:require [sake.pack-registry :as pack-registry]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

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
        tool-name (str/replace (clojure.core/name tool-sym) #"-" "_")]
    `(do
       (defn- ~'tool-sym ~args ~body-form)
       (def ~decl-name
         (pack-registry/make-tool-declaration
          :name ~tool-name
          ~@kw-args
          :execute-fn ~'tool-sym)))))

;; ---- Tool implementations + declarations ----

(deftool read-file [args]
  :risk :sake.tool/READ_ONLY
  :operation :read
  :scopes #{[:read :*]}
  :schema {:type :map
           :properties {:path {:type :string}}
           :required #{:path}
           :additional-properties false}
  :validate-fn (fn [args _schema]
                 (when-not (string? (:path args))
                   (throw (ex-info ":path must be a string" {:field :path})))
                 args)
  (let [path (:path args)
        f (io/file path)]
    (if (and (.exists f) (.isFile f))
      {:status :sake.tool/SUCCEEDED
       :content (slurp f)
       :sensitivity :sake.sensitivity/INTERNAL
       :trust :sake.trust/UNTRUSTED}
      {:status :sake.tool/FAILED
       :content (str "file not found: " path)})))

(deftool write-file [args]
  :risk :sake.tool/WRITE
  :operation :write
  :scopes #{[:write :*]}
  :schema {:type :map
           :properties {:path {:type :string}
                        :content {:type :string}}
           :required #{:path :content}
           :additional-properties false}
  (let [path (:path args)
        content (:content args)]
    (try
      (spit path content)
      {:status :sake.tool/SUCCEEDED
       :content (str "wrote " path " (" (count content) " bytes)")
       :sensitivity :sake.sensitivity/INTERNAL
       :trust :sake.trust/UNTRUSTED}
      (catch Throwable t
        {:status :sake.tool/FAILED
         :content (str "write failed: " (.getMessage t))}))))

(deftool grep [args]
  :risk :sake.tool/READ_ONLY
  :operation :read
  :scopes #{[:read :*]}
  :schema {:type :map
           :properties {:pattern {:type :string}
                        :path {:type :string}}
           :required #{:pattern}
           :additional-properties false}
  (let [pattern (:pattern args)
        path (or (:path args) ".")]
    (try
      (let [result (sh/sh "grep" "-rn" pattern path)]
        (if (= 0 (:exit result))
          {:status :sake.tool/SUCCEEDED
           :content (:out result)
           :sensitivity :sake.sensitivity/INTERNAL
           :trust :sake.trust/UNTRUSTED}
          {:status :sake.tool/SUCCEEDED
           :content (str "no matches for: " pattern)
           :sensitivity :sake.sensitivity/INTERNAL
           :trust :sake.trust/UNTRUSTED}))
      (catch Throwable t
        {:status :sake.tool/FAILED
         :content (str "grep failed: " (.getMessage t))}))))

(deftool list-dir [args]
  :risk :sake.tool/READ_ONLY
  :operation :read
  :scopes #{[:read :*]}
  :schema {:type :map
           :properties {:path {:type :string}}
           :required #{:path}
           :additional-properties false}
  (let [path (or (:path args) ".")]
    (try
      (let [dir (io/file path)]
        (if (and (.exists dir) (.isDirectory dir))
          {:status :sake.tool/SUCCEEDED
           :content (str/join "\n" (map #(.getName %) (file-seq dir)))
           :sensitivity :sake.sensitivity/INTERNAL
           :trust :sake.trust/UNTRUSTED}
          {:status :sake.tool/FAILED
           :content (str "not a directory: " path)}))
      (catch Throwable t
        {:status :sake.tool/FAILED
         :content (str "list-dir failed: " (.getMessage t))}))))

(deftool execute [args]
  :risk :sake.tool/READ_ONLY
  :operation :execute
  :scopes #{[:read :*]}
  :schema {:type :map
           :properties {:cmd {:type :string}}
           :required #{:cmd}
           :additional-properties false}
  (let [cmd (:cmd args)]
    (try
      (let [result (sh/sh "sh" "-c" cmd)]
        (if (= 0 (:exit result))
          {:status :sake.tool/SUCCEEDED
           :content (:out result)
           :sensitivity :sake.sensitivity/INTERNAL
           :trust :sake.trust/UNTRUSTED}
          {:status :sake.tool/FAILED
           :content (str "command failed (exit " (:exit result) "): " (:err result))}))
      (catch Throwable t
        {:status :sake.tool/FAILED
         :content (str "execute failed: " (.getMessage t))}))))

;; ---- Pack manifest (§DP-8) ----

(def coding-pack
  (pack-registry/make-pack
   :id "sake.coding"
   :version "1.0.0"
   :kernel_api ">=5.0 <6"
   :extensions #{:tools :context-providers :skills-persona :policy :sub-agent-profiles}
   :tools [read-file-tool write-file-tool grep-tool list-dir-tool execute-tool]
   :sub-agent-profiles []))

;; ---- Skill / persona (§DP-6) ----

(def coding-persona
  "You are a coding assistant operating inside the SAKE agent kernel.
   You have access to sandboxed tools: read_file, write_file, grep, list_dir, execute.
   Every tool call must be authorized by the kernel; you may be Asked for
   approval before writes. Work within the workspace directory only.
   Respond with either:
     FINAL: <answer text>
   or:
     CALL: coding.<tool-name> <json-args>
   Do not attempt to call tools by name directly — use the CALL format.")

(def coding-skills
  {:catalog "skills/"
   :persona coding-persona})

;; ---- Public API ----

(defn load-pack
  "Return the coding Domain Pack manifest. Callable by the agent host at
   run start to register the pack with the kernel."
  []
  coding-pack)

(defn tools
  "Return the pack's tool declarations, namespaced `coding.*`."
  []
  (:tools coding-pack))

(defn tool-by-name
  "Look up a tool declaration by its short name (e.g. \"read_file\")."
  [name]
  (first (filter #(= name (:name %)) (:tools coding-pack))))
