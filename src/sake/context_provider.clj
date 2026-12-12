(ns sake.context-provider
  "Context providers and skills (§DP-5, §DP-6).

   A context provider is external input with a time budget: it runs read-only,
   is cut off when it overruns, and emits only into the request tail as escaped
   UNTRUSTED data (§CX-4). Its self-declared `:harness-computed?` is a request
   the assembler may honour, never a verdict — only
   `sake.context-manager/harness-tail-entry` mints trust.

   A skill contributes two separate things: metadata (`name`, `description`)
   that may appear in the stable prefix, and a body that is loaded on demand
   into a non-system message and audited every time. Trust comes from the
   harness having configured the skill *and* verified its digest; a skill's own
   `:trusted?` is a claim about itself. `allowed-tools` narrows through the
   kernel's single narrowing stack (§DP-6), so activating a skill can remove
   tools and never add one — nor grant a scope or an approval."

  (:require [clojure.string :as str]
            [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.pack-registry :as pack-registry]
            [sake.supervised :as supervised]))

;; ---- Context providers (§DP-5) ----

(defn make-context-provider
  "Build a context provider (§DP-5).

   `:fn` receives a read-only view of the context and returns the value that
   belongs in the tail. Both limits are defaulted at the point of use rather
   than with `:or`, which does not fire for an explicitly passed `nil`: a pack
   forwarding a missing value must not be able to remove its own budget."
  [& {:keys [name timeout-ms max-chars required-for-safety? harness-computed?]
      :as declared}]
  {:name name
   ;; Looked up rather than destructured: a local named `fn` would shadow
   ;; `clojure.core/fn` for the default below.
   :fn (or (:fn declared) (fn [_] ""))
   :timeout-ms (or timeout-ms cfg/context-provider-timeout-ms)
   :max-chars (or max-chars cfg/context-provider-max-chars)
   :required-for-safety? (boolean required-for-safety?)
   :harness-computed? (boolean harness-computed?)})

(defn- truncate
  [content max-chars]
  (if (> (count content) max-chars)
    {:content (str (subs content 0 max-chars) cfg/truncation-marker)
     :truncated? true}
    {:content content :truncated? false}))

(defn- failure-detail
  [outcome timeout-ms]
  (case (:status outcome)
    :timeout (str "timed out after " timeout-ms "ms")
    :error (str "failed: " (or (some-> ^Throwable (:error outcome) .getMessage)
                               "unknown error"))
    ""))

(defn invoke-provider
  "Invoke one context provider under its time budget and length cap (§DP-5).

   Returns
   {:name, :content, :truncated?, :trust, :harness-computed?, :error?,
    :omit?, :required-for-safety?}.

   Failure semantics (§DP-5): a `required_for_safety` provider that fails or
   times out throws — silently omitting critical state is the failure the
   requirement names. Any other failure omits the block (`:omit? true`) and
   leaves an UNTRUSTED diagnostic in `:content` for the caller to emit as a
   notice. `:trust` is always UNTRUSTED."
  ([provider] (invoke-provider provider {}))
  ([provider context]
   (let [timeout-ms (or (:timeout-ms provider) cfg/context-provider-timeout-ms)
         max-chars  (or (:max-chars provider) cfg/context-provider-max-chars)
         required?  (boolean (:required-for-safety? provider))
         outcome    (supervised/call-with-timeout
                     (fn [] ((:fn provider) (supervised/readonly-view context)))
                     timeout-ms)
         failed?    (not= :ok (:status outcome))
         detail     (failure-detail outcome timeout-ms)]
     (when (and failed? required?)
       (throw (ex-info (str "Required context provider " (:name provider) " "
                            detail " (§DP-5)")
                       {:type :sake.context-provider/REQUIRED_PROVIDER_FAILED
                        :provider (:name provider)
                        :reason (:status outcome)})))
     (let [{:keys [content truncated?]}
           (if failed?
             (truncate (str "Provider " (:name provider) " " detail) max-chars)
             (truncate (str (:value outcome)) max-chars))]
       {:name (:name provider)
        :content content
        :truncated? truncated?
        :harness-computed? (boolean (:harness-computed? provider))
        :trust :sake.trust/UNTRUSTED
        :error? failed?
        :omit? (and failed? (not required?))
        :required-for-safety? required?}))))

(defn provider-error-event
  "The event a provider failure must emit (§DP-5: `context_provider_error`).

   Nil when nothing failed, so the caller can `when-let` it rather than test a
   flag and forget."
  [result]
  (when (:error? result)
    {:event_type :sake.event/CONTEXT_PROVIDER_ERROR
     :provider (:name result)
     :required_for_safety (:required-for-safety? result)
     :omitted (:omit? result)}))

(defn emit-tail
  "Invoke a provider and produce its request-tail entry (§DP-5, §CX-4).

   Returns `{provider-name {:value content}}` to merge into `:tail-state`, or
   `{}` when the block must be omitted. The entry is a bare value on purpose:
   the tail serializer labels anything that did not come from
   `harness-tail-entry` UNTRUSTED and escapes it, which is exactly right for
   provider text — including text that looks like a tag."
  ([provider] (emit-tail provider {}))
  ([provider context]
   (let [result (invoke-provider provider context)]
     (if (:omit? result)
       {}
       {(:name provider) {:value (:content result)}}))))

;; ---- Skills (§DP-6) ----

