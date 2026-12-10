(ns moca.trust
  "Trust levels (§5 of docs/ARCHITECTURE.md).
   Marks where content came from and whether the harness trusts it.")

(defn levels []
  #{:moca.trust/TRUSTED
    :moca.trust/USER
    :moca.trust/ASSISTANT
    :moca.trust/UNTRUSTED})
