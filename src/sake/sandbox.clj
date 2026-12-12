(ns sake.sandbox
  "Sandbox seam (§SB-1–SB-5, TL-3): isolated tool execution.
   All tools run inside the sandbox; no host credentials visible to tool processes.
   Applies to every tool in every profile."
  (:require [clojure.java.io :as io]
            [sake.config :as cfg]))

;; ---- Protocol (the seam) ----

(defprotocol Sandbox
  "Sandboxed tool execution. Implementations may be bwrap, containers, etc."
  (run [sandbox command args]
       "Run a command inside the sandbox. Returns {:exit-code, :stdout, :stderr, :timed-out?}."))

;; ---- Helpers ----

(defn- read-stream [^java.io.InputStream is]
  (let [buf (byte-array cfg/sandbox-read-buffer-size)
        out (java.io.ByteArrayOutputStream.)]
    (loop [n (.read is buf)]
      (if (neg? n)
        (String. (.toByteArray out) "UTF-8")
        (do (.write out buf 0 n)
            (recur (.read is buf)))))))

(defn- stream-drainer
  "An unstarted Thread that reads `is` to EOF and delivers the text to `drained`.

   Draining on a thread is required, not a convenience: a process writing more
   than one pipe buffer would block forever while the caller waits for exit.

   Daemon, because otherwise the thread outlives the run it belongs to.
   `future` would be shorter, but its pool threads are non-daemon and keep the
   JVM alive for a 60 s idle keep-alive after the work is finished — one
   sandboxed call then holds the process open long after the assertions passed
   (#67). A Throwable is delivered rather than thrown on a thread nobody joins."
  [^java.io.InputStream is drained]
  (doto (Thread. ^Runnable (fn []
                             (deliver drained
                                      (try (read-stream is)
                                           (catch Throwable t t))))
                 "sake-sandbox-stream-drainer")
    (.setDaemon true)))

(defn- drain-async
  "Start draining `is` on a daemon thread; returns a promise of its contents."
  [^java.io.InputStream is]
  (let [drained (promise)]
    (.start (stream-drainer is drained))
    drained))

(defn- drained-text
  "Contents of a drain started by `drain-async`, rethrowing a read failure so the
   caller reports an error rather than returning a truncated result."
  [drained]
  (let [v @drained]
    (if (instance? Throwable v) (throw v) v)))

;; ---- Execution identity (§TB-5) ----

(def ^:private sensitive-env-pattern
  #"(?i)(key|token|secret|password|passwd|credential|auth)")

(defn credential-free-environment?
  "Whether a sandboxed process is exposed to no harness credentials (§TB-5).

   The environment is what a tool process would use to *be* the harness: an API
   key, a token, a password. `bwrap` clears it (`--clearenv`) and sets only a
   PATH, and this asserts the declaration instead of trusting the comment that
   describes it."
  [sandbox]
  (and (true? (:env-isolated? sandbox))
       (not-any? (fn [[k _]] (re-find sensitive-env-pattern (name k)))
                 (:env sandbox))))

(defn execution-identity
  "The identity a tool process runs as (§TB-5).

   Deliberately *not* the harness's: the process has no harness credentials, is
   nobody inside its own user namespace, and cannot reach the control plane. What
   comes back is a handle for a sandboxed principal, so an audit of a side effect
   can say who executed it without implying the kernel did."
  [sandbox]
  {:kind :sandbox
   :sandbox (:type sandbox)
   :uid :nobody
   :credentials :none
   :network (:network sandbox)
   :filesystem-scope (:filesystem-scope sandbox)})

;; ---- bwrap implementation ----

(defn bwrap-sandbox
  "Build a bubblewrap sandbox (§SB-1–SB-5).
   workspace: directory made available inside the sandbox (workspace + scratch only).
   scratch: run-scoped scratch directory inside the sandbox filesystem scope.

   The declarations below are what `sake.guardrails/preflight` verifies before a
   Bypass run may start (§PM-3), so they must describe what `bwrap-cmd` actually
   enforces."
  [workspace scratch]
  {:type :bwrap
   :workspace (io/file workspace)
   :scratch (io/file scratch)
   :read-only-paths ["/usr" "/lib" "/lib64"]
   :bind-paths []
   :env {}
   :env-isolated? true
   :network :denied
   :filesystem-scope :workspace-only
   :timeout-ms cfg/sandbox-timeout-ms})

(defn- bwrap-cmd [sandbox cmd args]
  (let [ws  (.getPath (:workspace sandbox))
        sc  (.getPath (:scratch sandbox))]
    (into ["bwrap"
           "--unshare-all"
           "--die-with-parent"
           "--proc" "/proc"
           "--dev" "/dev"
           "--ro-bind" "/usr" "/usr"
           "--ro-bind" "/lib" "/lib"
           "--ro-bind" "/lib64" "/lib64"
           "--bind" ws ws
           "--bind" sc sc
           "--unshare-net"
           ;; TL-5: a tool process must not inherit harness environment
           ;; variables (API keys, tokens). Clear them, then set only a PATH.
           "--clearenv"
           "--setenv" "PATH" "/usr/local/bin:/usr/bin:/bin"
           "--chdir" ws]
          (cons cmd args))))

(defn- run-bwrap [sandbox cmd args timeout-ms]
  (let [cmdline (bwrap-cmd sandbox cmd args)
        p       (java.lang.ProcessBuilder. cmdline)
        process (.start p)
        stdout  (drain-async (.getInputStream process))
        stderr  (drain-async (.getErrorStream process))
        timed-out? (atom false)]
    (try
      (let [finished? (.waitFor process timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS)]
        (if finished?
          {:exit-code (.exitValue process)
           :stdout (drained-text stdout)
           :stderr (drained-text stderr)
           :timed-out? @timed-out?}
          (do
            (.destroyForcibly process)
            (reset! timed-out? true)
            {:exit-code -1
             :stdout (drained-text stdout)
             :stderr (drained-text stderr)
             :timed-out? true})))
      (catch Throwable t
        {:exit-code -1 :stdout "" :stderr (str t) :timed-out? true}))))

;; ---- Sandbox implementation ----

(extend-protocol Sandbox
  clojure.lang.IPersistentMap
  (run [sandbox command args]
    (if (= (:type sandbox) :bwrap)
      (run-bwrap sandbox command args (:timeout-ms sandbox))
      {:exit-code -1 :stdout "" :stderr (str "Unknown sandbox type: " (:type sandbox)) :timed-out? true})))
