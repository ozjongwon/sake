(ns moca.checkpoint
  "Checkpoint statuses (§CK-1, §CK-4 of docs/ARCHITECTURE.md).")

(defn statuses []
  #{:moca.checkpoint/PENDING
    :moca.checkpoint/CONSUMED
    :moca.checkpoint/DENIED
    :moca.checkpoint/EXPIRED
    :moca.checkpoint/REVOKED})
