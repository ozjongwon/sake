(ns user
  "Auto-loaded on REPL start (user.clj is on the classpath via :dev alias).
   Loads the example coding agent and Domain Pack namespaces for convenience."
  (:require [sake.example.coding-host :as host]
            [sake.context-manager :as cm]))

(defn coding-agent
  "Run the coding agent interactively from the REPL.
   
   Usage:
     (coding-agent \"Write hello.py\")  ; single-turn
     (coding-agent)                    ; interactive multi-turn loop"
  ([] (host/interactive-main))
  ([prompt]
   (let [item (cm/make-context-item
               {:id "user-1" :role :user
                :content prompt
                :trust :sake.trust/USER
                :taint-sources #{}
                :provenance {:source-type :user-input}
                :sensitivity :sake.sensitivity/INTERNAL})
         [result rs ctx] (host/run-agent [item] "repl-run-1" "user" "default")]
     {:result result :run-state rs :context ctx})))

(defn coding-turn
  "Run one agent turn with an existing context (for multi-turn conversations).
   
   Usage:
     (def ctx (coding-turn \"Write hello.py\" []))
     (def ctx (coding-turn \"Add goodbye\" ctx))"
  [prompt ctx]
  (let [item (cm/make-context-item
              {:id (str "user-" (java.util.UUID/randomUUID))
               :role :user
               :content prompt
               :trust :sake.trust/USER
               :taint-sources #{}
               :provenance {:source-type :user-input}
               :sensitivity :sake.sensitivity/INTERNAL})
        [result rs new-ctx] (host/run-agent (conj ctx item)
                                            "repl-run-1"
                                            "user"
                                            "default")]
    {:result result :run-state rs :context new-ctx}))

(println "SAKE example coding agent loaded.")
(println "  (coding-agent \"Write hello.py\")   ; single-turn")
(println "  (coding-agent)                     ; interactive multi-turn")
(println "  (coding-turn \"Add goodbye\" ctx)   ; multi-turn with existing ctx")
