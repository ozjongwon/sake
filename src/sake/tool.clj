(ns sake.tool
  "Tool risk levels (§5 of docs/ARCHITECTURE.md).
   Risk: READ_ONLY < WRITE < DESTRUCTIVE < EXTERNAL_EFFECT.")

(def risk-levels
  {:sake.tool/READ_ONLY 0
   :sake.tool/WRITE 1
   :sake.tool/DESTRUCTIVE 2
   :sake.tool/EXTERNAL_EFFECT 3})

(defn levels []
  (keys risk-levels))

(defn rank [risk]
  (or (get risk-levels risk)
      (throw (ex-info (str "Unknown tool risk: ") {:risk risk}))))
