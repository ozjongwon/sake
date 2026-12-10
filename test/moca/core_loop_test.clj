(ns moca.core-loop-test
  (:require [clojure.test :as t]
            [moca.types :as types]
            [moca.core-loop :as loop]))

(defn seams-with [& {:keys [llm-call execute-call validate-call authorize-call
                              build-request append-result compact]
                    :or {llm-call (constantly {:kind :moca.response/FINAL_ANSWER
                                              :answer "done"})
                         execute-call (constantly {:status :succeeded :content "result"})
                         validate-call (constantly {:ok true})
                         authorize-call (constantly {:effect :moca.decision/ALLOW})
                         build-request (constantly {:msgs []})
                         append-result (fn [ctx result] (conj ctx result))
                         compact (constantly [])}}]
  {:build-request build-request
   :llm-call llm-call
   :validate-call validate-call
   :authorize-call authorize-call
   :execute-call execute-call
   :append-result append-result
   :compact compact})

(def config {:max-iterations 10
             :max-consecutive-violations 3
             :max-consecutive-errors 3})

(def initial-rs (types/run-state :run-id "r1" :principal "p1" :tenant "t1"
                                 :mode :moca.mode/EDIT :status :moca.run/RUNNING
                                 :iteration 0))

(t/deftest cl-3-one-tool-call-per-turn
  (t/testing "CL-3: exactly one tool call is executed per model turn"
    (let [calls (atom [])
          seams (seams-with :execute-call (fn [call] (swap! calls conj call) {:status :succeeded :content "x"})
                            :llm-call (constantly {:kind :moca.response/TOOL_CALL :call {:id "c1"}}))
          ctx []
          rs initial-rs
          {:keys [result rs stopped?]} (loop/process-turn ctx rs config seams)]
      (t/is (= 1 (count @calls)))              ; one execute-call
      (t/is (= 1 (:iteration rs)))            ; iteration advanced once
      (t/is (not stopped?))                    ; turn not stopped
      (t/is (= :succeeded (:status result))))))

(t/deftest cl-2-stop-max-iterations
  (t/testing "CL-2: stop when max iterations reached"
    (let [rs (assoc initial-rs :iteration 10)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-violations
  (t/testing "CL-2: stop when consecutive violations hit limit"
    (let [rs (assoc initial-rs :consecutive-violations 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-errors
  (t/testing "CL-2: stop when consecutive errors hit limit"
    (let [rs (assoc initial-rs :consecutive-errors 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-4-run-harness-completes-on-final-answer
  (t/testing "CL-4/CL-5: run reaches COMPLETED when LLM returns final answer"
    (let [seams (seams-with :llm-call (constantly {:kind :moca.response/FINAL_ANSWER :answer "done"}))
          [result rs] (loop/run-harness [] initial-rs config seams)]
      (t/is (= :moca.run/COMPLETED (:status rs)))
      (t/is (= "done" result)))))

(t/deftest cl-4-run-harness-stops-on-limit
  (t/testing "CL-2: run-harness reaches STOPPED when stop condition already met"
    (let [rs (assoc initial-rs :iteration 10)
          [result rs] (loop/run-harness [] rs config (seams-with))]
      (t/is (= :moca.run/STOPPED (:status rs)))
      (t/is (nil? result)))))
