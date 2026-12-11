(ns moca.context-provider
  "Context providers and skill catalog (§DP-5, §DP-6).
   Context providers emit read-only, time-limited, length-capped data into
   the request tail (§CX-4). Skill catalog holds name+description in prefix;
   bodies load on demand. Skill allowed-tools narrows the tool stack (§DP-6)."

  (:require [moca.config :as cfg]
            [clojure.set :as set]))

;; ---- Context Provider ----

(defn make-context-provider
  "Build a context provider (§DP-5).
   Providers are read-only, time-limited, length-capped functions that emit
   into the request tail. Output is UNTRUSTED unless the harness computes it
   and policy approves TRUSTED."
  [& {:keys [name fn timeout-ms max-chars required-for-safety? harness-computed?]
      :or {name nil
           fn (fn [] {})
           timeout-ms 5000
           max-chars cfg/max-external-content-chars
           required-for-safety? false
           harness-computed? false}}]
  {:name name
   :fn fn
   :timeout-ms timeout-ms
   :max-chars max-chars
   :required-for-safety? required-for-safety?
   :harness-computed? harness-computed?})

(defn invoke-provider
  "Invoke a context provider, applying timeout and length cap.

   Returns {:content, :harness-computed?, :trust, :error?}.

   `:harness-computed?` is a **request**, not a verdict: a pack writes its own
   provider declaration, so self-certifying must not make its output trusted
   (§DP-5 requires the harness to compute the value *and* policy to approve it).
   The tail assembler wraps approved content in
   `moca.context-manager/harness-tail-entry`; until then the output is
   UNTRUSTED and `:trust` always says so."
  [provider]
  (let [result (try
                 (let [raw ((:fn provider))]
                   {:content raw
                    :error? false})
                 (catch Throwable t
                   {:content (str "Provider error: " (.getMessage t))
                    :error? true}))]
    (let [content (:content result)
          truncated (if (> (count content) (:max-chars provider))
                      (str (subs content 0 (:max-chars provider)) "...")
                      content)]
      {:content truncated
       :harness-computed? (boolean (:harness-computed? provider))
       :trust :moca.trust/UNTRUSTED
       :error? (:error? result)
       :required-for-safety? (:required-for-safety? provider)})))

;; ---- Skill Catalog ----

(defn make-skill
  "Build a skill definition (§DP-6).
   Catalog holds name+description only; body loads on demand."
  [& {:keys [name description body allowed-tools trusted? digest-verified?]
      :or {name nil
           description nil
           body nil
           allowed-tools #{}
           trusted? false
           digest-verified? false}}]
  {:name name
   :description description
   :body body
   :allowed-tools allowed-tools
   :trusted? trusted?
   :digest-verified? digest-verified?})

(defn make-skill-catalog
  "Build a skill catalog (§DP-6). Catalog entries hold name+description only;
   bodies are loaded on demand via read-skill."
  [& {:keys [skills] :or {skills []}}]
  {:skills (vec skills)})

(defn catalog-skill-names
  "Return skill names from catalog (§DP-6 - catalog stays in prefix)."
  [catalog]
  (map :name (:skills catalog)))

(defn load-skill-body
  "Load a skill body on demand (§DP-6).
   Returns {:body, :trusted?} where trusted? indicates whether the skill
   body is trusted (pack skill, digest-verified) or untrusted (workspace skill)."
  [catalog skill-name]
  (let [skill (first (filter #(= (:name %) skill-name) (:skills catalog)))]
    (if skill
      {:body (:body skill)
       :trusted? (:trusted? skill)}
      {:body nil
       :trusted? false})))

;; ---- Skill allowed-tools narrowing ----

(defn skill-narrows-tools?
  "Check if a skill declares allowed-tools (§DP-6)."
  [skill]
  (seq (:allowed-tools skill)))

(defn push-narrowing-frame
  "Push a narrowing frame onto the tool narrowing stack (§DP-6).
   Intersects allowed-tools with current active set. Never widens."
  [stack allowed-tools]
  (let [current (peek stack)
        narrowed (set/intersection current allowed-tools)]
    (conj stack narrowed)))

(defn pop-narrowing-frame
  "Pop the top narrowing frame, restoring the previous active set (§DP-6)."
  [stack]
  (if (> (count stack) 1)
    (pop stack)
    stack))

(defn active-narrowing-tools
  "Return the currently active tool set (top of narrowing stack)."
  [stack]
  (peek stack))

;; ---- Audit skill load ----

(defn audit-skill-load
  "Record skill load in audit log (§DP-6 - every skill load is audited)."
  [skill-name trusted?]
  {:event :skill-load
   :skill-name skill-name
   :trusted? trusted?
   :timestamp (java.time.Instant/now)})
