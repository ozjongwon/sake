(ns moca.tool
  "Tool risk levels (§5 of docs/ARCHITECTURE.md).
   Risk: READ_ONLY < WRITE < DESTRUCTIVE < EXTERNAL_EFFECT.")

(defn levels []
  #{:moca.tool/READ_ONLY
    :moca.tool/WRITE
    :moca.tool/DESTRUCTIVE
    :moca.tool/EXTERNAL_EFFECT})

(defn rank
  [risk]
  (case risk
    :moca.tool/READ_ONLY 0
    :moca.tool/WRITE 1
    :moca.tool/DESTRUCTIVE 2
    :moca.tool/EXTERNAL_EFFECT 3
    (throw (ex-info (str "Unknown tool risk: ") {:risk risk}))))
