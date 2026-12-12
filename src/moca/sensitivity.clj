(ns moca.sensitivity
  "Sensitivity levels (§5, §CF-1, §CF-2 of docs/ARCHITECTURE.md).
   Monotonic confidentiality labels: PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII."
  (:require [moca.config :as cfg]))

(def sensitivity-levels
  {:moca.sensitivity/PUBLIC 0
   :moca.sensitivity/INTERNAL 1
   :moca.sensitivity/CONFIDENTIAL 2
   :moca.sensitivity/RESTRICTED_PHI_PII 3})

(defn levels []
  (keys sensitivity-levels))

(defn rank
  "Ordinal rank for monotonic sensitivity comparison."
  [level]
  (or (get sensitivity-levels level)
      (throw (ex-info (str "Unknown sensitivity level: " level) {:level level}))))

(defn classify
  "Assign a sensitivity label to `content` via the configured classifier
  (§CF-1).

   Delegates to `cfg/classifier` when present. Returns nil when no classifier
   is configured, or when the classifier throws — a classifier that cannot
   answer fails closed rather than poisoning ingestion with a guessed label.
   A label the rank function cannot order is also refused (nil)."
  [content]
  (when-let [classifier cfg/classifier]
    (try
      (let [label (classifier content)]
        (when (contains? sensitivity-levels label)
          label))
      (catch Throwable _ nil))))
