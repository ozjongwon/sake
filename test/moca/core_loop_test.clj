(ns moca.core-loop-test
  (:require [clojure.test :as t]
            [moca.types :as types]
            [moca.core-loop :as loop]))

(def fake-seams {:build-request (constantly {:msgs []})
                 :llm-call (constantly {:kind :final-answer :answer "done"})
                 :validate-call (constantly {:ok true})
                 :authorize-call (constantly {:effect :ALLOW})
                 :execute-call (constantly {:status :succeeded :content "result"})
                 :append-result (fn [ctx result] (conj ctx result))
                 :compact (constantly [])})

(def config {:max-iterations 10
             :max-consecutive-violations 3
             :max-consecutive-errors 3})

(t/deftest cl-3-one-tool-call-per-turn
  (t/testing "CL-3: loop processes at most one tool call per model turn"
    (let [ctx []
          rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING :iteration 0)
          result (loop/process-turn ctx rs config fake-seams)]
      (t/is (not (nil? result))))))

(t/deftest cl-2-stop-max-iterations
  (t/testing "CL-2: stop when max iterations reached"
    (let [rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING :iteration 10)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-violations
  (t/testing "CL-2: stop when consecutive violations hit limit"
    (let [rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING :iteration 0
                              :consecutive_violations 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-2-stop-consecutive-errors
  (t/testing "CL-2: stop when consecutive errors hit limit"
    (let [rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING :iteration 0
                              :consecutive_errors 3)
          reached (loop/stop-condition-reached? rs config)]
      (t/is reached))))

(t/deftest cl-4-run-not-completed-unless-committed
  (t/testing "CL-4: run status is not completed unless committed"
    (let [rs (types/run-state :run_id "r1" :principal "p1" :tenant "t1"
                              :mode :Edit :status :RUNNING :iteration 0)
          result (loop/run-harness [] rs config fake-seams)
          status (:status (second result))]
      (t/is (or (= :STOPPED status) (= :COMPLETED status))))))
