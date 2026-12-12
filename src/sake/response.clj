(ns sake.response
  "LLM response kinds (§3.1 of docs/ARCHITECTURE.md).
   The LLM returns either a final answer or a tool call per turn.")

(defn kinds []
  #{:sake.response/FINAL_ANSWER
    :sake.response/TOOL_CALL})
