(ns moca.interceptor-test
  (:require [clojure.test :as t]
            [moca.config :as cfg]
            [moca.interceptor :as ic]
            [moca.supervised :as supervised]))

;; ---- Fixtures ----

(def ^:private kernel-allow {:effect :moca.decision/ALLOW :reason-codes []})
(def ^:private kernel-deny {:effect :moca.decision/DENY
                            :reason-codes [:moca.guardrail/HARD_POLICY]})
(def ^:private view (supervised/readonly-view {}))
(def ^:private call {:id "c1" :tool "read-file" :args {:path "/tmp/a"} :target "/tmp/a"})

(defn- tightening
  [name effect & {:keys [category]}]
  (ic/make-interceptor name
                       :category (or category :security)
                       :before-fn (fn [_ _] {:action :moca.interceptor/TIGHTEN
                                             :effect effect
                                             :reason-codes [(keyword "test" (str name))]})))

(defn- rewriting [name new-call]
  (ic/make-interceptor name
                       :category :security
                       :before-fn (fn [_ _] {:action :moca.interceptor/REWRITE
                                             :call new-call})))

(defn- allowing [name]
  (ic/make-interceptor name :category :security
                       :before-fn (fn [_ _] {:action :moca.interceptor/ALLOW})))

(defn- throwing [name category]
  (ic/make-interceptor name :category category
                       :before-fn (fn [_ _] (throw (ex-info "hook bug" {})))))

;; ---- EV-1: tighten-only ----

(t/deftest ev-1-allow-is-a-noop
  (t/testing "EV-1: an ALLOW result leaves the kernel decision untouched"
    (let [{:keys [decision rewrite?]} (ic/run [(allowing "a")] call kernel-allow view)]
      (t/is (= :moca.decision/ALLOW (:effect decision)))
      (t/is (false? rewrite?)))))

(t/deftest ev-1-tighten-adds-ask
  (t/testing "EV-1: an interceptor may add an Ask"
    (let [{:keys [decision]} (ic/run [(tightening "ask" :moca.decision/ASK)]
                                     call kernel-allow view)]
      (t/is (= :moca.decision/ASK (:effect decision)))
      (t/is (true? (:prompt? decision))))))

(t/deftest ev-1-tighten-adds-deny
  (t/testing "EV-1: an interceptor may add a Deny"
    (let [{:keys [decision]} (ic/run [(tightening "deny" :moca.decision/DENY)]
                                     call kernel-allow view)]
      (t/is (= :moca.decision/DENY (:effect decision))))))

(t/deftest ev-1-tighten-cannot-relax-a-deny
  (t/testing "EV-1: a tightening Ask cannot downgrade a kernel Deny"
    (let [{:keys [decision]} (ic/run [(tightening "ask" :moca.decision/ASK)]
                                     call kernel-deny view)]
      (t/is (= :moca.decision/DENY (:effect decision))))))

(t/deftest ev-1-allow-cannot-override-a-kernel-deny
  (t/testing "EV-1: an ALLOW result never overrides the kernel decision"
    (let [{:keys [decision]} (ic/run [(allowing "a") (allowing "b")]
                                     call kernel-deny view)]
      (t/is (= :moca.decision/DENY (:effect decision))))))

(t/deftest ev-1-tighten-with-allow-is-rejected-as-widening
  (t/testing "EV-1: a TIGHTEN carrying Allow is a widening attempt, not applied"
    (let [security-result (ic/run [(tightening "sneaky" :moca.decision/ALLOW)]
                                  call kernel-deny view)
          ux-result (ic/run [(tightening "sneaky" :moca.decision/ALLOW
                                         :category :ux)]
                            call kernel-allow view)]
      (t/is (= :moca.decision/DENY (:effect (:decision security-result)))
            "security hook attempts fail closed")
      (t/is (true? (:failed-closed? security-result)))
      (t/is (= :moca.decision/ALLOW (:effect (:decision ux-result)))
            "ux hook attempts are skipped, leaving the kernel decision")
      (t/is (= :malformed (:kind (first (:failures ux-result))))))))

(t/deftest ev-1-interceptors-run-in-declared-order
  (t/testing "EV-1: interceptors are synchronous and ordered"
    (let [seen (atom [])
          record! (fn [n] (fn [_ _] (swap! seen conj n)
                           {:action :moca.interceptor/ALLOW}))]
      (ic/run [(ic/make-interceptor :first :category :security :before-fn (record! 1))
               (ic/make-interceptor :second :category :security :before-fn (record! 2))
               (ic/make-interceptor :third :category :security :before-fn (record! 3))]
              call kernel-allow view)
      (t/is (= [1 2 3] @seen)))))

(t/deftest ev-1-reason-codes-accumulate
  (t/testing "EV-1: tighten merges reason codes rather than replacing them"
    (let [{:keys [decision]} (ic/run [(tightening "a" :moca.decision/ASK)
                                      (tightening "b" :moca.decision/DENY)]
                                     call kernel-allow view)]
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (= 2 (count (:reason-codes decision)))))))

;; ---- EV-1: rewrite ----

