(ns moca.context-manager
  "Context Manager (§3.2, §CX-1–CX-9).
   Builds and serializes LLM requests from Context and RunState.
   Prefix stability (CX-3): deterministic serialization, fixed tool-definition
   order, no volatile values in the prefix. Tail injection (CX-4): volatile
   state injected only at the tail, external content escaped and labeled
   UNTRUSTED."

  (:require [clojure.string :as str]
            [moca.config :as cfg]))

;; ---- Build context ----

(defn build-context
  "Build an immutable context map from run state and items.
   Copies the caller's collections so the result is a snapshot, not a view:
   a mutable list or map the caller keeps holding cannot change the context
   under us (CX-3). Items are kept verbatim — normalizing content here would
   rewrite earlier turns outside compaction."
  [ctx-args]
  (let [run-id        (:run-id ctx-args)
        items         (vec (:items ctx-args []))
        fixed-tooling (vec (:fixed-tooling ctx-args []))
        tail-state    (into {} (:tail-state ctx-args {}))]
    {:run-id run-id
     :items items
     :fixed-tooling fixed-tooling
     :tail-state tail-state}))

;; ---- Declare forward references ----

(declare serialize-prefix serialize-tail
         serialize-fixed-tooling serialize-context-items serialize-context-item
         serialize-tail-state serialize-tail-entry
         tail-entry-trust tail-entry-value cap-external escape-external)

;; ---- Serialize request ----

(defn serialize-request
  "Serialize context into an LLM request string (§CX-3, §CX-4).
   Prefix contains stable, deterministic content: system prompt, tool
   definitions, context items. Tail contains volatile state only."
  [ctx]
  (let [prefix (serialize-prefix ctx)
        tail   (serialize-tail (:tail-state ctx))]
    (str prefix tail)))

(defn- serialize-prefix
  "Build the stable prefix: tool definitions + context items.
   No volatile values (CX-3)."
  [ctx]
  (str "Tool Definitions:\n"
       (serialize-fixed-tooling (:fixed-tooling ctx))
       "\nContext Items:\n"
       (serialize-context-items (:items ctx))
       "\n--- End Prefix ---\n"))

(defn- serialize-fixed-tooling
  "Serialize tool definitions in fixed order (CX-3)."
  [tooling]
  (str/join "\n" (map #(str "- " (:name %) ": " (:description % "")) tooling)))

(defn- serialize-context-items
  "Serialize context items in order (CX-3)."
  [items]
  (str/join "\n---\n" (map serialize-context-item items)))

(defn- serialize-context-item
  "Serialize a single context item (CX-4). External (UNTRUSTED) content is
   length-limited and escaped."
  [item]
  (let [content (:content item)
        content (if (= :moca.trust/UNTRUSTED (:trust item))
                  (escape-external (cap-external content))
                  content)]
    (str "[role=" (:role item)
         "] [trust=" (name (:trust item))
         "] [sensitivity=" (name (:sensitivity item))
         "]\n" content)))

(defn- serialize-tail
  "Build the tail section with volatile state only (CX-4).
   Harness-computed values are TRUSTED; external values are UNTRUSTED,
   length-limited and escaped."
  [tail-state]
  (if (empty? tail-state)
    ""
    (str "\n--- Tail (Volatile State) ---\n"
         (serialize-tail-state tail-state))))

(defn- serialize-tail-state
  "Serialize tail state with trust labels."
  [tail-state]
  (str/join "\n" (map (fn [[k v]] (serialize-tail-entry k v)) tail-state)))

(defn- serialize-tail-entry
  "Serialize one tail entry with its trust label (§CX-4, §DP-5).

   UNTRUSTED entries are capped and escaped exactly like context items, so tail
   content cannot inject a line break or fake a `[TRUSTED]` marker of its own."
  [k entry]
  (let [trust (tail-entry-trust entry)
        raw (str (tail-entry-value entry))
        content (if (= :moca.trust/TRUSTED trust)
                  raw
                  (escape-external (cap-external raw)))]
    (str k ": " content " [" (name trust) "]")))

;; ---- Trust and limiting of external content (§CX-4, §DP-5) ----

(def ^:private harness-computed-key
  "Marker minted only by `harness-tail-entry`.

   It is namespaced privately on purpose: a provider result map carries
   `:content`/`:trust`, so a caller or pack supplying tail content cannot
   produce this key by accident, and a `:trust` field is never treated as a
   verdict — only harness code that has checked policy may mint it."
  :moca.context-manager/harness-computed)

(defn harness-tail-entry
  "Wrap a tail value the harness computed from a fixed schema under policy
   approval, which is what makes it safe to render as TRUSTED (§CX-4, §DP-5).

   This is the only way to produce a trusted tail entry. Use it for RunState
   values (iteration, budget) and for provider output the deployment has
   approved; leave everything else unwrapped so it fails closed."
  [value]
  {:value value
   harness-computed-key true})

(defn harness-computed-entry?
  "True only for a value produced by `harness-tail-entry`."
  [entry]
  (and (map? entry) (true? (get entry harness-computed-key))))

(defn- tail-entry-value [entry]
  (if (map? entry)
    (cond
      (contains? entry :value) (:value entry)
      (contains? entry :content) (:content entry)
      :else entry)
    entry))

(defn- tail-entry-trust
  "Trust of a tail entry, failing closed (§DP-5).

   Only a `harness-tail-entry` is TRUSTED. Everything else is UNTRUSTED data,
   including a bare value and a provider map: forgetting to label content, or
   asserting a label yourself, must never upgrade it."
  [entry]
  (if (harness-computed-entry? entry)
    :moca.trust/TRUSTED
    :moca.trust/UNTRUSTED))

(defn- cap-external [content]
  (if (> (count content) cfg/max-external-content-chars)
    (str (subs content 0 cfg/max-external-content-chars) "...")
    content))

;; ---- Escape external content ----

(defn- escape-external
  "Escape external content so it cannot break out of its block (CX-4).

   The conventions, and why each is needed:

   - newline -> `\\n`: without it, content could start a new line and forge a
     section header (`--- End Prefix ---`) or a whole extra entry.
   - quote -> `\\\"`: keeps a value from closing a quoted span.
   - `[` / `]` -> `\\[` / `\\]`: trust, role, and sensitivity markers are
     bracketed tokens. Without this, content could contain a literal
     `[TRUSTED]` sitting next to the real label, leaving the model unable to
     tell structure from data. Escaped brackets mean every unescaped bracket
     in the request belongs to the harness.

   `clojure.string/escape` is used rather than `str/replace` with a pattern:
   `Matcher.replaceAll` treats a backslash in the replacement as an escape, so
   the replacement for a newline became a literal `n` — newlines were deleted
   instead of escaped, and quotes were left unescaped."
  [content]
  (str/escape content {\newline "\\n"
                       \" "\\\""
                       \[ "\\["
                       \] "\\]"}))

;; ---- Public API for context item creation ----

(defn make-context-item
  "Build a context item with trust/taint/provenance/sensitivity assigned
   by harness code (§CX-1)."
  [ctx-args]
  (let [id            (:id ctx-args)
        role          (:role ctx-args)
        content       (:content ctx-args)
        trust         (:trust ctx-args)
        taint-sources (into #{} (:taint-sources ctx-args #{}))
        provenance    (:provenance ctx-args)
        sensitivity   (:sensitivity ctx-args :moca.sensitivity/INTERNAL)]
    {:id id
     :role role
     :content content
     :trust trust
     :taint-sources taint-sources
     :provenance provenance
     :sensitivity sensitivity}))
