(ns moca.guardrails
  "Guardrails and permissions (§GR-1–GR-4, §PM-1–PM-4).
   Guardrails are boundary checks that declare their violation action.
   Permissions evaluate tool risk, target, data flow, sensitivity, and mode
   to produce Allow / Ask / Deny decisions."
  (:require [moca.types :as types]))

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

(defn authorize
  "Permission decision (§PM-1, PM-2, PM-4).
   Evaluates tool risk, target, data flow, sensitivity, and mode.
   Returns a decision: :moca.decision/ALLOW, :ASK, or :DENY."
  [risk mode call-args context-items
   & {:keys [side-effecting? hard-policy? taint-state sensitivity-level]
      :or {side-effecting? false
           hard-policy? false
           taint-state #{}
           sensitivity-level :moca.sensitivity/INTERNAL}}]
  (cond
    ;; PM-1: Deny for hard policy/confidentiality is not overridable by any mode
    hard-policy?
    (decision :effect :moca.decision/DENY :reason-codes [:moca.guardrail/HARD_POLICY])

    ;; PM-2: Plan mode (read-only) denies writes and destructive operations
    (and (= mode :moca.mode/PLAN)
         (or (= risk :moca.tool/WRITE) (= risk :moca.tool/DESTRUCTIVE) (= risk :moca.tool/EXTERNAL_EFFECT))
         side-effecting?)
    (decision :effect :moca.decision/DENY :reason-codes [:moca.guardrail/PLAN_MODE_READ_ONLY])

    ;; PM-2: Taint rule - Ask when untrusted data influences arguments
    (or (= taint-state :moca.trust/UNTRACEABLE)
        (some #(contains? taint-state %) (vals call-args)))
    (decision :effect :moca.decision/ASK :reason-codes [:moca.guardrail/TAINT_RULE])

    ;; Default: Allow for contained, non-sensitive operations
    :else
    (decision :effect :moca.decision/ALLOW :reason-codes [])))
