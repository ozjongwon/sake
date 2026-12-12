(ns moca.types
  "Data model for the Agent Harness (§5 of docs/ARCHITECTURE.md).
   All types are plain Clojure maps with documented keys. Every context item
   carries trust, taint, provenance, and sensitivity assigned by harness code."
  )


;; ---- Namespaced enum domains ----

(def sensitivity-levels
  #{:moca.sensitivity/PUBLIC
    :moca.sensitivity/INTERNAL
    :moca.sensitivity/CONFIDENTIAL
    :moca.sensitivity/RESTRICTED_PHI_PII})

(def trust-levels
  #{:moca.trust/TRUSTED
    :moca.trust/USER
    :moca.trust/ASSISTANT
    :moca.trust/UNTRUSTED
    :moca.trust/UNTRACEABLE})

(def tool-risks
  #{:moca.tool/READ_ONLY
    :moca.tool/WRITE
    :moca.tool/DESTRUCTIVE
    :moca.tool/EXTERNAL_EFFECT})

(def decision-effects
  #{:moca.decision/ALLOW
    :moca.decision/ASK
    :moca.decision/DENY})

(def op-states
  #{:moca.operation/PREPARED
    :moca.operation/EXECUTING
    :moca.operation/SUCCEEDED
    :moca.operation/FAILED
    :moca.operation/UNKNOWN})

(def run-statuses
  #{:moca.run/RUNNING
    :moca.run/COMPLETED
    :moca.run/STOPPED
    :moca.run/ABORTED})

;; ---- Ranking helpers (work with namespaced values) ----

(defn sensitivity-rank
  "Ordinal rank for monotonic sensitivity comparison. Throws on unknown level."
  [level]
  (case level
    :moca.sensitivity/PUBLIC 0
    :moca.sensitivity/INTERNAL 1
    :moca.sensitivity/CONFIDENTIAL 2
    :moca.sensitivity/RESTRICTED_PHI_PII 3
    (throw (ex-info (str "Unknown sensitivity level: " level) {:level level}))))

(defn max-sensitivity
  "The max (highest) sensitivity of a collection of levels (§CF-2)."
  [levels]
  (when (seq levels)
    (apply max-key sensitivity-rank levels)))

(defn risk-rank
  [risk]
  (case risk
    :moca.tool/READ_ONLY 0
    :moca.tool/WRITE 1
    :moca.tool/DESTRUCTIVE 2
    :moca.tool/EXTERNAL_EFFECT 3
    (throw (ex-info (str "Unknown tool risk: ") {:risk risk}))))

;; ---- Constructor helpers ----

(defn provenance
  "Build a Provenance map (§5)."
  [& {:keys [source-type source-id principal tenant retrieved-at
              content-hash derived-from policy-version]
     :or {derived-from []}}]
  {:source-type source-type
   :source-id source-id
   :principal principal
   :tenant tenant
   :retrieved-at retrieved-at
   :content-hash content-hash
   :derived-from derived-from
   :policy-version policy-version})

(defn context-item
  "Build a ContextItem (§5). Every item carries trust, taint, provenance,
   and sensitivity assigned by harness code — never by the LLM."
  [& {:keys [id role content trust taint-sources provenance sensitivity]
     :or {taint-sources #{}
          sensitivity :moca.sensitivity/INTERNAL}}]
  {:id id
   :role role
   :content content
   :trust trust
   :taint-sources (into #{} taint-sources)
   :provenance provenance
   :sensitivity sensitivity})

(defn tool-call
  "Build a ToolCall (§5)."
  [& {:keys [id tool args target risk side-effecting?
             idempotency-key arg-sources]}]
  {:id id
   :tool tool
   :args args
   :target target
   :risk risk
   :side-effecting? (boolean side-effecting?)
   :idempotency-key idempotency-key
   :arg-sources (or arg-sources {})})

(defn tool-result
  "Build a ToolResult (§5). Output is UNTRUSTED by default."
  [& {:keys [call-id status content sensitivity truncated offload-ref?
             trust provenance]
     :or {trust :moca.trust/UNTRUSTED}}]
  {:call-id call-id
   :status status
   :content content
   :sensitivity sensitivity
   :truncated (boolean truncated)
   :offload-ref? (boolean offload-ref?)
   :trust trust
   :provenance provenance})

(defn decision
  "Build a Decision: Allow / Ask / Deny (§PM-1). Delegates to moca.decision."
  [& {:keys [effect reason-codes prompt?]}]
  {:effect effect
   :reason-codes (vec reason-codes)
   :prompt? (boolean prompt?)})

(defn run-state
  "Build a RunState (§5)."
  [& {:keys [run-id parent-run-id principal tenant mode status
              iteration budget-remaining consecutive-violations
              consecutive-errors active-tool-narrowing-stack checkpoint-id
              trace-id]}]
  {:run-id run-id
   :parent-run-id parent-run-id
   :principal principal
   :tenant tenant
   :mode mode
   :status status
   :iteration (or iteration 0)
   :budget-remaining budget-remaining
   :consecutive-violations (or consecutive-violations 0)
   :consecutive-errors (or consecutive-errors 0)
   :active-tool-narrowing-stack (vec active-tool-narrowing-stack)
   :checkpoint-id checkpoint-id
   :trace-id trace-id})

(defn checkpoint
  "Build a Checkpoint (§CK-1): signed, single-use nonce, binding principal,
   pending call, target, data scope, context hash, policy version,
   pack set digest, expiry."
  [& {:keys [id run-id principal tenant pending-call-hash target data-scope
              context-hash policy-version pack-set-digest created-at
              expires-at nonce status signature]}]
  {:id id
   :run-id run-id
   :principal principal
   :tenant tenant
   :pending-call-hash pending-call-hash
   :target target
   :data-scope data-scope
   :context-hash context-hash
   :policy-version policy-version
   :pack-set-digest pack-set-digest
   :created-at created-at
   :expires-at expires-at
   :nonce nonce
   :status (or status :moca.checkpoint/PENDING)
   :signature signature})

(defn operation-record
  "Build an OperationRecord (§CK-5): idempotency-keyed state machine.

   `:execution-identity` is who *ran* the call (§TB-5) — a sandboxed principal —
   as distinct from the principal the call is run for."
  [& {:keys [idem-key state result-ref execution-identity]}]
  {:idem-key idem-key
   :state (or state :moca.operation/PREPARED)
   :result-ref result-ref
   :execution-identity execution-identity})

;; ---- Derived-item helpers ----

(defn taint-union
  "Taint of a derived item is the union of its sources' taint (§TF-3, monotonic)."
  [& taint-sources]
  (reduce into #{} taint-sources))

(defn derived-sensitivity
  "Sensitivity of a derived item is the max of its inputs (§CF-2)."
  [& sensitivities]
  (when (seq sensitivities)
    (apply max-key sensitivity-rank sensitivities)))
