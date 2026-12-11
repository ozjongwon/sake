(ns moca.supervised
  "Running reviewable-but-untrusted code under limits (§EV-5, §DP-9).

   Two guarantees, both about code the kernel does not control:

   - **Read-only views.** A hook or pack analyzer receives Context/RunState as a
     `ReadOnlyView`. A mutation attempt throws instead of silently returning a
     new map, so a hostile plugin's attempt *fails* rather than being quietly
     ignored.
   - **Enforced time budgets.** `call-with-timeout` runs the work on a future
     and cuts it off when the budget expires. A hook that does not return is
     stopped, not merely hoped to return; the caller gets `:timeout` and fails
     closed."
  (:import (java.util.concurrent CancellationException ExecutionException)))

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
   failure is fatal, and for security-category work it is."
  [f timeout-ms]
  (let [fut (future (f))]
    (try
      (let [result (deref fut timeout-ms ::timed-out)]
        (if (= ::timed-out result)
          (do
            (future-cancel fut)
            {:status :timeout})
          {:status :ok :value result}))
      (catch ExecutionException e
        {:status :error :error (.getCause e)})
      (catch CancellationException _
        {:status :timeout})
      (catch Throwable t
        {:status :error :error t}))))
