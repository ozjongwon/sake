(ns moca.durable-store
  "DurableStore seam (§CK-5, CL-4): idempotency-keyed operation-state persistence.
   A replaceable interface so the FS write-ahead log can be swapped later without
   touching the Core Loop. CL-4: the final response is committed durably before
   status becomes completed; a crash before commit never yields completed.")

;; ---- Protocol (the seam) ----

(defprotocol DurableStore
  "Durable run-state persistence. Implementations may be FS WAL, SQLite, etc."
  (commit! [store run-id state]
           "Durably commit run state. Must be fsynced before returning so a crash
            after this call never loses the committed state.")
  (fetch [store run-id]
         "Read the last committed state for a run. Returns nil if never committed.")
  (recover [store]
           "Replay any uncommitted WAL entries after a crash. Returns a map of
            run-id -> state for runs that were mid-commit when the crash happened."))

;; ---- Helpers ----

(defn- run-dir [root run-id]
  (java.io.File. root (str run-id)))

(defn- wal-file [root run-id]
  (java.io.File. (run-dir root run-id) "wal.log"))

(defn- state-file [root run-id]
  (java.io.File. (run-dir root run-id) "state.edn"))

(defn- fsync-file
  "Force a file's contents to disk.

   Opened for update, not for writing: `FileOutputStream` without append mode
   truncates, which quietly emptied the write-ahead log after every commit —
   after which `recover` had nothing to replay."
  [^java.io.File f]
  (when (and (.exists f) (not (.isDirectory f)))
    (with-open [raf (java.io.RandomAccessFile. f "rw")]
      (.sync (.getFD raf)))))

(defn- fsync-dir
  "Force a directory entry to disk, so a rename into it survives a crash.

   Best-effort: not every platform can open a directory for sync, and a
   filesystem that refuses must not turn a commit into a failure."
  [^java.io.File d]
  (when (.isDirectory d)
    (try
      (with-open [ch (java.nio.channels.FileChannel/open
                      (.toPath d)
                      (into-array java.nio.file.OpenOption
                                  [java.nio.file.StandardOpenOption/READ]))]
        (.force ch true))
      (catch Throwable _ nil))))

(defn- write-edn [^java.io.File f data]
  (let [tmp (java.io.File. (str (.getPath f) ".tmp"))]
    (.mkdirs (java.io.File. (.getParent f)))
    (with-open [w (java.io.PrintWriter. tmp)]
      (.println w (pr-str data)))
    (when (.exists tmp)
      (with-open [out (java.io.FileOutputStream. tmp true)]
        (.sync (.getFD out))))
    (.renameTo tmp f)))

;; ---- FS implementation (write-ahead log with fsync) ----

(defn fs-store
  "Build an FS-backed DurableStore with write-ahead log semantics.
   root: directory under which each run gets its own subdirectory."
  [root]
  (let [root (if (instance? java.io.File root) root (java.io.File. root))]
    (when (not (.exists root))
      (.mkdirs root))
    (reify DurableStore
      (commit! [_ run-id state]
               (let [rdir  (run-dir root run-id)
                     wal   (wal-file root run-id)
                     sf    (state-file root run-id)]
                 (.mkdirs rdir)
                 ;; Write-ahead log: append the intent first, fsync
                 (with-open [w (java.io.PrintWriter. (java.io.FileWriter. wal true))]
                   (.println w (pr-str {:run-id run-id :state state})))
                 (fsync-file wal)
                 ;; Then commit the state file atomically
                 (write-edn sf state)
                 ;; fsync the directory so the rename is durable
                 (fsync-dir rdir)
                 state))
      (fetch [_ run-id]
             (let [sf (state-file root run-id)]
               (when (.exists sf)
                 (with-open [r (java.io.PushbackReader. (java.io.FileReader. sf))]
                   (read r)))))
      (recover [_]
               (let [recovered (transient {})]
                 (doseq [run-dir (filter #(.isDirectory %) (.listFiles root))]
                   (let [wal (wal-file root (.getName run-dir))]
                     (when (.exists wal)
                       (with-open [r (java.io.PushbackReader. (java.io.FileReader. wal))]
                         (loop [line (read r false nil)]
                           (when line
                             (let [run-id (:run-id line)
                                   state (:state line)]
                               (assoc! recovered run-id state))
                             (recur (read r false nil))))))))
                 (persistent! recovered))))))
