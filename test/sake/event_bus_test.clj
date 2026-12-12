(ns sake.event-bus-test
  (:require [clojure.test :as t]
            [clojure.string :as str]
            [sake.event-bus :as eb]))

;; ---- Shared helpers ----

(defn capturing-observer [& events]
  (let [captured (atom [])]
    (reify eb/Observer
      (on-event [this event]
        (swap! captured conj event)))
    {:captured captured :observer (reify eb/Observer
                                     (on-event [this event]
                                       (swap! captured conj event)))}))

(defn throwing-observer []
  (reify eb/Observer
    (on-event [this event]
      (throw (ex-info "observer boom" {:event event})))))

;; ---- EV-2: Observers async and isolated ----

(t/deftest eb-observer-failure-does-not-affect-run
  (t/testing "EV-2: an observer that throws does not prevent other observers from receiving events"
    (let [good-captured (atom [])
          bus (eb/make-event-bus)
          good-obs (reify eb/Observer
                     (on-event [this event]
                       (swap! good-captured conj event)))
          bad-obs (throwing-observer)]
      (eb/subscribe! bus good-obs)
      (eb/subscribe! bus bad-obs)
      (eb/emit! bus {:event_type :sake.event/RUN_START :run_id "run-1"})
      (t/is (= 1 (count @good-captured))))))

(t/deftest eb-emit-returns-even-when-observer-throws
  (t/testing "EV-2: emit! returns normally even when an observer throws"
    (let [bus (eb/make-event-bus)
          bad-obs (throwing-observer)]
      (eb/subscribe! bus bad-obs)
      (t/is (nil? (eb/emit! bus {:event_type :sake.event/RUN_START :run_id "run-1"}))))))

;; ---- OB-1: Required event fields ----

(t/deftest eb-run-start-has-required-fields
  (t/testing "OB-1: run_start event carries run_id, trace_id, parent_run_id"
    (let [bus (eb/make-event-bus)
          captured (atom [])
          obs (reify eb/Observer
                (on-event [this event]
                  (swap! captured conj event)))]
      (eb/subscribe! bus obs)
      (eb/emit-run-start! bus "run-1" {:trace_id "trace-1" :parent_run_id "parent-1"})
      (let [event (first @captured)]
        (t/is (= "run-1" (:run_id event)))
        (t/is (= "trace-1" (:trace_id event)))
        (t/is (= "parent-1" (:parent_run_id event)))))))

(t/deftest eb-event-has-timestamp-and-event-type
  (t/testing "OB-2: every event has timestamp and event_type"
    (let [bus (eb/make-event-bus)
          captured (atom [])
          obs (reify eb/Observer
                (on-event [this event]
                  (swap! captured conj event)))]
      (eb/subscribe! bus obs)
      (eb/emit! bus {:event_type :sake.event/RUN_START :run_id "run-1"})
      (let [event (first @captured)]
        (t/is (number? (:timestamp event)))
        (t/is (= :sake.event/RUN_START (:event_type event)))))))

;; ---- EV-4 / OB-3: Redaction before emission ----

(t/deftest eb-payload-redacted-before-emission
  (t/testing "EV-4/OB-3: sensitive values are redacted before reaching observers"
    (let [bus (eb/make-event-bus :redact-fn (fn [e] (update e :content #(str/replace % "sk-12345678901234567890" "[REDACTED]"))))
          captured (atom [])
          obs (reify eb/Observer
                (on-event [this event]
                  (swap! captured conj event)))]
      (eb/subscribe! bus obs)
      (eb/emit! bus {:event_type :sake.event/PRE_TOOL_USE
                    :run_id "run-1"
                    :content "key=sk-12345678901234567890"})
      (let [event (first @captured)]
        (t/is (str/includes? (:content event) "[REDACTED]"))
        (t/is (not (str/includes? (:content event) "sk-12345678901234567890")))))))

;; ---- EV-6: Terminal event carries terminal status ----

(t/deftest eb-stop-event-carries-terminal-status
  (t/testing "EV-6: stop event carries completed/stopped/aborted status"
    (let [bus (eb/make-event-bus)
          captured (atom [])
          obs (reify eb/Observer
                (on-event [this event]
                  (swap! captured conj event)))]
      (eb/subscribe! bus obs)
      (eb/emit-stop! bus "run-1" :sake.run/COMPLETED {:trace_id "trace-1"})
      (let [event (first @captured)]
        (t/is (= :sake.event/STOP (:event_type event)))
        (t/is (= :sake.run/COMPLETED (:status event)))))))

(t/deftest eb-stop-event-rejects-non-terminal-status
  (t/testing "EV-6: stop event rejects non-terminal status"
    (let [bus (eb/make-event-bus)]
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (eb/emit-stop! bus "run-1" :sake.run/RUNNING {}))))))

;; ---- Event types ----

(t/deftest eb-emits-all-required-event-types
  (t/testing "Event Bus emits run_start, llm_request/response, guardrail_decision, pre/post_tool_use, stop"
    (let [bus (eb/make-event-bus)
          captured (atom [])
          obs (reify eb/Observer
                (on-event [this event]
                  (swap! captured conj event)))]
      (eb/subscribe! bus obs)
      (eb/emit-run-start! bus "run-1" {})
      (eb/emit! bus {:event_type :sake.event/LLM_REQUEST :run_id "run-1"})
      (eb/emit! bus {:event_type :sake.event/LLM_RESPONSE :run_id "run-1"})
      (eb/emit! bus {:event_type :sake.event/GUARDRAIL_DECISION :run_id "run-1"})
      (eb/emit! bus {:event_type :sake.event/PRE_TOOL_USE :run_id "run-1"})
      (eb/emit! bus {:event_type :sake.event/POST_TOOL_USE :run_id "run-1"})
      (eb/emit-stop! bus "run-1" :sake.run/COMPLETED {})
      (let [types (set (map :event_type @captured))]
        (t/is (= #{:sake.event/RUN_START
                   :sake.event/LLM_REQUEST
                   :sake.event/LLM_RESPONSE
                   :sake.event/GUARDRAIL_DECISION
                   :sake.event/PRE_TOOL_USE
                   :sake.event/POST_TOOL_USE
                   :sake.event/STOP}
                 types))))))
