(ns sake.durable-store-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t]
            [sake.durable-store :as ds]))

(def tmp-dir (java.io.File. (System/getProperty "java.io.tmpdir") "sake-durable-test"))

(defn- fresh-dir []
  (doto (io/file tmp-dir (str (java.util.UUID/randomUUID)))
    (.mkdirs)))

(t/deftest ds-protocol-exists
  (t/testing "DurableStore protocol/interface is defined"
    (t/is (not (nil? ds/DurableStore)))))

(t/deftest fs-implementation-writes-and-reads
  (t/testing "FS DurableStore can commit and recover run state"
    (let [store (ds/fs-store tmp-dir)
          run-id "run-1"
          state {:run-id run-id :status :sake.run/RUNNING :iteration 3}]
      (ds/commit! store run-id state)
      (let [recovered (ds/fetch store run-id)]
        (t/is (= :sake.run/RUNNING (:status recovered)))
        (t/is (= 3 (:iteration recovered)))))))

(t/deftest fs-commit-before-completed-semantics
  (t/testing "committed state is durable: read returns what was committed"
    (let [store (ds/fs-store tmp-dir)
          run-id "run-2"]
      (ds/commit! store run-id {:status :sake.run/COMPLETED})
      (t/is (= :sake.run/COMPLETED (:status (ds/fetch store run-id)))))))

(t/deftest recover-reads-the-write-ahead-log
  (t/testing "CK-5: a fresh process recovers what the write-ahead log recorded"
    (let [root (fresh-dir)
          store (ds/fs-store root)]
      (ds/commit! store "run-wal" {:status :sake.run/RUNNING :iteration 2})
      (t/is (= {:status :sake.run/RUNNING :iteration 2}
               (get (ds/recover (ds/fs-store root)) "run-wal"))
            "recover must see the log, not an empty file"))))

(t/deftest recover-sees-an-entry-that-was-never-committed
  (t/testing "CK-5: the WAL, not state.edn, is what recovery replays"
    ;; A crash between the WAL write and the state commit leaves the log ahead
    ;; of the committed state; recovery has to prefer the log, or the intent is
    ;; lost along with the process.
    (let [root (fresh-dir)
          store (ds/fs-store root)]
      (ds/commit! store "run-a" {:status :sake.run/RUNNING})
      (spit (io/file root "run-a" "wal.log")
            (str (pr-str {:run-id "run-a" :state {:status :sake.run/COMPLETED}}) "\n")
            :append true)
      (t/is (= :sake.run/COMPLETED (:status (get (ds/recover store) "run-a"))))
      (t/is (= :sake.run/RUNNING (:status (ds/fetch store "run-a")))
            "the committed state file is still the older one: recovery read the log"))))
