(ns sake.decision
  "Decision outcomes (§PM-1 of docs/ARCHITECTURE.md).
   Allow / Ask / Deny. Deny for hard policy is not overridable.")

(defn effects []
  #{:sake.decision/ALLOW
    :sake.decision/ASK
    :sake.decision/DENY})
