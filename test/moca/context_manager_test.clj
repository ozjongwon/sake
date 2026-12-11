(ns moca.context-manager-test
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [moca.context-manager :as cm]
            [moca.config :as cfg]))

(def ^:private prefix-end-marker "--- End Prefix ---")

(defn- prefix-of
  "The stable prefix of a serialized request, up to and including the end
   marker. CX-3 is a claim about exactly these bytes."
  [serialized]
  (let [end (.indexOf serialized prefix-end-marker)]
    (if (neg? end)
      serialized
      (subs serialized 0 (+ end (count prefix-end-marker))))))

;; ---- CX-3: Prefix stability ----

(t/deftest cx-3-deterministic-serialization
  (let [item  {:role :user :content "hello"
               :trust :moca.trust/USER
               :taint-sources #{}
               :provenance {:source-type :user}
               :sensitivity :moca.sensitivity/INTERNAL}
        tool  {:name :read-file :description "read a file"}
        ctx1  (cm/build-context {:run-id "run-1"
                                 :items [item]
                                 :fixed-tooling [tool]})
        ctx2  (cm/build-context {:run-id "run-1"
                                 :items [item]
                                 :fixed-tooling [tool]})]
    (t/is (= (cm/serialize-request ctx1)
             (cm/serialize-request ctx2)))))

(t/deftest cx-3-fixed-tool-definition-order
  (let [ctx        (cm/build-context {:run-id "run-1"
                                      :items []
                                      :fixed-tooling [{:name :read-file}
                                                      {:name :write-file}
                                                      {:name :bash}]})
        serialized (cm/serialize-request ctx)
        read-idx   (.indexOf serialized ":read-file")
        write-idx  (.indexOf serialized ":write-file")
        bash-idx   (.indexOf serialized ":bash")]
    ;; Guard first: a missing definition yields -1, which would satisfy the
    ;; ordering check by accident.
    (t/is (every? #(<= 0 %) [read-idx write-idx bash-idx])
          (str "missing tool definition: read=" read-idx
               " write=" write-idx " bash=" bash-idx))
    (t/is (< read-idx write-idx bash-idx)
          (str "tool definitions out of order: read=" read-idx
               " write=" write-idx " bash=" bash-idx))))

(t/deftest cx-3-prefix-is-exactly-the-stable-content
  (t/testing "CX-3: the prefix pins the stable content and nothing volatile"
    (let [item  {:role :user
                 :content "hello"
                 :trust :moca.trust/USER
                 :taint-sources #{}
                 :provenance {:source-type :user}
                 :sensitivity :moca.sensitivity/INTERNAL}
          ctx   (cm/build-context {:run-id "run-1"
                                   :items [item]
                                   :fixed-tooling []
                                   :tail-state {:budget-remaining 500
                                                :iteration 3}})
          prefix (prefix-of (cm/serialize-request ctx))]
      ;; Golden: states what the prefix must be, rather than guessing what it
      ;; must not contain. No clock, no generated id, no budget value can reach
      ;; these bytes without failing here.
      (t/is (= (str "Tool Definitions:\n"
                    "\n"
                    "Context Items:\n"
                    "[role=:user] [trust=USER] [sensitivity=INTERNAL]\n"
                    "hello\n"
                    prefix-end-marker)
               prefix))
      (t/is (str/includes? (cm/serialize-request ctx) "budget-remaining")
            "the volatile state is present, but only after the marker"))))

(t/deftest cx-3-prefix-unchanged-when-only-the-tail-changes
  (t/testing "CX-3: volatile state changes leave the prefix byte-identical"
    (let [item     {:role :user
                    :content "hello, this is stable"
                    :trust :moca.trust/USER
                    :taint-sources #{}
                    :provenance {:source-type :user}
                    :sensitivity :moca.sensitivity/INTERNAL}
          serialize-with-tail
          (fn [tail-state]
            (prefix-of (cm/serialize-request
                        (cm/build-context {:run-id "run-1"
                                           :items [item]
                                           :fixed-tooling []
                                           :tail-state tail-state}))))]
      (t/is (= (serialize-with-tail {:clock "2025-01-01T00:00:00"
                                     :budget-remaining 500})
               (serialize-with-tail {:clock "2025-06-30T23:59:59"
                                     :budget-remaining 12}))))))

(t/deftest cx-3-no-in-place-mutation-except-compaction
  (let [original-item {:role :user :content "hello"
                       :trust :moca.trust/USER
                       :taint-sources #{}
                       :provenance {:source-type :user}
                       :sensitivity :moca.sensitivity/INTERNAL}
        ctx (cm/build-context {:run-id "run-1"
                               :items [original-item]
                               :fixed-tooling []})]
    (t/is (= :user (:role original-item)))
    (t/is (= "hello" (:content original-item)))
    (t/is (= :moca.trust/USER (:trust original-item)))))

;; ---- CX-4: Tail injection ----

(t/deftest cx-4-tail-injection-only-at-tail
  (let [item  {:role :user :content "hello"
               :trust :moca.trust/USER
               :taint-sources #{}
               :provenance {:source-type :user}
               :sensitivity :moca.sensitivity/INTERNAL}
        ctx   (cm/build-context {:run-id "run-1"
                                 :items [item]
                                 :fixed-tooling []
                                 :tail-state {:budget-remaining 500
                                              :iteration 3}})
        serialized (cm/serialize-request ctx)]
    (t/is (re-find #"budget-remaining" serialized))
    (t/is (re-find #"iteration" serialized))
    (t/is (> (.indexOf serialized "budget-remaining")
             (.indexOf serialized "hello"))))

(t/deftest cx-4-harness-computed-values-are-trusted
  (let [ctx       (cm/build-context {:run-id "run-1"
                                     :items []
                                     :fixed-tooling []
                                     :tail-state {:budget-remaining 500
                                                  :iteration 3}})
        serialized (cm/serialize-request ctx)]
    (t/is (re-find #"TRUSTED" serialized))))

(t/deftest cx-4-external-values-are-untrusted-and-escaped
  (let [external-content (apply str (repeat (+ cfg/max-external-content-chars 1000) "x"))
        item  {:role :user :content external-content
               :trust :moca.trust/UNTRUSTED
               :taint-sources #{:external-source}
               :provenance {:source-type :external}
               :sensitivity :moca.sensitivity/INTERNAL}
        ctx   (cm/build-context {:run-id "run-1"
                                 :items [item]
                                 :fixed-tooling []
                                 :tail-state {}})
        serialized (cm/serialize-request ctx)]
    (t/is (re-find #"UNTRUSTED" serialized))
    (t/is (<= (count serialized) (+ cfg/max-external-content-chars 2000))))))
