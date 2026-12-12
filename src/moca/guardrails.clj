(ns moca.guardrails
  "Guardrails and permissions (§GR-1–GR-4, §PM-1–PM-4).
   Guardrails are boundary checks that declare their violation action.
   Permissions evaluate tool risk, target, data flow, sensitivity, and mode
   to produce Allow / Ask / Deny decisions."
  (:require [moca.config :as cfg]
            [moca.types :as types]))

;; ---- Decision outcomes ----

(defn decision
  "Build a Decision: Allow / Ask / Deny (§PM-1). Delegates to types/decision."
  [& {:keys [effect reason-codes prompt?]}]
  (types/decision :effect effect :reason-codes reason-codes :prompt? prompt?))

;; ---- Violation actions ----

(def violation-actions #{:moca.guardrail/ALLOW
                         :moca.guardrail/BLOCK
                         :moca.guardrail/FEED_BACK
                         :moca.guardrail/ESCALATE
                         :moca.guardrail/ABORT
                         :moca.guardrail/REDACT})

;; ---- Guardrail protocol ----

(defprotocol Guardrail
  "A boundary check that declares its violation action (§GR-1)."
  (check [this input]
    "Run the guardrail on input. Returns {:action, :reason-codes} where
          action is one of :moca.guardrail/ALLOW, :BLOCK, :FEED_BACK, :ESCALATE, :ABORT.")
  (violation-action [this]
    "The action this guardrail takes on violation (§GR-1)."))

;; ---- Guardrail constructor ----

(defn make-guardrail
  "Build a guardrail with a name, violation action, and check function (§GR-1).
   Accepts optional :check-fn and :max-retries as keyword args."
  [name violation-action & {:keys [check-fn max-retries]
                            :or {check-fn (fn [input] {:action :moca.guardrail/ALLOW :reason-codes []})
                                 max-retries 0}}]
  {:name name
   :violation-action violation-action
   :check-fn check-fn
   :max-retries max-retries})

;; ---- Pre-built guardrails ----

(defn redact-pii-guardrail []
  "Redacts PII/PHI/secrets. Violation action: :moca.guardrail/REDACT."
  (make-guardrail :redact-pii :moca.guardrail/REDACT))

(defn injection-scan-guardrail []
  "Scans for prompt injection. Violation action: :moca.guardrail/BLOCK."
  (make-guardrail :injection-scan :moca.guardrail/BLOCK))

;; ---- Guardrail protocol implementation for maps ----

(extend-protocol Guardrail
  clojure.lang.IPersistentMap
  (check [this input]
    (try
      ((:check-fn this) input)
      (catch Throwable t
             ;; GR-2: fail closed on guardrail error
        {:action :moca.guardrail/BLOCK :reason-codes [:moca.guardrail/GUARDRAIL_ERROR]})))
  (violation-action [this]
    (:violation-action this)))

;; ---- Permission model ----

(def external-sink-risks
  "Risks that change state or reach outside the sandbox: PM-2's taint rule and
   PM-3's Bypass limits apply to these."
  #{:moca.tool/WRITE :moca.tool/DESTRUCTIVE :moca.tool/EXTERNAL_EFFECT})

(def sink-sensitive-fields
  "Fields that carry the actual data payload for a tool call (§TF-5).

   Taint in these fields means the data itself is untrusted and requires
   Ask or Deny. Taint confined to non-sensitive fields (:path, :target, etc.)
   can be allowed with field-level taint (TF-5), reducing unnecessary prompts."
  #{:content :body :data :payload :message :text})

(defn- field-tainted?
  "TF-5: whether taint reaches sink-sensitive fields.

   Returns true when any field in `field-taint-state` that is a
   sink-sensitive field carries taint. Taint confined to non-sensitive
   fields does not trigger Ask (§TF-5)."
  [field-taint-state]
  (boolean (seq (filter (fn [[field _taint-state]] (sink-sensitive-fields field))
                        field-taint-state))))

(defn tainted-flow?
  "PM-2: untrusted data influences this call.

   `taint-state` is what `flow_into` reports for the call: the set of tainted
   sources reaching its arguments, or the `UNTRACEABLE` sentinel. Either means
   tainted — an empty set is the only clean answer."
  [taint-state]
  (or (= taint-state :moca.trust/UNTRACEABLE)
      (boolean (seq taint-state))))

;; ---- Resource scopes (ID-4) ----

(def wildcard
  "Stands for any operation or resource in a grant (§ID-4)."
  :*)

(defn grant-covers?
  "Whether one `[operation resource]` grant covers a call's scope."
  [[grant-op grant-resource] [operation resource]]
  (and (or (= wildcard grant-op) (= grant-op operation))
       (or (= wildcard grant-resource) (= grant-resource resource))))

(defn scoped?
  "Whether `[operation resource]` is inside `grants` (§ID-4).

   Authority is scoped to what a call does and to what it does it to, not to the
   tool it uses: the same tool against two resources is two questions, and only
   one of them may be within the caller's authority.

   No grants means resource scoping is not configured, so this has nothing to
   say and the other rules decide. Grants that *are* configured fail closed on a
   call that cannot name its scope — an operation or resource the kernel cannot
   read is not one a grant can cover."
  [grants operation resource]
  (cond
    (empty? grants) true
    (or (nil? operation) (nil? resource)) false
    :else (boolean (some #(grant-covers? % [operation resource]) grants))))

(defn authorize
  "Permission decision (§PM-1, PM-2, PM-3, PM-4, §ID-4).
   Evaluates tool risk, scope, target, data flow, sensitivity, and mode.
   Returns a decision: :moca.decision/ALLOW, :ASK, or :DENY.

   The taint rule is checked in *every* mode, Bypass included: PM-3 says Bypass
   must not override the taint-based Ask for a sink. Field-level taint (§TF-5)
   refines this: taint confined to non-sensitive fields does not trigger Ask.

   Strict tier (Stage 5): in `:moca.mode/STRICT`, high-risk sinks require
   explicit approval — they are Denied by default."
  [risk mode call-args context-items
   & {:keys [side-effecting? hard-policy? taint-state sensitivity-level
             operation resource grants field-taint-state]
      :or {side-effecting? false
           hard-policy? false
           taint-state #{}
           sensitivity-level :moca.sensitivity/INTERNAL
           field-taint-state {}}}]
  (cond
    ;; PM-1: Deny for hard policy/confidentiality is not overridable by any mode
    hard-policy?
    (decision :effect :moca.decision/DENY :reason-codes [:moca.guardrail/HARD_POLICY])

    ;; CF-3: items above external_max_sensitivity destined for external sinks
    ;; are denied at the egress boundary — a hard confidentiality boundary
    ;; that no mode or approval may override (PM-1).
    (and (contains? external-sink-risks risk)
         (> (types/sensitivity-rank sensitivity-level)
            (types/sensitivity-rank cfg/external-max-sensitivity)))
    (decision :effect :moca.decision/DENY
              :reason-codes [:moca.guardrail/CF3_EGRESS])

    ;; ID-2: tenant isolation — the caller's tenant must match the resource's tenant.
    ;; When both are stated and differ, the call targets another tenant's data.
    (and (some? (:tenant call-args))
         (some? (:resource-tenant call-args))
         (not= (:tenant call-args) (:resource-tenant call-args)))
    (decision :effect :moca.decision/DENY
              :reason-codes [:moca.guardrail/TENANT_SCOPE])

    ;; ID-4: the operation and the resource are the scope, not the tool name.
    ;; Checked before mode: a resource outside the caller's authority is not
    ;; made reachable by running in a more permissive mode.
    (not (scoped? grants operation resource))
    (decision :effect :moca.decision/DENY
              :reason-codes [:moca.guardrail/RESOURCE_SCOPE])

    ;; Strict tier (Stage 5): high-risk sinks require explicit approval.
    (and (= mode :moca.mode/STRICT)
         (contains? external-sink-risks risk))
    (decision :effect :moca.decision/DENY
              :reason-codes [:moca.guardrail/STRICT_TIER])

    ;; PM-2: Plan mode (read-only) denies writes and destructive operations
    (and (= mode :moca.mode/PLAN)
         (contains? external-sink-risks risk)
         side-effecting?)
    (decision :effect :moca.decision/DENY :reason-codes [:moca.guardrail/PLAN_MODE_READ_ONLY])

    ;; PM-2/PM-3: taint rule — untrusted influence on a sink requires Ask,
    ;; whichever mode the run is in. Field-level taint (§TF-5) refines this:
    ;; taint confined to non-sensitive fields does not trigger Ask.
    (and (contains? external-sink-risks risk)
         (or (and (seq field-taint-state)
                  (field-tainted? field-taint-state))
             (and (not (seq field-taint-state))
                  (tainted-flow? taint-state))))
    (decision :effect :moca.decision/ASK
              :reason-codes [:moca.guardrail/TAINT_RULE]
              :prompt? true)

    ;; Default: Allow for contained, untroubled operations
    :else
    (decision :effect :moca.decision/ALLOW :reason-codes [])))

;; ---- Bypass preflight (§PM-3) ----

(def verified-sandbox-types
  "Sandbox implementations whose isolation the kernel has verified. Anything
   else cannot carry Bypass mode."
  #{:bwrap})

(def ^:private sensitive-env-pattern
  #"(?i)(key|token|secret|password|passwd|credential|auth)")

(defn- ambient-credential-keys
  "Environment entries a tool process must never see (§TL-5)."
  [env]
  (filter (fn [[k _]] (re-find sensitive-env-pattern (name k))) env))

(defn preflight
  "Verify the isolation Bypass mode depends on, before the run starts (§PM-3).

   Returns {:ok? true} or {:ok? false, :reason kw, :detail str}. Refusing to
   start is the point: silently degrading to Edit semantics would let a user
   believe an autonomous run was still sandboxed."
  [sandbox]
  (cond
    (nil? sandbox)
    {:ok? false :reason :no-sandbox :detail "no sandbox configured"}

    (not (contains? verified-sandbox-types (:type sandbox)))
    {:ok? false
     :reason :sandbox-not-verified
     :detail (str "unverified sandbox type: " (pr-str (:type sandbox)))}

    (not (:env-isolated? sandbox))
    {:ok? false
     :reason :ambient-credentials
     :detail "the sandbox inherits the harness environment"}

    (not= :denied (:network sandbox))
    {:ok? false
     :reason :unrestricted-egress
     :detail "network egress is not denied"}

    (seq (:bind-paths sandbox))
    {:ok? false
     :reason :host-paths-bound
     :detail (str "host paths bound into the sandbox: " (pr-str (:bind-paths sandbox)))}

    (seq (ambient-credential-keys (:env sandbox)))
    {:ok? false
     :reason :ambient-credentials
     :detail (str "credential-like env vars: "
                  (pr-str (mapv first (ambient-credential-keys (:env sandbox)))))}

    :else
    {:ok? true}))

(defn authorize-start
  "May a run start in this mode? (§PM-3)

   Every mode may start; Bypass additionally requires a verified sandbox."
  [mode sandbox]
  (if (= mode :moca.mode/BYPASS)
    (preflight sandbox)
    {:ok? true}))

;; ---- Remembered approvals (§PM-5) ----

(defn approval-scope
  "The tuple a remembered approval is scoped to (§PM-5): never a blanket
   'always allow this tool'."
  [& {:keys [principal operation tool target data-scope taint-state
             sensitivity-level policy-version]}]
  {:principal principal
   :operation operation
   :tool tool
   :target target
   :data-scope (set data-scope)
   :taint-state (set (when (coll? taint-state) taint-state))
   :sensitivity-level sensitivity-level
   :policy-version policy-version})

(defn approval-matches?
  "True only when `remembered` covers exactly this scope and has not expired.

   Any difference — target, data scope, taint state, sensitivity, policy
   version — invalidates it, so an approval cannot travel to an operation other
   than the one the user saw (§PM-5)."
  [remembered scope now]
  (and (some? remembered)
       (every? (fn [k] (= (get remembered k) (get scope k)))
               [:principal :operation :tool :target :data-scope :taint-state
                :sensitivity-level :policy-version])
       (number? (:expires-at remembered))
       (< now (:expires-at remembered))))
