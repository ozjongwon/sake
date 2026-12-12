(ns sake.supervised-test
  "The supervised boundary: untrusted work runs under a time budget on a pool
   that cannot be grown without limit (§EV-5, §DP-9, §TN-5)."
  (:require [clojure.test :as t]
            [sake.config :as cfg]
            [sake.supervised :as supervised])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

;; ---- Fixtures ----

(def ^:private pool-thread-name "sake-supervised-timeout")

(def ^:private blocked-budget-ms
  "A budget long enough that a blocked call only reports `:timeout` if the
   harness failed to refuse it. No assertion depends on reaching it."
  30000)

(def ^:private refusal-budget-ms
  "The budget for a call that must be refused before it can run: small, so a
   regression that runs it anyway fails the test instead of stalling it."
  2000)

(defn- live-pool-threads
  "How many supervised threads exist right now.

   Read by name because the pool itself is private — and the number of threads
   untrusted work can hold at once is precisely what the ceiling protects."
  []
  (->> (Thread/getAllStackTraces)
       keys
       (filter #(= pool-thread-name (.getName ^Thread %)))
       count))

(defn- occupy-pool!
  "Start one supervised call per worker, each blocked until the handle is
   released. Returns `{:release <latch> :outcomes [<promise>…] :drivers […]}`
   for `release-pool!`.

   Daemon threads, never `future`: `future`'s pool is non-daemon with a 60 s
   idle keep-alive, so a test that uses it outlives its own assertions (the
   linger #67 fixed in `sake.sandbox`; same fixture as
   `sake.checkpoint-test`)."
  []
  (let [cap      cfg/supervised-max-threads
        holding  (CountDownLatch. cap)
        release  (CountDownLatch. 1)
        outcomes (vec (repeatedly cap promise))
        drivers  (mapv (fn [i]
                         (doto (Thread. ^Runnable
                                        (fn []
                                          (deliver (nth outcomes i)
                                                   (supervised/call-with-timeout
                                                    (fn []
                                                      (.countDown holding)
                                                      (.await release)
                                                      :ran)
                                                    blocked-budget-ms)))
                               "sake-supervised-test-driver")
                           (.setDaemon true)
                           (.start)))
                       (range cap))]
    (t/is (.await holding 10 TimeUnit/SECONDS)
          "every supervised worker should be holding one blocked call")
    {:release release :outcomes outcomes :drivers drivers}))

(defn- release-pool!
  "Unblock every held call and rejoin its driver, so a failed assertion cannot
   leave a saturated pool behind for the rest of the suite."
  [{:keys [release outcomes drivers]}]
  (.countDown ^CountDownLatch release)
  (mapv #(deref % 5000 ::never-returned) outcomes)
  (run! (fn [d] (.join ^Thread d 5000)) drivers))

(defn- accepted?
  "Whether the pool takes work again. A freed worker is only waiting on the
   queue once it has finished its task, so this allows it a moment rather than
   assuming the handoff is instant."
  []
  (loop [attempt 0]
    (let [outcome (supervised/call-with-timeout (fn [] :ran) 1000)]
      (cond
        (= :ok (:status outcome)) outcome
        (< attempt 100) (do (Thread/sleep 10) (recur (inc attempt)))
        :else outcome))))

;; ---- The ceiling (§EV-5, §TN-5) ----

(t/deftest the-concurrency-ceiling-is-declared-in-config
  (t/is (= 8 cfg/supervised-max-threads)
        "the ceiling is configuration, next to the other hook limits"))

(t/deftest t68-a-full-pool-refuses-work-instead-of-spawning-more-threads
  (let [cap  cfg/supervised-max-threads
        pool (occupy-pool!)]
    (try
      (let [outcome (try
                      (supervised/call-with-timeout (fn [] :ran) refusal-budget-ms)
                      (catch Throwable t {:threw t}))]
        (t/testing "a refusal is reported, never propagated"
          (t/is (nil? (:threw outcome))
                "a rejection escaping would crash a security path, not deny it")
          (t/is (= :error (:status outcome))
                "a saturated pool refuses the call rather than attempting it"))

        (t/testing "the refusal is labelled, so it does not read as a hook fault"
          (t/is (= :sake.supervised/EXECUTOR_SATURATED
                   (:type (ex-data (:error outcome))))
                "a refusal and a throwing hook must be tellable apart")
          (t/is (re-find #"saturated"
                         (str (some-> ^Throwable (:error outcome) .getMessage)))
                "the message an operator reads must name saturation"))

        (t/testing "refusing did not grow the pool"
          (t/is (= cap (live-pool-threads))
                "untested code cannot grow the thread count past the ceiling")))

      (finally
        (release-pool! pool)))

    (t/testing "a refusal is one call's, not the pool's"
      (t/is (= {:status :ok :value :ran} (accepted?))
            "the pool keeps serving after it has said no"))))
