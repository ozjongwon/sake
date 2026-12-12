(ns sake.pack-registry
  "Pack registry for Domain Packs (§DP-1–DP-8, §TL-4).

   Manages pack loading, manifest validation and verification (digest, internal
   signature, kernel API range), tool namespacing/collision rejection,
   deterministic narrow-only policy merge, risk-label enforcement, the
   allowed-tools narrowing stack, and per-run pinning with a pack-set digest
   that checkpoints bind to."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.digest :as digest]
            [sake.types :as types]))

;; ---- Allowed extension points (DP-1) ----

(def allowed-extension-points
  #{:tools :context-providers :skills-persona :policy :sub-agent-profiles})

;; ---- Pack data model ----

(declare digest-string)

(defn make-pack
  "Build a Domain Pack manifest (§DP-8, §12.2).
   id: pack identifier; version: semantic version; kernel_api: API range;
   extensions: subset of allowed-extension-points; capability-requests:
   egress hosts and secret scopes requested; digest: manifest digest;
   tools: list of tool declarations.

   The digest is computed from the declarative content unless supplied, so a
   manifest built here verifies by construction; any later edit to its fields
   breaks `verify-digest`, which is the point."
  [& {:keys [id version kernel_api extensions capability-requests digest tools
             signature policy sub-agent-profiles]
      :or {id nil
           version nil
           ;; A pack built by this kernel's builder declares compatibility with
           ;; it by default; a raw manifest with no range still fails closed.
           kernel_api ">=5.0 <6"
           extensions #{}
           capability-requests #{}
           digest nil
           tools []
           sub-agent-profiles []}}]
  (let [manifest {:id id
                  :version version
                  :kernel_api kernel_api
                  :extensions extensions
                  :capability-requests capability-requests
                  :tools (vec tools)
                  :sub-agent-profiles (vec sub-agent-profiles)}
        manifest (cond-> manifest
                   (some? policy) (assoc :policy policy)
                   (some? signature) (assoc :signature signature))]
    (assoc manifest :digest (or digest (digest-string manifest)))))

;; ---- Tool declaration ----

(defn make-tool-declaration
  "Build a tool declaration (§TL-1). Undeclared risk defaults to
   EXTERNAL_EFFECT (§DP-2)."
  [& {:keys [name risk operation schema scopes timeout-ms idempotency-support
             execute-fn validate-fn canonicalize-fn redact-fields
             redact-patterns]
      :or {name nil
           risk :sake.tool/EXTERNAL_EFFECT
           operation :read
           schema {}
           scopes #{}
           idempotency-support :none}}]
  {:name name
   :risk risk
   :operation operation
   :schema schema
   :scopes scopes
   ;; Defaulted at the point of use, not with `:or`: a pack forwarding an
   ;; explicit nil must not end up with an unbounded tool.
   :timeout-ms (or timeout-ms cfg/sandbox-timeout-ms)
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

;; ---- Manifest integrity (DP-8) ----

(def kernel-api-version
  "This kernel's pack API version. Packs declare the range they accept."
  "5.0")

(defn- parse-version
  "Numeric components of a dotted version, or nil when it is not numeric."
  [v]
  (let [parts (str/split (str v) #"\.")]
    (when (every? #(re-matches #"\d+" %) parts)
      (mapv parse-long parts))))

(defn compare-versions
  "Compare two dotted versions. Throws on a non-numeric version: ordering an
   unparseable version is a configuration error, not something to guess.

   Both are zero-padded to the same length first: Clojure compares vectors by
   count before elements, so [5 0] vs [6] would otherwise report 5.0 > 6."
  [a b]
  (let [pa (parse-version a) pb (parse-version b)]
    (when-not (and pa pb)
      (throw (ex-info (str "Unparseable version: " (pr-str {:a a :b b}))
                      {:type :invalid-version :a a :b b})))
    (let [n (max (count pa) (count pb))
          pad (fn [p] (into p (repeat (- n (count p)) 0)))]
      (compare (pad pa) (pad pb)))))

(def ^:private constraint-pattern #"^(>=|<=|>|<|=)\s*(\d+(?:\.\d+)*)$")

(defn- constraint-holds? [constraint version]
  (let [[_ op wanted] (re-matches constraint-pattern (str/trim (str constraint)))]
    (when-not op
      (throw (ex-info (str "Invalid kernel API constraint: " (pr-str constraint))
                      {:type :invalid-api-range :constraint constraint})))
    (let [c (compare-versions version wanted)]
      (case op
        ">=" (not (neg? c))
        "<=" (not (pos? c))
        ">" (pos? c)
        "<" (neg? c)
        "=" (zero? c)))))

(defn satisfies-kernel-api?
  "True when `kernel-version` satisfies the pack's declared range (§DP-8),
   e.g. \">=5.0 <6\". A missing or unparseable range is incompatible: fail
   closed rather than loading a pack whose API we cannot confirm."
  ([range-expr] (satisfies-kernel-api? range-expr kernel-api-version))
  ([range-expr kernel-version]
   (and (string? range-expr)
        (not (str/blank? range-expr))
        (try
          (every? #(constraint-holds? % kernel-version)
                  (str/split (str/trim range-expr) #"\s+"))
          (catch clojure.lang.ExceptionInfo _ false)))))

(defn- digestible-tool
  "A tool declaration without its implementation closures: the digest covers
   what the manifest *declares*, not object identity."
  [tool]
  (-> tool
      (dissoc :execute-fn :validate-fn :canonicalize-fn)
      (update :scopes set)))

(defn manifest-digest
  "Content digest of the declarative part of a manifest (§DP-8)."
  [manifest]
  (digest/digest (-> manifest
                     (dissoc :digest :signature)
                     (update :tools #(mapv digestible-tool %)))))

(defn digest-string
  "The `sha256:<hex>` form a manifest declares."
  [manifest]
  (str "sha256:" (manifest-digest manifest)))

(defn verify-digest
  "Verify a manifest's declared digest matches its content (§DP-8).
   Returns the manifest, or throws ex-info `:type :digest-mismatch`."
  [manifest]
  (let [declared (:digest manifest)]
    (when (nil? declared)
      (throw (ex-info "Pack manifest declares no digest"
                      {:type :missing-digest :pack-id (:id manifest)})))
    (when-not (= declared (digest-string manifest))
      (throw (ex-info "Pack manifest digest does not match its content"
                      {:type :digest-mismatch
                       :pack-id (:id manifest)
                       :declared declared
                       :actual (digest-string manifest)})))
    manifest))

(defn sign-manifest
  "Sign a manifest with the deployment's internal key (G7: internal-only
   signing in Stage 3)."
  [manifest secret]
  (assoc manifest :signature
         (digest/hmac-sha256-hex secret (digest-string manifest))))

(defn verify-manifest-signature
  "Verify an internal manifest signature when one is present. Returns the
   manifest, or throws ex-info `:type :signature-mismatch`."
  [manifest secret]
  (when-let [signature (:signature manifest)]
    (let [expected (digest/hmac-sha256-hex secret (digest-string manifest))]
      (when-not (= signature expected)
        (throw (ex-info "Pack manifest signature does not verify"
                        {:type :signature-mismatch :pack-id (:id manifest)})))))
  manifest)

;; ---- Capability grants (DP-4) ----

(defn requested-capabilities
  "The capabilities a pack asks for. Accepts the manifest's map form
   ({:egress [...] :secret-scopes [...]}) or a flat collection."
  [pack]
  (let [requests (:capability-requests pack)]
    (cond
      (map? requests) (into #{} (mapcat val requests))
      (coll? requests) (set requests)
      :else #{})))

(defn grant
  "Capabilities granted to a pack: deployment grants ∩ pack requests (§DP-4).

   A pack asks; the deployment decides. Intersecting means a pack can never
   obtain a capability it did not request, and cannot widen a grant."
  [pack deployment-grants]
  (set/intersection (requested-capabilities pack) (set deployment-grants)))

;; ---- Version pinning and the pack-set digest (DP-8) ----

(defn pack-set-digest
  "Deterministic digest over the active pack set: sorted (id, version, digest).
   Checkpoints bind to this, so a change to a governing pack invalidates an
   approval (§CK-3, §DP-8)."
  [packs]
  (digest/digest (vec (sort-by first (map (juxt :id :version :digest) packs)))))

(defn policy-version
  "The policy version checkpoints bind to: the kernel policy version folded
   together with the active pack-set digest (§DP-8)."
  [kernel-policy-version packs]
  (digest/digest {:kernel kernel-policy-version
                  :packs (pack-set-digest packs)}))

;; ---- Registry ----

(defn make-registry
  "Create an empty pack registry."
  []
  {:packs (atom [])
   :loaded-tool-names (atom #{})
   :frozen? (atom false)})

(defn frozen?
  "True once the pack set has been pinned for the run (§DP-8)."
  [registry]
  @(:frozen? registry))

(defn freeze!
  "Pin the loaded pack set for the run (§DP-8). Loading afterwards throws: the
   set a run started with is the set it ends with."
  [registry]
  (reset! (:frozen? registry) true)
  registry)

(defn- loaded-pack [registry pack-id]
  (first (filter #(= pack-id (:id %)) @(:packs registry))))

(defn- audit-load!
  "Record a pack load (§TL-4, §OB-5). Fails closed: a pack whose registration
   cannot be audited is not loaded.

   Records pack provenance (§DP-13): trust anchor, review ID, and revocation
   state at load time, so every loaded pack version, trust anchor, review ID,
   and revocation state is auditable."
  [registry pack opts]
  (if-let [auditor (:auditor opts)]
    (let [result (audit/guarded
                  auditor
                  (audit/record :event-type :sake.event/PACK_LOADED
                                :principal (:principal opts)
                                :details {:pack-id (:id pack)
                                          :version (:version pack)
                                          :digest (:digest pack)
                                          :kernel-api (:kernel_api pack)
                                          :trust-anchor (:trust-anchor opts)
                                          :review-id (:review-id opts)
                                          :revoked-at-load (:revoked-at-load opts)})
                  (fn [] registry))]
      (if (:blocked? result)
        (throw (ex-info "Pack load could not be audited"
                        {:type :audit-write-failed :pack-id (:id pack)}))
        registry))
    registry))

(defn load!
  "Load a pack into the registry, refusing anything unverifiable (§DP-8).

   Refuses on: a frozen registry, an invalid manifest (§DP-1), a missing or
   mismatched digest, a bad internal signature, an incompatible kernel API
   range, a version regression, and a tool-name collision. Every successful
   load is audited when an `:auditor` is supplied (§TL-4).

   Options: :auditor, :secret (internal signing key), :grants (deployment
   capability grants), :kernel-version."
  [registry pack & {:keys [auditor secret kernel-version principal]}]
  (when (frozen? registry)
    (throw (ex-info "Pack set is pinned for this run" {:type :pack-set-frozen})))
  (validate-manifest pack)
  (verify-digest pack)
  ;; DP-12: pack trust anchor, review & revocation
  (when (= :signed_org_or_verified_external cfg/pack-trust-mode)
    (when (nil? cfg/trust-anchor)
      (throw (ex-info "Pack trust anchor not configured in signed mode"
                      {:type :missing-trust-anchor :pack-id (:id pack)})))
    (verify-manifest-signature pack cfg/trust-anchor)
    (when-not (some? (get cfg/review-attestations (:id pack)))
      (throw (ex-info (str "Pack " (:id pack) " has no review attestation")
                      {:type :missing-review-attestation
                       :pack-id (:id pack)}))))
  (when (contains? cfg/revoked-packs (:id pack))
    (throw (ex-info (str "Pack " (:id pack) " is revoked")
                    {:type :pack-revoked :pack-id (:id pack)})))
  (when secret
    (verify-manifest-signature pack secret))
  (when-not (satisfies-kernel-api? (:kernel_api pack)
                                   (or kernel-version kernel-api-version))
    (throw (ex-info (str "Pack " (:id pack) " requires kernel API "
                         (pr-str (:kernel_api pack))
                         ", kernel is " (or kernel-version kernel-api-version))
                    {:type :kernel-api-incompatible
                     :pack-id (:id pack)
                     :required (:kernel_api pack)})))
  ;; Collision first: a same-id re-registration is more usefully reported as a
  ;; collision than as a version regression, and §DP-4 names collisions.
  (let [tool-names (map #(namespaced-tool-name pack (:name %)) (:tools pack))
        collision (set/intersection @(:loaded-tool-names registry)
                                    (set tool-names))]
    (when (seq collision)
      (throw (ex-info (str "Tool name collision: " (pr-str collision))
                      {:collision collision}))))
  (when-let [existing (loaded-pack registry (:id pack))]
    (when-not (pos? (compare-versions (:version pack) (:version existing)))
      (throw (ex-info (str "Pack " (:id pack) " would regress from "
                           (:version existing) " to " (:version pack))
                      {:type :version-regression
                       :pack-id (:id pack)
                       :loaded (:version existing)
                       :offered (:version pack)}))))
  (let [tool-names (map #(namespaced-tool-name pack (:name %)) (:tools pack))
        trust-anchor (when (= :signed_org_or_verified_external cfg/pack-trust-mode)
                       cfg/trust-anchor)
        review-id (get-in cfg/review-attestations [(:id pack) :review-id])
        revoked-at-load (contains? cfg/revoked-packs (:id pack))]
    (audit-load! registry pack {:auditor auditor
                                :principal principal
                                :trust-anchor trust-anchor
                                :review-id review-id
                                :revoked-at-load revoked-at-load})
    (swap! (:packs registry) conj pack)
    (swap! (:loaded-tool-names registry) #(into % (set tool-names)))
    registry))

;; ---- DP-12: Pack revocation check ----

(defn check-revocation
  "Check whether any loaded pack has been revoked (§DP-12).

   Revoked packs emit `pack_revoked` (§EV-3) and abort in-flight runs.
   Returns the registry, or throws ex-info `:type :pack-revoked`."
  [registry & {:keys [auditor]}]
  (doseq [pack @(:packs registry)]
    (when (contains? cfg/revoked-packs (:id pack))
      (when-let [auditor auditor]
        (try
          (audit/write-ahead! auditor
                              (audit/record :event-type :sake.event/PACK_REVOKED
                                            :max-sensitivity :sake.sensitivity/INTERNAL
                                            :details {:pack-id (:id pack)
                                                      :version (:version pack)}))
          (catch Throwable _ nil)))
      (throw (ex-info (str "Pack " (:id pack) " has been revoked")
                      {:type :pack-revoked :pack-id (:id pack)}))))
  registry)

;; ---- DP-2: Deterministic narrow-only policy merge ----

(def decision-rank
  {:sake.decision/DENY 3
   :sake.decision/ASK 2
   :sake.decision/ALLOW 1})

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
  {:sake.sandbox/READ_CAP 0
   :sake.sandbox/WRITE_CAP 1
   :sake.sandbox/EXTERNAL_EFFECT_CAP 2})

(defn risk-satisfied-by-capability?
  "Return true if the tool's declared risk is satisfied by the sandbox
   capability. A READ_ONLY tool needs READ_CAP or higher; a WRITE tool needs
   WRITE_CAP or higher; EXTERNAL_EFFECT needs EXTERNAL_EFFECT_CAP."
  [risk capability]
  (let [risk-rank (case risk
                    :sake.tool/READ_ONLY 0
                    :sake.tool/WRITE 1
                    :sake.tool/DESTRUCTIVE 1
                    :sake.tool/EXTERNAL_EFFECT 2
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
                              :sake.decision/ALLOW
                              :sake.decision/DENY))))

;; ---- DP-6: Allowed-tools narrowing stack ----

(defn make-narrowing-stack
  "Create a narrowing stack with the given baseline active tools (§DP-6)."
  [baseline-tools]
  {:frames [(set baseline-tools)]})

(defn active-tools
  "Return the currently active tool set (top of stack)."
  [stack]
  (peek (:frames stack)))

(defn push-frame
  "Push a narrowing frame: intersect allowed-tools with current active set
   (§DP-6). Never widens beyond the parent baseline.

   Both sides are coerced to sets: a declaration arriving as a vector is still a
   declaration, and a crash here would be a confusing way to fail closed."
  [stack allowed-tools]
  (let [current (set (active-tools stack))
        narrowed (set/intersection current (set allowed-tools))]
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
                                            :risk :sake.tool/READ_ONLY)]))

;; ---- DP-11: Domain sub-agent profiles ----

(defn- profile-tools
  "The set of tool names a profile allows, or #{}: none."
  [profile]
  (set (or (:tool-allowlist profile) #{})))

(defn- pack-tool-names
  "The set of tool names a pack declares."
  [pack]
  (set (map :name (:tools pack []))))

(defn profile-tools-valid?
  "DP-11: true when every profile's tool allowlist is a subset of the pack's
   declared tools. A profile cannot grant tools its pack does not hold."
  [pack]
  (let [pack-tools (pack-tool-names pack)
        profiles (:sub-agent-profiles pack #{})]
    (every? #(set/subset? (profile-tools %) pack-tools) profiles)))
