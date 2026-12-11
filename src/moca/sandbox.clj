(ns moca.sandbox
  "Sandbox seam (§SB-1–SB-5, TL-3): isolated tool execution.
   All tools run inside the sandbox; no host credentials visible to tool processes.
   Applies to every tool in every profile."
  (:require [clojure.java.io :as io]
            [moca.config :as cfg]))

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

;; ---- bwrap implementation ----

(defn bwrap-sandbox
  "Build a bubblewrap sandbox (§SB-1–SB-5).
   workspace: directory made available inside the sandbox (workspace + scratch only).
   scratch: run-scoped scratch directory inside the sandbox filesystem scope.

   The declarations below are what `moca.guardrails/preflight` verifies before a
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
        stdout  (future (read-stream (.getInputStream process)))
        stderr  (future (read-stream (.getErrorStream process)))
        timed-out? (atom false)]
    (try
      (let [finished? (.waitFor process timeout-ms java.util.concurrent.TimeUnit/MILLISECONDS)]
        (if finished?
          {:exit-code (.exitValue process)
           :stdout @stdout
           :stderr @stderr
           :timed-out? @timed-out?}
          (do
            (.destroyForcibly process)
            (reset! timed-out? true)
            {:exit-code -1 :stdout @stdout :stderr @stderr :timed-out? true})))
      (catch Throwable t
        {:exit-code -1 :stdout "" :stderr (str t) :timed-out? true}))))

;; ---- Sandbox implementation ----

(extend-protocol Sandbox
  clojure.lang.IPersistentMap
  (run [sandbox command args]
    (if (= (:type sandbox) :bwrap)
      (run-bwrap sandbox command args (:timeout-ms sandbox))
      {:exit-code -1 :stdout "" :stderr (str "Unknown sandbox type: " (:type sandbox)) :timed-out? true})))
