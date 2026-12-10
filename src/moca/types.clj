(ns moca.types
  "Data model for the Agent Harness (§5 of docs/ARCHITECTURE.md).
   All types are plain Clojure maps with documented keys. Every context item
   carries trust, taint, provenance, and sensitivity assigned by harness code.")

;; ---- Sensitivity levels (§5) ----
;; A level maps to its ordinal rank, so sensitivity comparison is a simple
;; lookup and monotonic propagation takes the max rank. One source of truth.
(def sensitivity-levels
  {:PUBLIC 0
   :INTERNAL 1
   :CONFIDENTIAL 2
   :RESTRICTED_PHI_PII 3})

(defn sensitivity-rank
  "Ordinal rank for monotonic sensitivity comparison. Throws on unknown level."
  [level]
  (or (sensitivity-levels level)
      (throw (ex-info (str "Unknown sensitivity level: " level) {:level level}))))

;; ---- Trust levels ----
(def trust-levels #{:TRUSTED :USER :ASSISTANT :UNTRUSTED})

;; ---- Tool risk levels (§5) ----
(def tool-risks
  {:READ_ONLY 0
   :WRITE 1
   :DESTRUCTIVE 2
   :EXTERNAL_EFFECT 3})

(defn risk-rank
  "Ordinal rank for tool risk comparison. Throws on unknown risk."
  [risk]
  (or (tool-risks risk)
      (throw (ex-info (str "Unknown tool risk: ") {:risk risk}))))

;; ---- Decision outcomes ----
(def decision-effects #{:ALLOW :ASK :DENY})

;; ---- Operation record states (§CK-5) ----
(def op-states #{:PREPARED :EXECUTING :SUCCEEDED :FAILED :UNKNOWN})

;; ---- Run statuses ----
(def run-statuses #{:RUNNING :COMPLETED :STOPPED :ABORTED})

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
          sensitivity :INTERNAL}}]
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
     :or {trust :UNTRUSTED}}]
  {:call-id call-id
   :status status
   :content content
   :sensitivity sensitivity
   :truncated (boolean truncated)
   :offload-ref? (boolean offload-ref?)
   :trust trust
   :provenance provenance})

(defn decision
  "Build a Decision: Allow / Ask / Deny (§PM-1)."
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
   :status (or status :pending)
   :signature signature})

(defn operation-record
  "Build an OperationRecord (§CK-5): idempotency-keyed state machine."
  [& {:keys [idem-key state result-ref]}]
  {:idem-key idem-key
   :state (or state :PREPARED)
   :result-ref result-ref})

;; ---- Derived-item helpers ----

(defn taint-union
  "Taint of a derived item is the union of its sources' taint (§TF-3, monotonic)."
  [& taint-sources]
  (reduce into #{} taint-sources))

(defn derived-sensitivity
  "Sensitivity of a derived item is the max of its inputs (§CF-2)."
  [& sensitivities]
  (when (seq sensitivities)
    (apply max-key sensitivity-levels sensitivities)))
