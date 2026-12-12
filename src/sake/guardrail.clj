(ns sake.guardrail
  "Guardrail violation actions and reason codes (§GR-1–GR-4 of docs/ARCHITECTURE.md).")

(defn actions []
  #{:sake.guardrail/ALLOW
    :sake.guardrail/BLOCK
    :sake.guardrail/FEED_BACK
    :sake.guardrail/ESCALATE
    :sake.guardrail/ABORT})

(defn reason-codes []
  #{:sake.guardrail/GUARDRAIL_ERROR
    :sake.guardrail/HARD_POLICY
    :sake.guardrail/PLAN_MODE_READ_ONLY
    :sake.guardrail/TAINT_RULE
    :sake.guardrail/ANALYZER_ERROR
    :sake.guardrail/PACK_SINK_RULE
    :sake.guardrail/PACK_DENY_RULE
    :sake.guardrail/DESTRUCTIVE_PATTERN})
