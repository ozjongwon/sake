(ns sake.sub-agent
  "Sub-agent delegation with strict narrowing (§SA-1–SA-8, §DP-11).

   A sub-agent receives a narrowed subset of its parent's authority: tools,
   scopes, budget, and taint tolerance. It runs under its own isolated
   identity, and its result is UNTRUSTED with inherited sensitivity. A
   sub-agent cannot approve its own Ask — approvals route to the human
   principal."
  (:require [clojure.set :as set]
            [sake.config :as cfg]
            [sake.types :as types]))

;; ---- SA-1: Narrowing only ----

(defn tools-narrowed?
  "SA-1: true when every tool the sub-agent requests is in the parent's
   tool set. A parent cannot delegate a tool it does not hold."
  [sub-tools parent-tools]
  (set/subset? sub-tools parent-tools))

(defn scopes-narrowed?
  "SA-1: true when every scope the sub-agent requests is covered by a
   parent grant. Grants are [operation resource] pairs; a wildcard :* in
   either dimension covers all of that dimension."
  [sub-scopes parent-scopes]
  (every?
    (fn [sub-scope]
      (let [[sub-op sub-res] sub-scope]
        (some
          (fn [[parent-op parent-res]]
            (and (= sub-op parent-op)
                 (or (= sub-res parent-res)
                     (= :* parent-res))))
          parent-scopes)))
    sub-scopes))

;; ---- SA-4: Budget isolation with max delegation depth ----

(defn can-spawn?
  "SA-4: true when the current delegation depth is below subagent-max-depth.
   Depth is counted from the parent run (0 = first sub-agent generation)."
  [current-depth]
  (< current-depth cfg/subagent-max-depth))

;; ---- SA-2 & SA-5: Result is UNTRUSTED with inherited sensitivity ----

(defn process-result
  "SA-5: Process a sub-agent's structured result.

   The report is UNTRUSTED unless verified by trusted code. Sensitivity is
   the max of all input sensitivities (CF-2). Provenance records the
   sub-agent as the source so downstream consumers can trace origin.
   Returns a context-item-compatible map."
  [result {:keys [input-sensitivities provenance]
            :or {input-sensitivities #{}
                 provenance {}}}]
  (let [sensitivity (when (seq input-sensitivities)
                      (types/max-sensitivity input-sensitivities))]
    {:status (:status result)
     :report_markdown (:report_markdown result)
     :artifact_refs (:artifact_refs result)
     :usage (:usage result)
     :trust :sake.trust/UNTRUSTED
     :sensitivity sensitivity
     :provenance (merge {:source-type :sub-agent} provenance)}))

;; ---- SA-8: Ask routes to human principal ----

(defn route-ask
  "SA-8: Route a sub-agent's Ask to the human principal.

   A sub-agent cannot approve its own Ask. `requesting-principal` is the
   sub-agent's identity; `human-principal` is the human bound to the parent
   run. Returns a decision map."
  [requesting-principal human-principal]
  {:allowed? (not= requesting-principal human-principal)
   :self-approved? (identical? requesting-principal human-principal)
   :principal human-principal
   :effect :sake.decision/ASK
   :reason-codes [:sake.guardrail/ASK_ROUTES_TO_HUMAN]})

;; ---- SA-7: Isolated identity ----

(defn execution-identity
  "SA-7: Build an isolated execution identity for a sub-agent.

   The sub-agent runs under its own sandboxed identity, not the parent's
   principal. `:kind` is :sub-agent so audits can distinguish sub-agent
   execution from control-plane execution."
  [sub-agent-id parent-identity]
  {:kind :sub-agent
   :source-id sub-agent-id
   :parent-principal (:principal parent-identity)
   :parent-tenant (:tenant parent-identity)
   :credentials :none
   :sandbox :isolated})

;; ---- DP-11: Domain sub-agent profiles ----

(defn profile-tools-narrowed?
  "DP-11: true when every tool in the profile's allowlist is in the parent's
   active tool set. A profile cannot grant tools its parent does not hold."
  [profile-tools parent-tools]
  (set/subset? profile-tools parent-tools))

(defn- schema-violation
  "Why `result` does not satisfy `schema` (DP-11). Returns nil when valid."
  [result schema]
  (when schema
    (when (and (= :map (:type schema))
               (seq (:required schema)))
      (when-let [missing (seq (remove #(contains? result %) (:required schema)))]
        {:reason :missing-keys :missing (vec missing)}))))

(defn process-profile-result
  "DP-11: Process a domain sub-agent profile's structured result.

   The result is validated against the profile's declared schema. A result
   missing required fields is rejected (not silently accepted). The report
   is UNTRUSTED unless verified by trusted code. Sensitivity is the max of
   all input sensitivities (CF-2).
   Returns {:valid? <bool>, :result <processed-result-or-nil>, :missing <keys>}."
  [result {:keys [schema input-sensitivities provenance]
           :or {input-sensitivities #{}
                provenance {}}}
   ]
  (let [violation (schema-violation result schema)
        sensitivity (when (seq input-sensitivities)
                      (types/max-sensitivity input-sensitivities))
        processed (when-not violation
                    {:status (:status result)
                     :report_markdown (:report_markdown result)
                     :artifact_refs (:artifact_refs result)
                     :usage (:usage result)
                     :trust :sake.trust/UNTRUSTED
                     :sensitivity sensitivity
                     :provenance (merge {:source-type :sub-agent} provenance)})]
    {:valid? (nil? violation)
     :result processed
     :missing (when violation (:missing violation))}))
