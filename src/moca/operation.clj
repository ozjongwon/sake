(ns moca.operation
  "Operation record states (§CK-5 of docs/ARCHITECTURE.md).")

(defn states []
  #{:moca.operation/PREPARED
    :moca.operation/EXECUTING
    :moca.operation/SUCCEEDED
    :moca.operation/FAILED
    :moca.operation/UNKNOWN})
