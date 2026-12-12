(ns sake.pack-policy
  "Pack policy extension (§DP-7 of docs/ARCHITECTURE.md).

   Packs MAY add analyzers (static or heuristic checks), declare which tool
   arguments are sensitive sinks with their `Ask` conditions, add `Deny` rules,
   and raise — never lower — a tool's risk.

   Two boundaries are structural, not conventional:

   - **Everything composes most-restrictively.** A pack result merges into the
     kernel decision with `Deny > Ask > Allow`, so no pack can relax a kernel
     rule or reorder precedence (§DP-2).
   - **Pattern rules are UX only.** A regex matching a destructive command can
     only add an `Ask` prompt; containment comes from the sandbox, never from a
     pattern (§TL-6). A command that evades the pattern is still contained.

   Analyzer errors and timeouts fail closed and are audited (§GR-2, §DP-7)."
  (:require [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.supervised :as supervised]
            [sake.tool :as tool]))

;; ---- Rule and analyzer constructors ----

(defn make-sink-rule
  "A rule marking an operation as a sensitive sink (§DP-7).

   `:tool` matches the tool name (nil = any), `:args` is a map of argument name
   to expected value (exact, regex, or predicate), `:target` matches the call
   target. A match turns the decision into `Ask`."
  [& {:keys [id tool args target]}]
  {:id id :tool tool :args (or args {}) :target target})

(defn make-deny-rule
  "A rule that adds a `Deny` for matching calls (§DP-7). Deny beats every
   other pack or kernel `Ask`/`Allow`."
  [& {:keys [id tool args target]}]
  {:id id :tool tool :args (or args {}) :target target})

(defn make-pattern-rule
  "A UX-level prompt for a dangerous-looking pattern (§DP-7, §TL-6).

   Only `Ask`. Never the sole control: the sandbox is what contains the
   command, and an obfuscated equivalent that evades the pattern is still
   contained."
  [& {:keys [id tool pattern arg]}]
  {:id id :tool tool :pattern pattern :arg (or arg :command)})

(defn make-analyzer
  "A pack-supplied check (§DP-7). `fn` is called with [call readonly-view] and
   returns a Decision map or nil; it runs under `:timeout-ms` (default
   `cfg/analyzer-timeout-ms`) and a throw or timeout fails closed."
  [& {:keys [id fn timeout-ms]}]
  {:id id :fn fn :timeout-ms (or timeout-ms cfg/analyzer-timeout-ms)})

(defn make-policy
  "Assemble a pack policy (§DP-7)."
  [& {:keys [sink-rules deny-rules pattern-rules analyzers]}]
  {:sink-rules (vec sink-rules)
   :deny-rules (vec deny-rules)
   :pattern-rules (vec pattern-rules)
   :analyzers (vec analyzers)})

;; ---- Matching ----

(defn- match-value?
  "Regex matchers search within the value (`re-find`): a pattern rule should fire
   when the dangerous form appears anywhere in an argument, not only when it is
   the whole argument."
  [expected actual]
  (cond
    (instance? java.util.regex.Pattern expected)
    (and (string? actual) (boolean (re-find expected actual)))

    (fn? expected) (boolean (expected actual))

    :else (= expected actual)))

(defn rule-matches?
  "True when a sink/deny rule applies to `call`."
  [{:keys [args target] rule-tool :tool} call]
  (and (or (nil? rule-tool) (= rule-tool (:tool call)))
       (or (nil? target) (= target (:target call)))
       (every? (fn [[k expected]] (match-value? expected (get (:args call) k)))
               args)))

(defn- pattern-rule-matches?
  [{:keys [pattern arg] rule-tool :tool} call]
  (and (or (nil? rule-tool) (= rule-tool (:tool call)))
       (match-value? pattern (get-in call [:args arg]))))

;; ---- Decisions ----

(def ^:private effect-rank
  {:sake.decision/ALLOW 1
   :sake.decision/ASK 2
   :sake.decision/DENY 3})

(defn- coalesce
  "Most restrictive wins (§DP-2); reason codes accumulate."
  [decisions]
  (let [decisions (remove nil? decisions)]
    (if (empty? decisions)
      {:effect :sake.decision/ALLOW :reason-codes [] :prompt? false}
      (let [effect (apply max-key effect-rank (map :effect decisions))]
        {:effect effect
         :reason-codes (vec (distinct (mapcat :reason-codes decisions)))
         :prompt? (boolean (some :prompt? decisions))
         :prompt (some :prompt decisions)}))))

(defn- rule-reason-code
  "A `:sake.pack-rule/<id>` keyword identifying which rule fired."
  [rule]
  (keyword "sake.pack-rule" (name (:id rule))))

