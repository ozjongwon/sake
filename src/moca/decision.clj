(ns moca.decision
  "Decision outcomes (§PM-1 of docs/ARCHITECTURE.md).
   Allow / Ask / Deny. Deny for hard policy is not overridable.")

(defn effects []
  #{:moca.decision/ALLOW
    :moca.decision/ASK
    :moca.decision/DENY})
