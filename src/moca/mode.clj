(ns moca.mode
  "Operating modes (§4.2 of docs/ARCHITECTURE.md).
   Plan (read-only), Edit (default), Bypass (contained sandbox effects only).")

(defn modes []
  #{:moca.mode/PLAN
    :moca.mode/EDIT
    :moca.mode/BYPASS})
