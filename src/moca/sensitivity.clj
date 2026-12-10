(ns moca.sensitivity
  "Sensitivity levels (§5, §CF-2 of docs/ARCHITECTURE.md).
   Monotonic confidentiality labels: PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII.")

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
