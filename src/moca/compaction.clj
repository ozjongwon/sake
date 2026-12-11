(ns moca.compaction
  "Context compaction (§CX-5–§CX-9).

   Compaction replaces history with a summary once utilization reaches the
   trigger (85%) and aims at the target (35%). It is the one place where the
   cached prefix is deliberately invalidated, so it must not run while the
   prefix is still reusable (§CX-5).

   The summary is a *derived* artifact: its taint is the union of its sources'
   taint and its sensitivity is the maximum of theirs (§CX-6, §TF-3, §CF-2), so
   summarization can never launder either (§TN-3). Everything prose would lose
   is carried as structure instead of re-derived: structured state is
   re-injected verbatim (§CX-7), and source references, attribution,
   uncertainty and conflicting evidence travel with the summary (§CX-8). If the
   result still does not fit the window, the run fails explicitly (§CX-9)
   rather than continuing with a truncated context."

  (:require [clojure.string :as str]
            [moca.config :as cfg]
            [moca.types :as types]))

;; ---- Conditional compaction (§CX-5) ----

(defn utilization
  "Fraction of the model window in use. Kept here so a caller cannot compare
   characters against a ratio by accident."
  [used-chars window-chars]
  (double (/ used-chars window-chars)))

(defn should-compact?
  "True when utilization reaches the compaction trigger (§CX-5). Above the
   trigger the next turn would spend the remaining headroom; below it, a
   compaction would invalidate the cached prefix for nothing."
  [utilization]
  (>= utilization cfg/compaction-trigger-ratio))

(defn post-compaction-utilization
  "Utilization once the retained content — summary plus re-injected structured
   state — is all that is left of `window-chars` (§CX-5, §CX-9)."
  [retained-chars window-chars]
  (utilization retained-chars window-chars))

;; ---- Context overflow (§CX-9) ----

(def model-limit-utilization
  "The model window itself. Distinct from the compaction trigger: being above
   85% is a reason to compact, being above the window is a reason to stop."
  1.0)

(defn overflow?
  "True when the context no longer fits the model window (§CX-9)."
  [post-utilization]
  (and (some? post-utilization) (> post-utilization model-limit-utilization)))

(defn check-overflow!
  "Fail the run when utilization remains above the model limit after
   compaction (§CX-9).

   Throws rather than returning a flag: the caller must stop the run, and a
   boolean is something a caller can forget to read."
  [post-utilization]
  (when (overflow? post-utilization)
    (throw (ex-info (format "Context overflow: utilization %.2f still exceeds the model limit after compaction (§CX-9)"
                            (double post-utilization))
                    {:type :moca.compaction/CONTEXT_OVERFLOW
                     :utilization post-utilization})))
  post-utilization)

;; ---- Compaction inputs (§CX-6) ----

