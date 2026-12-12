(ns sake.loop
  "Core Loop result indicators (§3.1 of docs/ARCHITECTURE.md).
   Result of process-turn: DENIED, ASKED, or a ToolResult.")

(defn results
  "Result of process-turn: a tool result, or DENIED / ASKED / REJECTED /
   BLOCKED / ABORTED. The tool-call path itself lives in `sake.dispatcher`."
  []
  #{:sake.loop/DENIED
    :sake.loop/ASKED
    :sake.loop/REJECTED
    :sake.loop/BLOCKED
    :sake.loop/ABORTED})
