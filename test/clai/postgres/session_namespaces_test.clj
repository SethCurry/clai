(ns clai.postgres.session-namespaces-test
  "Tests for the session-namespace half of `clai.postgres.sessions`:
  the namespace a session's code runs in.

  The namespaces these tests build are real, so each one is removed again
  afterwards to keep a repeated run in one JVM reproducible."
  (:require [clai.postgres.sessions :as session]
            [clai.test-support :refer [instrument quiet-logs]]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [malli.core :as m]))

(use-fixtures :once quiet-logs)
(use-fixtures :once instrument)

(defn- with-fresh-namespace
  "Call `f` with the symbol of a session namespace that does not exist yet,
  removing the namespace again afterwards."
  [session-id f]
  (let [ns-sym (session/ns-symbol session-id)]
    (remove-ns ns-sym)
    (try
      (f ns-sym)
      (finally
        (remove-ns ns-sym)))))

;; ---------------------------------------------------------------------------
;; Naming
;; ---------------------------------------------------------------------------

(deftest session-id-reads-a-map-or-a-bare-id
  (is (= "12" (session/session-id "12")))
  (is (= "12" (session/session-id {:sessionId "12"})))
  (is (nil? (session/session-id nil))))

(deftest ns-symbol-names-the-session-namespace
  (is (= 'sessions.123 (session/ns-symbol "123")))
  (is (= 'sessions.abc-def (session/ns-symbol {:sessionId "abc-def"})))
  (is (= 'sessions.a_b (session/ns-symbol "a/b")))
  (is (= 'sessions.unnamed (session/ns-symbol ""))))

;; ---------------------------------------------------------------------------
;; Building
;; ---------------------------------------------------------------------------

(deftest build!-binds-the-session-and-its-cwd
  (with-fresh-namespace "builder-test"
    (fn [ns-sym]
      (let [session {:sessionId "builder-test" :cwd "/tmp"}
            ns      (session/build! {:session session
                                     :namespace ns-sym
                                     :cwd       "/"})]
        (is (= ns-sym (ns-name ns)))
        (is (= (assoc session :cwd "/")
               (var-get (get (ns-interns ns) 'current-session))))
        (is (= "/" (var-get (get (ns-interns ns) '*cwd*))))))))

(deftest build!-seeds-a-fresh-namespace-with-the-agent-helpers
  (with-fresh-namespace "seeded"
    (fn [ns-sym]
      (let [ns (session/build! {:session {:sessionId "seeded" :cwd "/tmp"}})]
        (is (= ns-sym (ns-name ns)))
        (is (str/includes? (:doc (meta ns)) "seeded"))
        ;; The session-inspection helpers of `clai.home.core`.
        (doseq [sym '[help tools tool context session history active-plugins
                      vars var-detail]]
          (is (some? (get (ns-map ns) sym)) (str "missing helper " sym)))
        ;; Its aliases too, so evaluated code can reach the namespaces it
        ;; most often wants.
        (doseq [alias '[eval registry sessions clj plugins json shell io str]]
          (is (some? (get (ns-aliases ns) alias)) (str "missing alias " alias)))
        ;; And the `clai.repl` helpers, so a session namespace can drive its
        ;; own session.
        (doseq [sym '[new! resume! prompt! history! $]]
          (is (some? (get (ns-map ns) sym)) (str "missing repl helper " sym)))))))

(deftest build!-can-seed-from-another-namespace
  (with-fresh-namespace "seed-source"
    (fn [ns-sym]
      (let [source-sym 'clai.session-namespaces-test-seed-source]
        (try
          (let [source-var (intern (create-ns source-sym) 'seeded-value 42)
                ns         (session/build! {:session   {:sessionId "seeded"}
                                            :namespace ns-sym
                                            :seed-from source-sym})]
            (is (identical? source-var (get (ns-map ns) 'seeded-value))))
          (finally
            (remove-ns source-sym)))))))

(deftest build!-keeps-the-definitions-of-an-existing-namespace
  (with-fresh-namespace "revisited"
    (fn [ns-sym]
      (let [session {:sessionId "revisited"}
            home    *ns*]
        (session/build! {:session session})
        ;; The `in-ns` inside the `eval` moves the test thread into the
        ;; session namespace; move it back so later tests are not left
        ;; evaluating there (its `*cwd*` would shadow their bindings).
        (try
          (eval `(do (in-ns '~ns-sym) (def ~'kept 42)))
          (finally
            (in-ns (ns-name home))))
        (is (= 42 (var-get (get (ns-interns (find-ns ns-sym)) 'kept))))
        (let [ns (session/build! {:session (assoc session :cwd "/tmp")})]
          (is (= 42 (var-get (get (ns-interns ns) 'kept))))
          (is (= "/tmp" (var-get (get (ns-interns ns) '*cwd*)))
              "the session's cwd is refreshed on a later visit"))))))

(deftest ensure!-builds-a-namespace-on-first-use-only
  (with-fresh-namespace "ensured"
    (fn [ns-sym]
      (let [session {:sessionId "ensured" :cwd "/tmp"}
            built   (atom 0)
            build!  session/build!]
        (is (nil? (find-ns ns-sym)))
        (with-redefs [session/build! (fn [opts]
                                       (swap! built inc)
                                       (build! opts))]
          (is (= ns-sym (ns-name (session/ensure! {:session session}))))
          (is (= ns-sym (ns-name (session/ensure! {:session session}))))
          (is (= 1 @built) "an existing namespace is not rebuilt"))))))

(deftest build!-validates-its-options
  (is (m/validate session/BuildOpts {:session {:sessionId "12"}}))
  (is (not (m/validate session/BuildOpts {:session {:cwd "/tmp"}}))
      "a session needs an id"))
