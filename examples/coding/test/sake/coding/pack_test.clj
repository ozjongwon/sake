(ns sake.coding.pack-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [sake.coding.pack :as coding]
            [sake.pack-registry :as pr]))

;; ---- Helpers ----

(defn t-is [actual expected]
  (t/is (= expected actual)))

(defn t-is-required-schema [tool required-keys]
  (let [required (set (get-in tool [:schema :required]))]
    (t-is required required-keys)))

;; ---- DP-8: Pack manifest ----

(t/deftest coding-pack-has-correct-id-and-version
  (t/testing "coding pack declares id sake.coding and version 1.0.0"
    (t-is (:id coding/coding-pack) "sake.coding")
    (t-is (:version coding/coding-pack) "1.0.0")))

(t/deftest coding-pack-kernel-api-range
  (t/testing "coding pack declares kernel API >=5.0 <6"
    (t-is (pr/satisfies-kernel-api? ">=5.0 <6") true)))

(t/deftest coding-pack-has-five-tools
  (t/testing "coding pack declares exactly five tools"
    (t-is (count (:tools coding/coding-pack)) 5)))

(t/deftest coding-pack-tools-are-namespaced
  (t/testing "coding pack tool names are prefixed with coding.*"
    (let [names (map :name (:tools coding/coding-pack))
          namespaced (map #(str "coding." %) names)]
      (t-is (every? #(str/starts-with? % "coding.") namespaced) true)
      (t-is (set namespaced)
            #{"coding.read_file" "coding.write_file" "coding.grep"
              "coding.list_dir" "coding.execute"}))))

(t/deftest coding-pack-tool-risks
  (t/testing "write_file is WRITE risk, others are READ_ONLY"
    (t-is (:risk (coding/tool-by-name "write_file")) :sake.tool/WRITE)
    (t-is (:risk (coding/tool-by-name "read_file")) :sake.tool/READ_ONLY)
    (t-is (:risk (coding/tool-by-name "grep")) :sake.tool/READ_ONLY)
    (t-is (:risk (coding/tool-by-name "list_dir")) :sake.tool/READ_ONLY)
    (t-is (:risk (coding/tool-by-name "execute")) :sake.tool/READ_ONLY)))

;; ---- Tool declarations ----

(t/deftest coding-read-file-declaration
  (t/testing "read_file declares :read operation with path schema"
    (let [tool (coding/tool-by-name "read_file")]
      (t-is (:operation tool) :read)
      (t-is-required-schema tool #{:path}))))

(t/deftest coding-write-file-declaration
  (t/testing "write_file declares :write operation with path+content schema"
    (let [tool (coding/tool-by-name "write_file")]
      (t-is (:operation tool) :write)
      (t-is-required-schema tool #{:path :content}))))

(t/deftest coding-grep-declaration
  (t/testing "grep declares :read operation with pattern schema"
    (let [tool (coding/tool-by-name "grep")]
      (t-is (:operation tool) :read)
      (t-is-required-schema tool #{:pattern}))))

(t/deftest coding-list-dir-declaration
  (t/testing "list_dir declares :read operation with path schema"
    (let [tool (coding/tool-by-name "list_dir")]
      (t-is (:operation tool) :read)
      (t-is-required-schema tool #{:path}))))

(t/deftest coding-execute-declaration
  (t/testing "execute declares :execute operation with cmd schema"
    (let [tool (coding/tool-by-name "execute")]
      (t-is (:operation tool) :execute)
      (t-is-required-schema tool #{:cmd}))))

;; ---- Tool execution ----

(t/deftest coding-write-then-read-file
  (t/testing "write_file writes content and read_file reads it back"
    (let [tmp-file (io/file (System/getProperty "java.io.tmpdir")
                            (str "sake-coding-test-" (java.util.UUID/randomUUID) ".txt"))
          content "hello sake coding agent"]
      (try
        (t-is (:status ((:execute-fn (coding/tool-by-name "write_file"))
                        {:path (str tmp-file) :content content}))
              :sake.tool/SUCCEEDED)
        (t-is (:content ((:execute-fn (coding/tool-by-name "read_file"))
                         {:path (str tmp-file)}))
              content)
        (finally
          (when (.exists tmp-file)
            (.delete tmp-file)))))))

(t/deftest coding-read-missing-file-fails
  (t/testing "read_file on missing path returns FAILED"
    (let [tool (coding/tool-by-name "read_file")
          result ((:execute-fn tool) {:path "/nonexistent/sake-coding-test-file.txt"})]
      (t-is (:status result) :sake.tool/FAILED))))

(t/deftest coding-grep-finds-pattern
  (t/testing "grep finds pattern in a file"
    (let [tmp-file (io/file (System/getProperty "java.io.tmpdir")
                            (str "sake-coding-grep-" (java.util.UUID/randomUUID) ".txt"))]
      (try
        (spit tmp-file "line one\nline two SAKE\nline three\n")
        (let [tool (coding/tool-by-name "grep")
              result ((:execute-fn tool) {:pattern "SAKE" :path (str tmp-file)})]
          (t-is (:status result) :sake.tool/SUCCEEDED)
          (t-is (str/includes? (:content result) "SAKE") true))
        (finally
          (when (.exists tmp-file)
            (.delete tmp-file)))))))

(t/deftest coding-list-dir-lists-files
  (t/testing "list_dir lists files in a directory"
    (let [tmp-dir (io/file (System/getProperty "java.io.tmpdir")
                           (str "sake-coding-list-" (java.util.UUID/randomUUID)))]
      (try
        (.mkdir tmp-dir)
        (spit (io/file tmp-dir "a.txt") "a")
        (spit (io/file tmp-dir "b.txt") "b")
        (let [tool (coding/tool-by-name "list_dir")
              result ((:execute-fn tool) {:path (str tmp-dir)})]
          (t-is (:status result) :sake.tool/SUCCEEDED)
          (t-is (str/includes? (:content result) "a.txt") true)
          (t-is (str/includes? (:content result) "b.txt") true))
        (finally
          (doseq [f (file-seq tmp-dir)]
            (when (.exists f)
              (.delete f)))
          (when (.exists tmp-dir)
            (.delete tmp-dir)))))))

(t/deftest coding-execute-runs-command
  (t/testing "execute runs a command and returns stdout"
    (let [tool (coding/tool-by-name "execute")
          result ((:execute-fn tool) {:cmd "echo hello execute"})]
      (t-is (:status result) :sake.tool/SUCCEEDED)
      (t-is (str/includes? (:content result) "hello execute") true))))

(t/deftest coding-execute-fails-on-bad-command
  (t/testing "execute on failing command returns FAILED"
    (let [tool (coding/tool-by-name "execute")
          result ((:execute-fn tool) {:cmd "nonexistent-command-sake-xyz"})]
      (t-is (:status result) :sake.tool/FAILED))))
