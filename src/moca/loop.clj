(ns moca.loop
  "Core Loop result indicators (§3.1 of docs/ARCHITECTURE.md).
   Result of process-turn: DENIED, ASKED, or a ToolResult.")

(defn results []
  #{:moca.loop/DENIED
    :moca.loop/ASKED})
