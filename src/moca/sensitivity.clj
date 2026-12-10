(ns moca.sensitivity
  "Sensitivity levels (§5, §CF-2 of docs/ARCHITECTURE.md).
   Monotonic confidentiality labels: PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII.")

(defn levels []
  #{:moca.sensitivity/PUBLIC
    :moca.sensitivity/INTERNAL
    :moca.sensitivity/CONFIDENTIAL
    :moca.sensitivity/RESTRICTED_PHI_PII})

(defn rank
  "Ordinal rank for monotonic sensitivity comparison."
  [level]
  (case level
    :moca.sensitivity/PUBLIC 0
    :moca.sensitivity/INTERNAL 1
    :moca.sensitivity/CONFIDENTIAL 2
    :moca.sensitivity/RESTRICTED_PHI_PII 3
    (throw (ex-info (str "Unknown sensitivity level: " level) {:level level}))))
