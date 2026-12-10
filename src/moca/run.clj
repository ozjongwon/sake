(ns moca.run
  "Run statuses (§5 of docs/ARCHITECTURE.md).")

(defn statuses []
  #{:moca.run/RUNNING
    :moca.run/COMPLETED
    :moca.run/STOPPED
    :moca.run/ABORTED})
