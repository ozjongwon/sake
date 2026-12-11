(ns moca.interceptor
  "pre_tool_use interceptors (§EV-1, §EV-5 of docs/ARCHITECTURE.md).

   Interceptors are synchronous, ordered, time-limited hooks that run after
   authorization and confidentiality allow, immediately before execution. They
   may only **tighten**: add `Deny` or `Ask`, or rewrite the call so it is
   authorized again as the call that will actually run.

   Two rules make 'tighten-only' structural rather than a convention:

   - a `TIGHTEN` carrying `Allow` (or anything that would relax the kernel
     decision) is treated as a malformed/hostile result, not applied
   - the accumulated effect is merged against the kernel decision with
     `Deny > Ask > Allow`, so no sequence of interceptor results can widen it

   A `REWRITE` stops the run: the dispatcher must send the new call back
   through validate \u2192 [G] \u2192 [P] \u2192 [C], then run interceptors again."
  (:require [moca.config :as cfg]
            [moca.supervised :as supervised]))

;; ---- Result and category vocabulary ----

(def actions
  #{:moca.interceptor/ALLOW
    :moca.interceptor/TIGHTEN
    :moca.interceptor/REWRITE})

(def categories
  #{:security :ux})

(def ^:private effect-rank
  {:moca.decision/ALLOW 1
   :moca.decision/ASK 2
   :moca.decision/DENY 3})

(defn- rank
  "Unknown effects rank as most restrictive: an unrecognized value must never
   be able to relax a decision."
  [effect]
  (get effect-rank effect 3))

(defn tighten
  "Merge a tightening effect into a decision (§EV-1, §DP-2). Most restrictive
   wins, so this can add `Deny`/`Ask` and can never relax either."
  [decision {:keys [effect reason-codes]}]
  (let [current (:effect decision)
        merged (if (>= (rank effect) (rank current)) effect current)]
    {:effect merged
     :reason-codes (vec (distinct (concat (:reason-codes decision) reason-codes)))
     :prompt? (or (:prompt? decision) (= merged :moca.decision/ASK))}))

;; ---- Interceptor protocol (§EV-1, §EV-5) ----

(defprotocol Interceptor
  "A synchronous, ordered, tighten-only hook that runs before a tool executes."
  (before-tool-use [this call view]
                   "Return {:action :moca.interceptor/ALLOW},
                    {:action :moca.interceptor/TIGHTEN, :effect kw, :reason-codes [..]},
                    or {:action :moca.interceptor/REWRITE, :call new-call}.")
  (interceptor-name [this])
  (category [this]
            ":security fails closed on error or timeout; :ux is skipped and
             recorded (§7).")
  (timeout-ms [this]))

(defn make-interceptor
  "Build an interceptor.

   Options: :category (:security | :ux, default :ux), :timeout-ms (defaults to
   `cfg/interceptor-timeout-ms`), :version, and :before-fn.

   Defaulting to `:ux` is deliberate: a hook added carelessly should fail open
   (skipped) rather than take the run down; security hooks must opt in."
  [name & {:keys [category timeout-ms version before-fn]
           :or {category :ux
                timeout-ms cfg/interceptor-timeout-ms
                version 1
                before-fn (fn [_call _view] {:action :moca.interceptor/ALLOW})}}]
  (when-not (contains? categories category)
    (throw (ex-info (str "Unknown interceptor category: " category)
                    {:category category})))
  {:name name
   :category category
   :timeout-ms timeout-ms
   :version version
   :before-fn before-fn})

(extend-protocol Interceptor
  clojure.lang.IPersistentMap
  (before-tool-use [this call view]
    ((:before-fn this) call view))
  (interceptor-name [this] (:name this))
  (category [this] (:category this))
  (timeout-ms [this] (:timeout-ms this)))

;; ---- Running interceptors ----

(defn- fail-closed-decision
  "A security hook failed, so the call does not run (§GR-2, §EV-1)."
  []
  {:effect :moca.decision/DENY
   :reason-codes [:moca.guardrail/GUARDRAIL_ERROR]
   :prompt? false})

(defn- failure
  "Record a hook failure. Security hooks fail closed and stop the pipeline;
   ux hooks are skipped and the kernel decision stands (§7)."
  [acc interceptor kind]
  (let [acc (update acc :failures conj {:name (interceptor-name interceptor)
                                        :kind kind})]
    (if (= :security (category interceptor))
      (reduced (assoc acc
                      :decision (fail-closed-decision)
                      :failed-closed? true))
      acc)))

(defn run
  "Run interceptors in declared order over a call and a kernel decision.

   Returns
     {:decision <decision>   final decision, never less restrictive than input
      :call <call>           the call to execute (rewritten if requested)
      :rewrite? <bool>       true if an interceptor asked for a rewrite: the
                             caller must re-enter validate \u2192 [G] \u2192 [P] \u2192 [C]
      :failures [<map>]      skipped/failed hooks, for the audit record
      :failed-closed? <bool> true if a security hook failed}"
  [interceptors call kernel-decision view]
  (let [step
        (fn [acc interceptor]
          (if (:rewrite? acc)
            ;; A rewritten call must be re-authorized before more hooks opine.
            (reduced acc)
            (let [outcome (supervised/call-with-timeout
                           #(before-tool-use interceptor call view)
                           (timeout-ms interceptor))]
              (case (:status outcome)
                :ok
                (let [{:keys [action] :as result} (:value outcome)]
                  (cond
                    (= :moca.interceptor/ALLOW action)
                    acc

                    (and (= :moca.interceptor/TIGHTEN action)
                         (#{:moca.decision/ASK :moca.decision/DENY} (:effect result)))
                    (assoc acc :decision (tighten (:decision acc) result))

                    (= :moca.interceptor/REWRITE action)
                    (if (map? (:call result))
                      (assoc acc :call (:call result) :rewrite? true)
                      (failure acc interceptor :malformed))

                    ;; A TIGHTEN that allows, an unknown action, or a malformed
                    ;; result: a widening attempt is not applied.
                    :else
                    (failure acc interceptor :malformed)))

                :timeout
                (failure acc interceptor :timeout)

                :error
                (failure acc interceptor :error)))))
        result (reduce step
                       {:decision kernel-decision
                        :call call
                        :rewrite? false
                        :failures []
                        :failed-closed? false}
                       interceptors)]
    (update result :failed-closed? boolean)))
