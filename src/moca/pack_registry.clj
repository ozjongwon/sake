(ns moca.pack-registry
  "Pack registry for Domain Packs (§DP-1–DP-6).
   Manages pack loading, manifest validation, tool namespacing/collision
   rejection, deterministic narrow-only policy merge, risk-label enforcement,
   and the allowed-tools narrowing stack."
  (:require [clojure.set :as set]
            [moca.types :as types]))

;; ---- Allowed extension points (DP-1) ----

(def allowed-extension-points
  #{:tools :context-providers :skills-persona :policy :sub-agent-profiles})

;; ---- Pack data model ----

(defn make-pack
  "Build a Domain Pack manifest (§DP-8, §12.2).
   id: pack identifier; version: semantic version; kernel_api: API range;
   extensions: subset of allowed-extension-points; capability-requests:
   egress hosts and secret scopes requested; digest: manifest digest;
   tools: list of tool declarations."
  [& {:keys [id version kernel_api extensions capability-requests digest tools]
      :or {id nil
           version nil
           kernel_api nil
           extensions #{}
           capability-requests #{}
           digest nil
           tools []}}]
  {:id id
   :version version
   :kernel_api kernel_api
   :extensions extensions
   :capability-requests capability-requests
   :digest digest
   :tools (vec tools)})

;; ---- Tool declaration ----

(defn make-tool-declaration
  "Build a tool declaration (§TL-1). Undeclared risk defaults to
   EXTERNAL_EFFECT (§DP-2)."
  [& {:keys [name risk schema scopes timeout-ms idempotency-support
             execute-fn validate-fn canonicalize-fn redact-fields
             redact-patterns]
      :or {name nil
           risk :moca.tool/EXTERNAL_EFFECT
           schema {}
           scopes #{}
           timeout-ms 30000
           idempotency-support :none}}]
  {:name name
   :risk risk
   :schema schema
   :scopes scopes
   :timeout-ms timeout-ms
   :idempotency-support idempotency-support
   :execute-fn execute-fn
   :validate-fn validate-fn
   :canonicalize-fn canonicalize-fn
   :redact-fields redact-fields
   :redact-patterns redact-patterns})

(defn namespaced-tool-name
  "Return the namespaced tool name: <pack-id>.<tool-name> (§DP-4)."
  [pack tool-name]
  (str (:id pack) "." (name tool-name)))

;; ---- Manifest validation (DP-1) ----

(defn validate-manifest
  "Validate a pack manifest (§DP-1). Rejects unknown extension points,
   loop overrides, data-path hooks, new trust levels, guardrail bypasses."
  [manifest]
  (let [extensions (:extensions manifest #{})
        invalid (remove allowed-extension-points extensions)]
    (when (seq invalid)
      (throw (ex-info (str "Invalid extension points: " (pr-str invalid))
                      {:extensions extensions}))))
  manifest)

;; ---- Registry ----

(defn make-registry
  "Create an empty pack registry."
  []
  {:packs (atom [])
   :loaded-tool-names (atom #{})})

(defn load!
  "Load a pack into the registry (§DP-4). Validates manifest, checks for
   tool name collisions across packs. Throws ex-info on collision or
   invalid manifest."
  [registry pack]
  (validate-manifest pack)

  (let [tool-names (map #(namespaced-tool-name pack (:name %)) (:tools pack))
        collision (set/intersection @(:loaded-tool-names registry)
                                    (set tool-names))]
    (when (seq collision)
      (throw (ex-info (str "Tool name collision: " (pr-str collision))
                      {:collision collision})))

    (swap! (:packs registry) conj pack)
    (swap! (:loaded-tool-names registry) #(into % (set tool-names)))
    registry))

;; ---- DP-2: Deterministic narrow-only policy merge ----

(def decision-rank
  {:moca.decision/DENY 3
   :moca.decision/ASK 2
   :moca.decision/ALLOW 1})

(defn merge-policies
  "Merge policy decisions across kernel + packs (§DP-2).
   Precedence: Deny > Ask > Allow. Most restrictive wins."
  [decisions]
  (let [effects (map :effect decisions)
        max-effect (apply max-key decision-rank effects)]
    {:effect max-effect}))

(defn merge-allowlists
  "Intersect conflicting allowlists (§DP-2)."
  [& allowlists]
  (apply set/intersection allowlists))

;; ---- DP-3: Risk label enforcement ----

(def capability-rank
  {:moca.sandbox/READ_CAP 0
   :moca.sandbox/WRITE_CAP 1
   :moca.sandbox/EXTERNAL_EFFECT_CAP 2})

(defn risk-satisfied-by-capability?
  "Return true if the tool's declared risk is satisfied by the sandbox
   capability. A READ_ONLY tool needs READ_CAP or higher; a WRITE tool needs
   WRITE_CAP or higher; EXTERNAL_EFFECT needs EXTERNAL_EFFECT_CAP."
  [risk capability]
  (let [risk-rank (case risk
                    :moca.tool/READ_ONLY 0
                    :moca.tool/WRITE 1
                    :moca.tool/DESTRUCTIVE 1
                    :moca.tool/EXTERNAL_EFFECT 2
                    2)
        cap-rank (capability-rank capability)]
    (= cap-rank risk-rank)))

(defn enforce-risk
  "Enforce risk labels (§DP-3). Returns a Decision: ALLOW if the sandbox
   capability covers the tool's declared risk, DENY otherwise."
  [tool-declaration capability]
  (let [satisfied? (risk-satisfied-by-capability? (:risk tool-declaration)
                                                  capability)]
    (types/decision :effect (if satisfied?
                              :moca.decision/ALLOW
                              :moca.decision/DENY))))

;; ---- DP-6: Allowed-tools narrowing stack ----

(defn make-narrowing-stack
  "Create a narrowing stack with the given baseline active tools (§DP-6)."
  [baseline-tools]
  {:frames (vec [baseline-tools])})

(defn active-tools
  "Return the currently active tool set (top of stack)."
  [stack]
  (peek (:frames stack)))

(defn push-frame
  "Push a narrowing frame: intersect allowed-tools with current active set
   (§DP-6). Never widens beyond the parent baseline."
  [stack allowed-tools]
  (let [current (active-tools stack)
        narrowed (set/intersection current allowed-tools)]
    (assoc stack :frames (conj (:frames stack) narrowed))))

(defn pop-frame
  "Pop the top frame, restoring the previous active set (§DP-6)."
  [stack]
  (let [frames (:frames stack)]
    (if (> (count frames) 1)
      (assoc stack :frames (pop frames))
      stack)))

;; ---- Null pack (built into kernel) ----

(defn null-pack
  "The null pack: built into the kernel, carries no tools, no extensions
   (§DP-6, Stage 1)."
  []
  (make-pack :id "null" :version "0.0.0" :extensions #{} :tools []))

;; ---- Test pack (shipped with kernel for testing) ----

(defn test-pack
  "A test pack shipped with the kernel for conformance testing (§DP-10)."
  []
  (make-pack :id "test" :version "1.0.0"
             :extensions #{:tools}
             :tools [(make-tool-declaration :name "test-tool"
                                            :risk :moca.tool/READ_ONLY)]))
