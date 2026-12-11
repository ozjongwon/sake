(ns moca.mode
  "Operating modes (§4.2 of docs/ARCHITECTURE.md).
   Plan (read-only), Edit (default), Bypass (contained sandbox effects only).")

(def plan :moca.mode/PLAN)
(def edit :moca.mode/EDIT)
(def bypass :moca.mode/BYPASS)

(defn modes []
  #{plan edit bypass})
