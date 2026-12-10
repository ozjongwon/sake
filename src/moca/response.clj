(ns moca.response
  "LLM response kinds (§3.1 of docs/ARCHITECTURE.md).
   The LLM returns either a final answer or a tool call per turn.")

(defn kinds []
  #{:moca.response/FINAL_ANSWER
    :moca.response/TOOL_CALL})
