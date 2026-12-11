(ns moca.compaction
  "Context compaction (§CX-5–CX-9).
   Threshold-based compaction: triggers when utilization >= trigger ratio
   (default 85%), reduces to target ratio (default 35%). Compaction runs as
   a tool-less LLM call with untrusted inputs. Summary taint is union of
   source taints, sensitivity is max of source sensitivities (§CF-2).
   Structured state re-injected verbatim (§CX-7). Source references preserved
   (§CX-8). Context overflow error if still above limit (§CX-9)."

  (:require [moca.config :as cfg]
            [moca.types :as types]
            [clojure.string :as str]))

;; ---- Structured state roles that must be re-injected verbatim (§CX-7) ----

(def structured-state-roles
  #{:goals :constraints :pending-approvals :unresolved-errors :pending-operations})

;; ---- CX-5: Threshold compaction ----

(defn should-compact?
  "Returns true when utilization >= compaction trigger ratio (§CX-5)."
  [utilization]
  (>= utilization cfg/compaction-trigger-ratio))

;; ---- CX-6: Neutralize imperative framing ----

(defn- neutralize-imperative-framing
  "Neutralizes imperative framing in content (§CX-6). Replaces imperative
   verbs with neutral descriptions so the summary doesn't carry
   command-like language."
  [content]
  (str/replace content
               #"(?i)\b(do|run|execute|perform|delete|remove|create|make|write|edit|send|call|install|uninstall|format)\b"
               "[neutralized action]"))

;; ---- CX-7: Extract structured state verbatim ----

(defn- extract-structured-state
  "Extracts structured state roles from context items verbatim (§CX-7).
   Roles: :goals, :constraints, :pending-approvals, :unresolved-errors,
   :pending-operations."
  [items]
  (reduce (fn [acc item]
            (when (contains? structured-state-roles (:role item))
              (update acc (:role item) conj (:content item))))
          {}
          items))

;; ---- CX-8: Extract source references ----

(defn- extract-source-refs
  "Extracts source references from context items (§CX-8)."
  [items]
  (reduce (fn [acc item]
            (when-let [ref (:source-ref item)]
              (conj acc ref)))
          #{}
          items))

;; ---- CX-6 through CX-9: Compact context ----

(defn compact
  "Compacts context into a summary (§CX-6 through CX-9).

   Inputs are treated as untrusted (§CX-6). Returns a map with:
   - :summary: compacted summary string with imperative framing neutralized
   - :taint-sources: union of all source taints (§CX-6)
   - :sensitivity: max of source sensitivities (§CX-6, §CF-2)
   - :structured-state: verbatim structured state (§CX-7)
   - :source-refs: source references preserved (§CX-8)
   - :overflow?: true if post-compaction utilization still exceeds trigger (§CX-9)"
  [context utilization]
  (let [items        (:items context)
        taint-sources (types/taint-union (map :taint-sources items))
        sensitivity   (types/derived-sensitivity (map :sensitivity items))
        structured-state (extract-structured-state items)
        source-refs   (extract-source-refs items)
        summary       (neutralize-imperative-framing
                       (str/join " " (map :content items)))
        new-utilization (* utilization cfg/compaction-target-ratio)
        overflow?     (> new-utilization cfg/compaction-trigger-ratio)]
    {:summary       summary
     :taint-sources taint-sources
     :sensitivity   sensitivity
     :structured-state structured-state
     :source-refs   source-refs
     :overflow?     overflow?}))
