(ns sake.sensitivity
  "Sensitivity levels (§5, §CF-1, §CF-2, §CF-4 of docs/ARCHITECTURE.md).
   Monotonic confidentiality labels: PUBLIC < INTERNAL < CONFIDENTIAL < RESTRICTED_PHI_PII."
  (:require [sake.audit :as audit]
            [sake.config :as cfg]
            [sake.types :as types]))

(def sensitivity-levels
  {:sake.sensitivity/PUBLIC 0
   :sake.sensitivity/INTERNAL 1
   :sake.sensitivity/CONFIDENTIAL 2
   :sake.sensitivity/RESTRICTED_PHI_PII 3})

(defn levels []
  (keys sensitivity-levels))

(defn rank
  "Ordinal rank for monotonic sensitivity comparison."
  [level]
  (or (get sensitivity-levels level)
      (throw (ex-info (str "Unknown sensitivity level: " level) {:level level}))))

(defn classify
  "Assign a sensitivity label to `content` via the configured classifier
  (§CF-1).

   Delegates to `cfg/classifier` when present. Returns nil when no classifier
   is configured, or when the classifier throws — a classifier that cannot
   answer fails closed rather than poisoning ingestion with a guessed label.
   A label the rank function cannot order is also refused (nil)."
  [content]
  (when-let [classifier cfg/classifier]
    (try
      (let [label (classifier content)]
        (when (contains? sensitivity-levels label)
          label))
      (catch Throwable _ nil))))

(defn declassify
  "Lower a sensitivity label via an approved redaction declassifier (§CF-4).

   `auditor` writes a synchronous SENSITIVITY_TRANSITION audit record
   (§EV-3) before the label is allowed to change. Returns the new (lowered)
   label on success, or nil when declassification is not permitted:

   - no `cfg/declassification-fn` is configured,
   - `to-level` is not strictly lower than `from-level` (raising or
     maintaining sensitivity is not declassification),
   - the declassifier throws (fail closed — no silent declassification),
   - the audit write fails (fail closed).

   Only deterministic/approved redaction code may declassify — never an LLM
   summary (§CF-4)."
  [auditor from-level to-level content]
  (when-let [declassifier cfg/declassification-fn]
    (when (< (types/sensitivity-rank to-level)
             (types/sensitivity-rank from-level))
      (try
        (let [redacted (declassifier content)]
          (when redacted
            (let [record (audit/record :event-type :sake.event/SENSITIVITY_TRANSITION
                                       :max-sensitivity to-level
                                       :details {:from from-level :to to-level})]
              (try
                (audit/write-ahead! auditor record)
                to-level
                (catch Throwable _ nil)))))
        (catch Throwable _ nil)))))