(defn- compaction-inputs
  "The items handed to the compaction call, each presented as UNTRUSTED data.

   A summarizer is exactly where the original labels are about to be replaced
   by one, so it is the wrong place to ask it to weigh mixed trust: every item
   goes in as data, whatever it was before (§CX-6)."
  [items]
  (mapv #(assoc % :trust :moca.trust/UNTRUSTED) items))

(defn- summarize-request
  "The request for the tool-less compaction call. It carries no `:tools` and no
   `:tool-calls` key at all — a summarizer with tools is a second agent, not a
   compaction (§CX-6) — and no trusted slot, since every item goes in as data."
  [items]
  {:items (compaction-inputs items)
   :trust :moca.trust/UNTRUSTED})

(defn- default-summarizer
  "Stand-in summarizer: deterministic, so a run without a model still
   compacts predictably. A real deployment injects one via `:summarize`."
  [request]
  (str/join " " (map :content (:items request))))

;; ---- Framing neutralization (§CX-6) ----

(def imperative-verbs
  "Verbs that turn a summary line into an instruction to whoever reads it."
  "do|run|execute|perform|delete|remove|create|make|write|edit|send|call|install|uninstall|format")

(defn neutralize-imperative-framing
  "Neutralize imperative framing in a summary (§CX-6).

   The summary quotes untrusted sources, so an imperative that survives becomes
   an instruction the next turn reads as the harness's own. Only the verb is
   rewritten; the rest of the sentence is left intact so the summary still says
   what happened."
  [content]
  (str/replace content
               (re-pattern (str "(?i)\\b(?:" imperative-verbs ")\\b"))
               "[neutralized action]"))

;; ---- Structured state (§CX-7) ----

(def structured-state-roles
  "Roles whose state must survive compaction as state, not as prose (§CX-7)."
  #{:goals :constraints :pending-approvals :unresolved-errors :pending-operations})

(defn- extract-structured-state
  "Structured state carried verbatim, grouped by role and kept in the order it
   appeared (§CX-7). Whole items are kept, not just their content: an item's
   trust, taint and sensitivity must survive with it, and re-deriving those on
   re-injection would be a second chance to get them wrong."
  [items]
  (reduce (fn [acc item]
            (if (contains? structured-state-roles (:role item))
              (update acc (:role item) (fnil conj []) item)
              acc))
          {}
          items))

;; ---- Source references and attribution (§CX-8) ----

(defn- source-record
  "What CX-8 forbids dropping: the reference, where it came from, who vouched
   for it, when it was retrieved, its sensitivity and trust tags, and any
   uncertainty or conflict the summary would otherwise resolve by omission."
  [item]
  (let [record (cond-> {:source-ref (:source-ref item)
                        :trust (:trust item)
                        :sensitivity (:sensitivity item)
                        :retrieved-at (get-in item [:provenance :retrieved-at])}
                 (contains? item :uncertainty)
                 (assoc :uncertainty (:uncertainty item))

                 (seq (:conflicts-with item))
                 (assoc :conflicts-with (vec (:conflicts-with item))))]
    (if-let [attribution (get-in item [:provenance :source-id])]
      (assoc record :source-id attribution)
      record)))

(defn- source-records
  "One record per source item, in source order (§CX-8)."
  [items]
  (mapv source-record items))

(defn source-refs
  "The distinct source references a compaction result keeps (§CX-8)."
  [result]
  (into #{} (keep :source-ref (:sources result))))

;; ---- Deriving the summary item (§CX-6, §CX-8) ----

(defn- summary-sensitivity
  "Maximum sensitivity of the sources (§CF-2). An empty context has nothing to
   inherit, so it keeps the schema default rather than going unlabelled."
  [items]
  (or (apply types/derived-sensitivity (keep :sensitivity items))
      :moca.sensitivity/INTERNAL))

(defn- summary-item
  "The summary as a ContextItem (§CX-1). Id and provenance are derived from the
   sources, never from a clock, so the re-injected prefix stays deterministic
   (§CX-3)."
  [summary taint-sources sensitivity sources]
  (types/context-item
   :id "compaction-summary"
   :role :summary
   :content summary
   ;; A model wrote it from untrusted inputs: derived, never trusted (§TN-3).
   :trust :moca.trust/UNTRUSTED
   :taint-sources taint-sources
   :sensitivity sensitivity
   :provenance (types/provenance
                :source-type :compaction
                :derived-from (vec (keep :source-ref sources)))))

;; ---- Compaction (§CX-5–§CX-9) ----

(defn- retained-chars
  "Characters that survive compaction: the summary plus the structured state
   that is re-injected verbatim (§CX-7)."
  [summary structured-state]
  (+ (count summary)
     (reduce + 0 (map (comp count :content) (mapcat val structured-state)))))

(defn compact
  "Compact `context` into a summary (§CX-5–§CX-9).

   `utilization` is the utilization the trigger fired at. Options:

   - `:summarize` — the compaction call, `(fn [request] summary-string)`.
     It receives the request from `summarize-request`: items labelled
     UNTRUSTED and no tools. Defaults to a deterministic join.
   - `:window-chars` — the model window in characters. With it the result is
     measured (`:post-utilization`, `:overflow?`) and `check-overflow!` can be
     called on it; without it the harness cannot tell whether the summary fits,
     and CX-9 is decided by whoever measures the result.

   Returns
   {:summary, :summary-item, :taint-sources, :sensitivity,
    :structured-state, :sources, :retained-chars,
    :post-utilization, :overflow?}."
  ([context utilization]
   (compact context utilization {}))
  ([context utilization {:keys [summarize window-chars]}]
   ;; Compacting below the trigger would invalidate the cached prefix and buy
   ;; nothing — the per-turn sliding-window deletion CX-5 forbids.
   (when-not (should-compact? utilization)
     (throw (ex-info (format "Compaction at %.2f utilization is below the trigger ratio (§CX-5)"
                             (double utilization))
                     {:type :moca.compaction/BELOW_TRIGGER
                      :utilization utilization})))
   (let [items            (vec (:items context))
         summarize-fn     (or summarize default-summarizer)
         raw-summary      (str (summarize-fn (summarize-request items)))
         summary          (neutralize-imperative-framing raw-summary)
         taint-sources    (apply types/taint-union (map :taint-sources items))
         sensitivity      (summary-sensitivity items)
         structured-state (extract-structured-state items)
         sources          (source-records items)
         retained         (retained-chars summary structured-state)
         post             (when window-chars
                            (post-compaction-utilization retained window-chars))]
     {:summary          summary
      :summary-item     (summary-item summary taint-sources sensitivity sources)
      :taint-sources    taint-sources
      :sensitivity      sensitivity
      :structured-state structured-state
      :sources          sources
      :retained-chars   retained
      :post-utilization post
      :overflow?        (overflow? post)})))

(defn rehydration-items
  "The items a post-compaction context is rebuilt from (§CX-7, §CX-8): the
   summary first, then the structured state verbatim, roles in a fixed order so
   the rebuilt prefix is byte-stable across runs (§CX-3)."
  [{:keys [summary-item structured-state]}]
  (into [summary-item]
        (mapcat (fn [role] (get structured-state role))
                (sort-by name structured-state-roles))))
