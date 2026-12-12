(ns moca.loop
  "Core Loop result indicators (§3.1 of docs/ARCHITECTURE.md).
   Result of process-turn: DENIED, ASKED, or a ToolResult.")

(defn results
  "Result of process-turn: a tool result, or DENIED / ASKED / REJECTED /
   BLOCKED / ABORTED. The tool-call path itself lives in `moca.dispatcher`."
  []
  #{:moca.loop/DENIED
    :moca.loop/ASKED
    :moca.loop/REJECTED
    :moca.loop/BLOCKED
    :moca.loop/ABORTED})
