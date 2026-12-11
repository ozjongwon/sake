(ns moca.guardrail
  "Guardrail violation actions and reason codes (§GR-1–GR-4 of docs/ARCHITECTURE.md).")

(defn actions []
  #{:moca.guardrail/ALLOW
    :moca.guardrail/BLOCK
    :moca.guardrail/FEED_BACK
    :moca.guardrail/ESCALATE
    :moca.guardrail/ABORT})

(defn reason-codes []
  #{:moca.guardrail/GUARDRAIL_ERROR
    :moca.guardrail/HARD_POLICY
    :moca.guardrail/PLAN_MODE_READ_ONLY
    :moca.guardrail/TAINT_RULE
    :moca.guardrail/ANALYZER_ERROR
    :moca.guardrail/PACK_SINK_RULE
    :moca.guardrail/PACK_DENY_RULE
    :moca.guardrail/DESTRUCTIVE_PATTERN})
