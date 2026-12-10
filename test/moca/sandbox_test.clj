(ns moca.sandbox-test
  (:require [clojure.test :as t]
            [moca.sandbox :as sandbox]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def tmp-base (io/file (System/getProperty "java.io.tmpdir") "moca-sandbox-test"))
(def workspace (io/file tmp-base "workspace"))
(def scratch (io/file tmp-base "scratch"))

(t/deftest sandbox-protocol-exists
  (t/testing "Sandbox protocol is defined"
    (t/is (not (nil? sandbox/Sandbox)))))

(t/deftest bwrap-runs-contained-command
  (t/testing "bwrap sandbox executes a command and returns output"
    (.mkdirs workspace)
    (.mkdirs scratch)
    (let [sb (sandbox/bwrap-sandbox workspace scratch)
          result (sandbox/run sb "/usr/bin/echo" ["hello-sandbox"])]
      (t/is (= 0 (:exit-code result)))
      (t/is (str/includes? (:stdout result) "hello-sandbox")))))

(t/deftest bwrap-filesystem-contained
  (t/testing "Sandbox cannot access host filesystem outside workspace"
    (let [sb (sandbox/bwrap-sandbox workspace scratch)
          result (sandbox/run sb "cat" ["/etc/passwd"])]
      (t/is (not (= 0 (:exit-code result)))))))
