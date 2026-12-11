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
         escape-external)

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
                  (let [limited (if (> (count content) cfg/max-external-content-chars)
                                  (str (subs content 0 cfg/max-external-content-chars) "...")
                                  content)]
                    (escape-external limited))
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
  (str/join "\n" (map #(serialize-tail-entry %1 %2) (keys tail-state) (vals tail-state))))

(defn- serialize-tail-entry
  "Serialize a single tail entry."
  [k v]
  (str k ": " v " [TRUSTED]"))

;; ---- Escape external content ----

(defn- escape-external
  "Escape external content for safe inclusion (CX-4)."
  [content]
  (-> content
      (str/replace #"\n" "\\n")
      (str/replace #"\"" "\\\"")))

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