(defn- audit-analyzer-failure!
  "Record a failed analyzer (§DP-7). Best effort: the decision already fails
   closed, so an audit failure must not change it, and `write-ahead!` records
   the failure itself."
  [opts analyzer-id kind error]
  (when-let [auditor (:auditor opts)]
    (try
      (audit/write-ahead! auditor
                          (audit/record :event-type :sake.event/GUARDRAIL_DECISION
                                        :run-id (:run-id opts)
                                        :principal (:principal opts)
                                        :decision :sake.decision/DENY
                                        :details {:analyzer analyzer-id
                                                  :failure kind
                                                  :error (some-> error .getMessage)}))
      (catch Throwable _ nil))))

(defn- analyzer-decision
  "Run one analyzer under its budget. Returns nil, a decision, or a fail-closed
   Deny on error/timeout."
  [[analyzer outcome] opts]
  (case (:status outcome)
    :ok
    (let [result (:value outcome)]
      (when (map? result)
        {:effect (:effect result)
         :reason-codes (vec (:reason-codes result))
         :prompt? (or (:prompt? result) (= :sake.decision/ASK (:effect result)))}))
    :timeout
    (do (audit-analyzer-failure! opts (:id analyzer) :timeout nil)
        {:effect :sake.decision/DENY
         :reason-codes [:sake.guardrail/ANALYZER_ERROR]
         :prompt? false})

    :error
    (do (audit-analyzer-failure! opts (:id analyzer) :error (:error outcome))
        {:effect :sake.decision/DENY
         :reason-codes [:sake.guardrail/ANALYZER_ERROR]
         :prompt? false})

    nil))

(defn evaluate
  "Evaluate a pack policy against a call (§DP-7).

   Returns a Decision-shaped map `{:effect, :reason-codes, :prompt?}` for merging
   with the kernel decision (most restrictive wins). Options: `:view` (passed to
   analyzers), `:auditor`, `:run-id`, `:principal`.

   Composition is narrow-only: a pack can add `Ask` or `Deny`, never `Allow`
   over a kernel `Deny`/`Ask`, because the caller merges most-restrictively."
  [policy call & {:keys [view auditor run-id principal]}]
  (let [opts {:auditor auditor :run-id run-id :principal principal}
        deny-rule (first (filter #(rule-matches? % call) (:deny-rules policy)))
        sink-rule (first (filter #(rule-matches? % call) (:sink-rules policy)))
        pattern-rule (first (filter #(pattern-rule-matches? % call) (:pattern-rules policy)))
        analyzer-outcomes
        (mapv (fn [analyzer]
                [analyzer (supervised/call-with-timeout
                           #((:fn analyzer) call view)
                           (:timeout-ms analyzer))])
              (:analyzers policy))
        decisions [(when deny-rule
                     {:effect :sake.decision/DENY
                      :reason-codes [:sake.guardrail/PACK_DENY_RULE
                                     (rule-reason-code deny-rule)]
                      :prompt? false})
                   (when sink-rule
                     {:effect :sake.decision/ASK
                      :reason-codes [:sake.guardrail/PACK_SINK_RULE
                                     (rule-reason-code sink-rule)]
                      :prompt? true
                      :prompt (str "pack sink rule " (:id sink-rule))})
                   (when pattern-rule
                     {:effect :sake.decision/ASK
                      :reason-codes [:sake.guardrail/DESTRUCTIVE_PATTERN
                                     (rule-reason-code pattern-rule)]
                      :prompt? true
                      :prompt (str "pack pattern rule " (:id pattern-rule))})
                   (mapv #(analyzer-decision % opts) analyzer-outcomes)]]
    (coalesce (flatten decisions))))

;; ---- Risk labels (§DP-3, §DP-7) ----

(defn raise-risk
  "Return the raised risk — packs may only raise (§DP-7).

   Throws on an attempt to lower a risk or on an unknown label: silently
   accepting either would let a pack understate what a tool does."
  [current declared]
  (let [current-rank (tool/rank current)   ; throws on an unknown label
        declared-rank (tool/rank declared)]
    (when (< declared-rank current-rank)
      (throw (ex-info (str "Pack may not lower a tool risk: " current " -> " declared)
                      {:type :risk-lowering
                       :current current
                       :declared declared})))
    declared))

(defn effective-risk
  "The effective risk of a tool: the kernel declaration raised by every pack
   raise (§DP-2: most restrictive wins)."
  [kernel-risk & pack-risks]
  (reduce raise-risk kernel-risk pack-risks))
