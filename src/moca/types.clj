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

(defn max-sensitivity
  "The max (highest) sensitivity of a collection of levels (§CF-2)."
  [levels]
  (when (seq levels)
    (apply max-key sensitivity-levels levels)))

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
  [& {:keys [source_type source_id principal tenant retrieved_at
              content_hash derived_from policy_version]
     :or {derived_from []}}]
  {:source_type source_type
   :source_id source_id
   :principal principal
   :tenant tenant
   :retrieved_at retrieved_at
   :content_hash content_hash
   :derived_from derived_from
   :policy_version policy_version})

(defn context-item
  "Build a ContextItem (§5). Every item carries trust, taint, provenance,
   and sensitivity assigned by harness code — never by the LLM."
  [& {:keys [id role content trust taint_sources provenance sensitivity]
     :or {taint_sources #{}
          sensitivity :INTERNAL}}]
  {:id id
   :role role
   :content content
   :trust trust
   :taint_sources (into #{} taint_sources)
   :provenance provenance
   :sensitivity sensitivity})

(defn tool-call
  "Build a ToolCall (§5)."
  [& {:keys [id tool args target risk side_effecting?
             idempotency_key arg_sources]}]
  {:id id
   :tool tool
   :args args
   :target target
   :risk risk
   :side_effecting? (boolean side_effecting?)
   :idempotency_key idempotency_key
   :arg_sources (or arg_sources {})})

(defn tool-result
  "Build a ToolResult (§5). Output is UNTRUSTED by default."
  [& {:keys [call_id status content sensitivity truncated offload_ref?
             trust provenance]
     :or {trust :UNTRUSTED}}]
  {:call_id call_id
   :status status
   :content content
   :sensitivity sensitivity
   :truncated (boolean truncated)
   :offload_ref? (boolean offload_ref?)
   :trust trust
   :provenance provenance})

(defn decision
  "Build a Decision: Allow / Ask / Deny (§PM-1)."
  [& {:keys [effect reason_codes prompt?]}]
  {:effect effect
   :reason_codes (vec reason_codes)
   :prompt? (boolean prompt?)})

(defn run-state
  "Build a RunState (§5)."
  [& {:keys [run_id parent_run_id principal tenant mode status
              iteration budget_remaining consecutive_violations
              consecutive_errors active_tool_narrowing_stack checkpoint_id
              trace_id]}]
  {:run_id run_id
   :parent_run_id parent_run_id
   :principal principal
   :tenant tenant
   :mode mode
   :status status
   :iteration (or iteration 0)
   :budget_remaining budget_remaining
   :consecutive_violations (or consecutive_violations 0)
   :consecutive_errors (or consecutive_errors 0)
   :active_tool_narrowing_stack (vec active_tool_narrowing_stack)
   :checkpoint_id checkpoint_id
   :trace_id trace_id})

(defn checkpoint
  "Build a Checkpoint (§CK-1): signed, single-use nonce, binding principal,
   pending call, target, data scope, context hash, policy version,
   pack set digest, expiry."
  [& {:keys [id run_id principal tenant pending_call_hash target data_scope
              context_hash policy_version pack_set_digest created_at
              expires_at nonce status signature]}]
  {:id id
   :run_id run_id
   :principal principal
   :tenant tenant
   :pending_call_hash pending_call_hash
   :target target
   :data_scope data_scope
   :context_hash context_hash
   :policy_version policy_version
   :pack_set_digest pack_set_digest
   :created_at created_at
   :expires_at expires_at
   :nonce nonce
   :status (or status :pending)
   :signature signature})

(defn operation-record
  "Build an OperationRecord (§CK-5): idempotency-keyed state machine."
  [& {:keys [idem_key state result_ref]}]
  {:idem_key idem_key
   :state (or state :PREPARED)
   :result_ref result_ref})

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
