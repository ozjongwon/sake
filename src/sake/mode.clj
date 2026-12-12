(ns sake.mode
  "Operating modes (§4.2 of docs/ARCHITECTURE.md).
   Plan (read-only), Edit (default), Bypass (contained sandbox effects only).")

(def plan :sake.mode/PLAN)
(def edit :sake.mode/EDIT)
(def bypass :sake.mode/BYPASS)

(defn modes []
  #{plan edit bypass})
