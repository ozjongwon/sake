(ns sake.trust
  "Trust levels (§5 of docs/ARCHITECTURE.md).
   Marks where content came from and whether the harness trusts it.")

(defn levels []
  #{:sake.trust/TRUSTED
    :sake.trust/USER
    :sake.trust/ASSISTANT
    :sake.trust/UNTRUSTED})
