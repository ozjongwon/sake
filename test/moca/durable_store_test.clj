(ns moca.durable-store-test
  (:require [clojure.test :as t]
            [moca.durable-store :as ds]))

(def tmp-dir (java.io.File. (System/getProperty "java.io.tmpdir") "moca-durable-test"))

(t/deftest ds-protocol-exists
  (t/testing "DurableStore protocol/interface is defined"
    (t/is (not (nil? ds/DurableStore)))))

(t/deftest fs-implementation-writes-and-reads
  (t/testing "FS DurableStore can commit and recover run state"
    (let [store (ds/fs-store tmp-dir)
          run-id "run-1"
          state {:run-id run-id :status :moca.run/RUNNING :iteration 3}]
      (ds/commit! store run-id state)
      (let [recovered (ds/fetch store run-id)]
        (t/is (= :moca.run/RUNNING (:status recovered)))
        (t/is (= 3 (:iteration recovered)))))))

(t/deftest fs-commit-before-completed-semantics
  (t/testing "committed state is durable: read returns what was committed"
    (let [store (ds/fs-store tmp-dir)
          run-id "run-2"]
      (ds/commit! store run-id {:status :moca.run/COMPLETED})
      (t/is (= :moca.run/COMPLETED (:status (ds/fetch store run-id)))))))