(defn make-skill
  "Build a skill definition (§DP-6).

   `:grants-*` are declared so that a skill asking for them is visible and
   refusable; nothing in this namespace reads them into a decision, because a
   skill MUST NOT grant any tool, scope, or approval."
  [& {:keys [name description body allowed-tools trusted? digest-verified?
             grants-tools grants-scopes grants-approvals]}]
  {:name name
   :description description
   :body body
   :allowed-tools (set (or allowed-tools #{}))
   :trusted? (boolean trusted?)
   :digest-verified? (boolean digest-verified?)
   :grants-tools (set (or grants-tools #{}))
   :grants-scopes (set (or grants-scopes #{}))
   :grants-approvals (set (or grants-approvals #{}))})

(defn make-skill-catalog
  "Build a skill catalog (§DP-6).

   `:auditor` is the `sake.audit` auditor skill loads are written through. A
   catalog without one still returns each record to its caller, but persists
   nothing: the caller is the only place that knows where the log lives."
  [& {:keys [skills auditor]}]
  {:skills (vec (or skills []))
   :auditor auditor})

(defn catalog-skill-names
  "Skill names in the catalog (§DP-6 — the prefix advertises skills by name)."
  [catalog]
  (map :name (:skills catalog)))

(defn find-skill
  "The catalog entry for `skill-name`, or nil."
  [catalog skill-name]
  (first (filter #(= (:name %) skill-name) (:skills catalog))))

(defn skill-trust
  "Trust of a skill's metadata and body (§DP-6).

   Both bits are required: a pack declares `:trusted?` about itself, so it is
   the digest verification that makes the claim mean anything."
  [skill]
  (if (and (:trusted? skill) (:digest-verified? skill))
    :sake.trust/TRUSTED
    :sake.trust/UNTRUSTED))

(defn- label
  [v]
  (if (keyword? v) (name v) (str v)))

(defn catalog-entries
  "The catalog as the harness may render it: name, description, and where the
   metadata came from. Bodies are absent — that is what on-demand means."
  [catalog]
  (mapv (fn [{:keys [name description] :as skill}]
          {:name name
           :description description
           :trust (skill-trust skill)})
        (:skills catalog)))

(defn prefix-catalog
  "Render the catalog for the stable prefix (§DP-6, §CX-2).

   Name and description appear only while the metadata is harness-configured
   *and* digest-verified. A workspace skill's description is attacker-authored
   text, so rendering it here would put external content in a trusted slot;
   only its name — the handle the model needs to ask for the body — survives.
   No body appears here, trusted or not."
  [catalog]
  (str/join "\n"
            (map (fn [{:keys [name description trust]}]
                   (if (= :sake.trust/TRUSTED trust)
                     (str "- " (label name) ": " description)
                     (str "- " (label name))))
                 (catalog-entries catalog))))

(defn load-skill-body
  "Load a skill body on demand (§DP-6) and audit the load.

   Returns {:skill-name, :found?, :body, :trust, :trusted?, :audit}. The body is
   for a non-system message, and its trust is the metadata trust, so a workspace
   skill's body arrives as data rather than as instructions.

   `:audit` is the record — persisted when the catalog carries an auditor, and
   returned either way, because a load recorded nowhere is a gap in the log and
   the caller may still be able to write it."
  [catalog skill-name]
  (let [skill (find-skill catalog skill-name)
        trust (skill-trust skill)
        record (audit/record :event-type :sake.event/SKILL_LOADED
                             :details {:skill_name (label skill-name)
                                       :trust (label trust)
                                       :found (some? skill)})
        written (when-let [auditor (:auditor catalog)]
                  (audit/write-ahead! auditor record))]
    {:skill-name skill-name
     :found? (some? skill)
     :body (:body skill)
     :trust trust
     :trusted? (= :sake.trust/TRUSTED trust)
     :audit (or written record)}))

(defn skill-narrows-tools?
  "True when a skill declares `allowed-tools` (§DP-6)."
  [skill]
  (boolean (seq (:allowed-tools skill))))

(def grant-request-labels
  "The grants a skill can ask for, and the key each is reported under."
  {:grants-tools :tools
   :grants-scopes :scopes
   :grants-approvals :approvals})

(defn skill-grant-requests
  "What a skill is asking to be granted (§DP-6).

   Reported, never applied: `activate-skill` returns this so the caller can
   audit the refusal, and no code path reads it into a decision."
  [skill]
  (into {}
        (keep (fn [[k label-key]]
                (when (seq (get skill k))
                  [label-key (vec (sort (get skill k)))])))
        grant-request-labels))

(defn activate-skill
  "Activate a skill for one step (§DP-6).

   Returns
   {:stack, :active-tools, :skill-name, :body, :trust, :refused-grants, :audit}.

   Activation can only narrow: a declared `allowed-tools` is intersected with
   the active set through the kernel's single narrowing stack
   (`sake.pack-registry`), and the grants a skill asks for are reported rather
   than applied. The body is loaded — and audited — here, so the prefix never
   has to carry it."
  [catalog skill-name stack]
  (let [{:keys [body trust audit]} (load-skill-body catalog skill-name)
        skill (find-skill catalog skill-name)
        stack' (if (skill-narrows-tools? skill)
                 (pack-registry/push-frame stack (:allowed-tools skill))
                 stack)]
    {:stack stack'
     :active-tools (pack-registry/active-tools stack')
     :skill-name skill-name
     :body body
     :trust trust
     :refused-grants (skill-grant-requests skill)
     :audit audit}))

(defn deactivate-skill
  "Exit a skill step (§DP-6): pop the frame it pushed.

   The frames are a stack, not a set of claims: popping is the only way out, so
   an exit cannot leave the baseline narrowed, and it cannot pop past the
   baseline into an empty tool set."
  [stack]
  (pack-registry/pop-frame stack))
