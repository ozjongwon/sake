(ns sake.supervised
  "Running reviewable-but-untrusted code under limits (§EV-5, §DP-9).

   Three guarantees, all about code the kernel does not control:

   - **Read-only views.** A hook or pack analyzer receives Context/RunState as a
     `ReadOnlyView`. A mutation attempt throws instead of silently returning a
     new map, so a hostile plugin's attempt *fails* rather than being quietly
     ignored.
   - **Enforced time budgets.** `call-with-timeout` runs the work on a daemon
     pool and cuts it off when the budget expires. A hook that does not return is
     stopped, not merely hoped to return; the caller gets `:timeout` and fails
     closed. The pool is daemon-threaded deliberately: `future`'s pool is not,
     so one timeout would keep the JVM alive for the pool's idle minute — which
     is how a time-limited hook turns into a process that will not exit.
   - **A bounded pool.** Cancellation is cooperative: a hook that swallows the
     interrupt keeps its thread. An unbounded pool would therefore let one such
     hook per turn grow the process until it cannot allocate another thread.
     The pool refuses work past `cfg/supervised-max-threads`, and the refusal
     comes back as an `:error` rather than an exception (§TN-5)."
  (:require [sake.config :as cfg])
  (:import (java.util.concurrent Callable CancellationException ExecutionException
                                 Future RejectedExecutionException SynchronousQueue
                                 ThreadFactory ThreadPoolExecutor
                                 ThreadPoolExecutor$AbortPolicy TimeUnit
                                 TimeoutException)))

(def saturated-error-type
  "Ex-data `:type` of the error returned when every supervised thread is busy.

   Both a hook throwing and the kernel refusing to start a hook arrive as
   `{:status :error}`; the type is what lets an operator tell the two apart, so
   saturation is not filed as a hook bug."
  :sake.supervised/EXECUTOR_SATURATED)

(def ^:private timeout-thread-factory
  (reify ThreadFactory
    (newThread [_ r]
      (doto (Thread. ^Runnable r "sake-supervised-timeout")
        (.setDaemon true)))))

(def ^:private timeout-executor
  "Daemon-threaded, bounded pool for time-limited work. Tasks are cancelled with
   interruption, so a hook looping on a sleep actually stops.

   Core = max = `cfg/supervised-max-threads`, so the pool never grows past its
   ceiling; a `SynchronousQueue` rather than a work queue, so work past the
   ceiling is refused *now*. A queue would only convert \"refused\" into a task
   that never ran but is reported as `:timeout`, i.e. blamed on a hook. Idle
   threads time out, so a run that used a hook does not leave threads behind."
  (let [cap cfg/supervised-max-threads]
    (doto (ThreadPoolExecutor. cap cap 60 TimeUnit/SECONDS
                               (SynchronousQueue.)
                               timeout-thread-factory
                               (ThreadPoolExecutor$AbortPolicy.))
      (.allowCoreThreadTimeOut true))))

(defn- saturated-outcome
  "The failure a saturated pool reports: an `:error`, never a throw."
  [^RejectedExecutionException cause]
  {:status :error
   :error (ex-info (str "supervised worker pool saturated: all "
                        cfg/supervised-max-threads
                        " threads are busy with other untrusted work")
                   {:type saturated-error-type
                    :max-threads cfg/supervised-max-threads}
                   cause)})

(deftype ReadOnlyView [m]
  clojure.lang.ILookup
  (valAt [this k] (.valAt this k nil))
  (valAt [_ k not-found] (get m k not-found))

  clojure.lang.Counted
  (count [_] (count m))

  clojure.lang.Seqable
  (seq [_] (seq m))

  clojure.lang.IPersistentCollection
  (cons [_ _] (throw (UnsupportedOperationException. "read-only view: cannot modify")))
  (empty [_] (throw (UnsupportedOperationException. "read-only view: cannot modify")))
  (equiv [_ other] (= m other))

  clojure.lang.Associative
  (containsKey [_ k] (contains? m k))
  (entryAt [_ k] (find m k))
  (assoc [_ _ _] (throw (UnsupportedOperationException. "read-only view: cannot modify")))

  Object
  (toString [_] (str m))
  (equals [_ other]
    (= m (if (instance? ReadOnlyView other)
           (.-m ^ReadOnlyView other)
           other)))
  (hashCode [_] (hash m)))

(defn readonly-view
  "Wrap a value in a view that reads normally but throws on mutation."
  [m]
  (ReadOnlyView. m))

(defn underlying
  "The plain value behind a read-only view (harness-side use only)."
  [view]
  (if (instance? ReadOnlyView view)
    (.-m ^ReadOnlyView view)
    view))

(defn call-with-timeout
  "Run `f` under a time budget.

   Returns {:status :ok, :value v}, {:status :timeout}, or
   {:status :error, :error t}. Never throws: the caller decides whether a
   failure is fatal, and for security-category work it is.

   One `:error` is not `f`'s fault: when every supervised thread is already held
   by other untrusted work, the submission is refused and the error carries
   `sake.supervised/saturated-error-type` in its `ex-data`. The refusal is
   returned like any other failure — letting it escape as an exception would
   turn a refusal into a crashed run, straight through a security path."
  [f timeout-ms]
  ;; Submission is inside its own `try` because a refusal is thrown by
  ;; `.submit`, not by `.get`: with an unbounded pool that could not happen, so
  ;; the earlier shape left the rejection handler outside the only code that
  ;; handles failures.
  (let [submitted (try
                    {:task (.submit timeout-executor ^Callable (fn [] (f)))}
                    (catch RejectedExecutionException e
                      {:saturated e}))]
    (if-let [^Future task (:task submitted)]
      (try
        {:status :ok :value (.get task timeout-ms TimeUnit/MILLISECONDS)}
        (catch TimeoutException _
          (.cancel task true)
          {:status :timeout})
        (catch ExecutionException e
          {:status :error :error (.getCause e)})
        (catch CancellationException _
          {:status :timeout})
        (catch InterruptedException e
          (.interrupt (Thread/currentThread))
          {:status :error :error e})
        (catch Throwable t
          {:status :error :error t}))
      (saturated-outcome (:saturated submitted)))))