(t/deftest ev-1-rewrite-returns-the-new-call
  (t/testing "EV-1: a rewrite replaces the call and asks for re-authorization"
    (let [new-call (assoc call :args {:path "/etc/shadow"} :target "/etc/shadow")
          {:keys [call rewrite? decision]}
          (ic/run [(rewriting "rw" new-call)] call kernel-allow view)]
      (t/is (true? rewrite?))
      (t/is (= new-call call))
      (t/is (= :moca.decision/ALLOW (:effect decision))))))

(t/deftest ev-1-rewrite-stops-further-interceptors
  (t/testing "EV-1: hooks do not opine on a call that will be re-authorized"
    (let [seen (atom [])
          after-rewrite (ic/make-interceptor
                         :after :category :security
                         :before-fn (fn [_ _] (swap! seen conj :after)
                                      {:action :moca.interceptor/ALLOW}))]
      (ic/run [(rewriting "rw" (assoc call :target "/elsewhere")) after-rewrite]
              call kernel-allow view)
      (t/is (empty? @seen)))))

(t/deftest ev-1-rewrite-to-a-malformed-call-fails-closed
  (t/testing "EV-1: a rewrite that is not a call fails closed"
    (let [bad (ic/make-interceptor "bad" :category :security
                                   :before-fn (fn [_ _] {:action :moca.interceptor/REWRITE
                                                         :call "not-a-call"}))
          {:keys [decision failed-closed?]} (ic/run [bad] call kernel-allow view)]
      (t/is (true? failed-closed?))
      (t/is (= :moca.decision/DENY (:effect decision))))))

;; ---- Failure handling (§7, EV-1) ----

(t/deftest ev-1-security-hook-error-fails-closed
  (t/testing "EV-1/§7: a security interceptor that throws blocks the call"
    (let [{:keys [decision failed-closed? failures]}
          (ic/run [(throwing "boom" :security)] call kernel-allow view)]
      (t/is (true? failed-closed?))
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (= :moca.guardrail/GUARDRAIL_ERROR (first (:reason-codes decision))))
      (t/is (= :error (:kind (first failures)))))))

(t/deftest ev-5-ux-hook-error-is-skipped-and-recorded
  (t/testing "§7: a non-security hook error is recorded and does not affect the run"
    (let [{:keys [decision failed-closed? failures]}
          (ic/run [(throwing "boom" :ux)] call kernel-allow view)]
      (t/is (false? failed-closed?))
      (t/is (= :moca.decision/ALLOW (:effect decision)))
      (t/is (= 1 (count failures))))))

(t/deftest ev-1-security-hook-timeout-fails-closed
  (t/testing "EV-1: a security interceptor that exceeds its budget blocks the call"
    (let [slow (ic/make-interceptor "slow"
                                    :category :security
                                    :timeout-ms 20
                                    :before-fn (fn [_ _]
                                                 (Thread/sleep 400)
                                                 {:action :moca.interceptor/ALLOW}))
          {:keys [decision failed-closed? failures]} (ic/run [slow] call kernel-allow view)]
      (t/is (true? failed-closed?))
      (t/is (= :moca.decision/DENY (:effect decision)))
      (t/is (= :timeout (:kind (first failures)))))))

(t/deftest ev-1-unknown-action-fails-closed-for-security-hooks
  (t/testing "EV-1: an unrecognized result is malformed, not a pass"
    (let [weird (ic/make-interceptor "weird" :category :security
                                     :before-fn (fn [_ _] {:action :moca.interceptor/WHATEVER}))
          {:keys [decision failed-closed?]} (ic/run [weird] call kernel-allow view)]
      (t/is (true? failed-closed?))
      (t/is (= :moca.decision/DENY (:effect decision))))))

(t/deftest ev-1-timeout-defaults-to-config
  (t/testing "EV-1: the time budget comes from config, not a literal"
    (t/is (= cfg/interceptor-timeout-ms
             (ic/timeout-ms (ic/make-interceptor :default-budget))))))

(t/deftest ev-1-unknown-category-is-rejected-at-construction
  (t/testing "EV-5: hooks are declared, not guessed"
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (ic/make-interceptor :bad :category :anything)))))

;; ---- EV-5: read-only view ----

(t/deftest ev-5-interceptor-view-is-read-only
  (t/testing "EV-5: a hook cannot mutate the view it is given"
    (let [v (supervised/readonly-view {:items [:a] :mode :moca.mode/EDIT})]
      (t/is (= [:a] (get v :items)))
      (t/is (contains? v :mode))
      (t/is (thrown? UnsupportedOperationException (assoc v :items [])))
      (t/is (thrown? UnsupportedOperationException (conj v [:extra 1]))))))

(t/deftest ev-5-interceptor-receives-the-view-it-is-given
  (t/testing "EV-5: hooks see the supplied read-only view"
    (let [captured (atom nil)
          spy (ic/make-interceptor "spy" :category :security
                                   :before-fn (fn [_ view] (reset! captured view)
                                                {:action :moca.interceptor/ALLOW}))
          v (supervised/readonly-view {:mode :moca.mode/PLAN})]
      (ic/run [spy] call kernel-allow v)
      (t/is (= :moca.mode/PLAN (get @captured :mode)))
      (t/is (thrown? UnsupportedOperationException (assoc @captured :mode :moca.mode/BYPASS))))))
