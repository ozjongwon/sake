(ns moca.tool
  "Tool risk levels (§5 of docs/ARCHITECTURE.md).
   Risk: READ_ONLY < WRITE < DESTRUCTIVE < EXTERNAL_EFFECT.")

(def risk-levels
  {:moca.tool/READ_ONLY 0
   :moca.tool/WRITE 1
   :moca.tool/DESTRUCTIVE 2
   :moca.tool/EXTERNAL_EFFECT 3})

(defn levels []
  (keys risk-levels))

(defn rank [risk]
  (or (get risk-levels risk)
      (throw (ex-info (str "Unknown tool risk: ") {:risk risk}))))
