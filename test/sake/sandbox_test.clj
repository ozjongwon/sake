(ns sake.sandbox-test
  (:require [clojure.test :as t]
            [sake.sandbox :as sandbox]
            [sake.config :as cfg]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io ByteArrayInputStream)))

(def tmp-base (io/file (System/getProperty "java.io.tmpdir") "sake-sandbox-test"))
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

;; The stream readers used to run on `future`, whose pool threads are non-daemon
;; with a 60 s idle keep-alive: one sandboxed call kept the JVM alive long after
;; the assertions had finished (#67). The thread kind is the property, so it is
;; asserted on the thread itself; no timing test could be made reliable.

(t/deftest stream-drainer-is-a-daemon-thread
  (let [drained (promise)
        drainer ((deref #'sandbox/stream-drainer)
                 (ByteArrayInputStream. (.getBytes "drained" "UTF-8"))
                 drained)]
    (t/is (.isDaemon drainer)
          "a non-daemon drainer outlives the run and stalls JVM exit")
    (.start drainer)
    (t/is (= "drained" @drained)
          "the drainer delivers everything it read")))

(t/deftest bwrap-captures-stdout-and-stderr-in-full
  (t/testing "Output larger than the read buffer is not truncated on either stream"
    (.mkdirs workspace)
    (.mkdirs scratch)
    (let [sb (sandbox/bwrap-sandbox workspace scratch)
          stdout-result (sandbox/run sb "seq" ["1" "5000"])
          missing       (mapv #(str "/nonexistent-" %) (range 500))
          stderr-result (sandbox/run sb "ls" missing)]
      (t/is (= 0 (:exit-code stdout-result)))
      (t/is (< cfg/sandbox-read-buffer-size (count (:stdout stdout-result)))
            "precondition: the output spans more than one read buffer")
      (t/is (= 5000 (count (str/split-lines (:stdout stdout-result)))))
      (t/is (not (= 0 (:exit-code stderr-result))))
      (t/is (< cfg/sandbox-read-buffer-size (count (:stderr stderr-result)))
            "precondition: the errors span more than one read buffer")
      (t/is (= 500 (count (str/split-lines (:stderr stderr-result)))))
      (t/is (= "" (:stdout stderr-result))
            "stdout and stderr are drained separately, not merged"))))

;; ---- TB-5: the tool process does not act as the harness ----

(t/deftest tb-5-the-sandbox-clears-the-tool-environment
  (let [sb (sandbox/bwrap-sandbox workspace scratch)
        cmd ((deref #'sandbox/bwrap-cmd) sb "/usr/bin/echo" ["hi"])]
    (t/is (some #{"--clearenv"} cmd)
          "a tool process must not inherit the harness environment")
    (t/is (empty? (:env sb))
          "and the sandbox declares no environment of its own")
    (t/is (true? (sandbox/credential-free-environment? sb))
          "the declaration is asserted, not left to the comment that describes it")))

(t/deftest tb-5-a-sandbox-carrying-credentials-is-not-credential-free
  (t/is (false? (sandbox/credential-free-environment?
                 (assoc (sandbox/bwrap-sandbox workspace scratch)
                        :env {"OPENAI_API_KEY" "sk-test"}
                        :env-isolated? false)))
        "an environment with a credential in it is not credential-free")
  (t/is (false? (sandbox/credential-free-environment?
                 (assoc (sandbox/bwrap-sandbox workspace scratch)
                        :env {"HARBOR_TOKEN" "abc"})))
        "nor is one that claims isolation while carrying a credential"))

(t/deftest tb-5-the-execution-identity-is-a-sandboxed-principal
  (let [identity (sandbox/execution-identity (sandbox/bwrap-sandbox workspace scratch))]
    (t/is (= :sandbox (:kind identity)))
    (t/is (= :bwrap (:sandbox identity)))
    (t/is (= :none (:credentials identity))
          "the executing identity holds no credentials")
    (t/is (= :denied (:network identity)))
    (t/is (not (contains? identity :principal))
          "and it carries no control-plane principal: the process cannot act as the harness")))
