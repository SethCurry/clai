(ns clai.util
  "Small shared helpers used across `clai` namespaces.

  This namespace deliberately depends only on malli, Telemere, and the
  standard library, so any other `clai` namespace can use it without pulling
  in the agent, provider, or tool layers.

  Requiring it configures Telemere's minimum level from `CLAI_LOG_LEVEL`
  (default `:debug`), and it is also the home of the runtime Malli
  instrumentation: `:malli/schema` metadata on a Var is only documentation
  until [[collect-schemas!]] registers the schema and [[instrument!]]
  instruments the Var, after which the function validates its arguments and
  return values when called. Test namespaces are skipped, so the test suite's
  helpers are never instrumented."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [malli.instrument :as mi]
            [taoensso.telemere :as tel])
  (:import [java.io ByteArrayOutputStream File InputStream PushbackReader]
           [java.net URL]
           [java.nio.charset StandardCharsets]
           [java.util Arrays]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def non-empty-string
  "A string of at least one character."
  [:re #".+"])

;; ---------------------------------------------------------------------------
;; Var re-export
;; ---------------------------------------------------------------------------

(defmacro import-vars
  "Define public vars in the current namespace that alias the implementation
  vars named by `syms`, copying their docs, arglists, and malli schemas."
  [& syms]
  `(do
     ~@(for [sym syms]
         (let [local (symbol (name sym))]
           `(do
              (def ~local ~sym)
              (alter-meta! (var ~local)
                           merge
                           (select-keys (meta (var ~sym))
                                        [:doc :arglists :malli/schema])))))))

;; ---------------------------------------------------------------------------
;; Logging
;; ---------------------------------------------------------------------------

(defn- env-log-level
  "Return `CLAI_LOG_LEVEL` as a keyword, or `:debug` when unset or blank. The
  value is not validated here; [[init-logging!]] ignores levels Telemere
  rejects."
  {:malli/schema [:-> :keyword]}
  []
  (or (some-> (System/getenv "CLAI_LOG_LEVEL")
              (str/trim)
              (not-empty)
              (str/lower-case)
              (keyword))
      :debug))

(defn init-logging!
  "Set the Telemere minimum level from `CLAI_LOG_LEVEL`, defaulting to `:debug`
  when it is unset. Idempotent; runs automatically when this namespace loads."
  {:malli/schema [:-> :nil]}
  []
  (let [level (env-log-level)]
    (try
      (tel/set-min-level! level)
      (catch Throwable e
        (tel/log! {:level :warn
                   :id    ::invalid-log-level
                   :data  {:value (str level)
                           :error (or (ex-message e) (str (class e)))}}
                  "Ignoring invalid CLAI_LOG_LEVEL"))))
  nil)

(defonce ^:private _init
  ;; Run once per process; reloading this namespace keeps the current minimum
  ;; level and installed handlers untouched.
  (init-logging!))

;; ---------------------------------------------------------------------------
;; Malli instrumentation
;; ---------------------------------------------------------------------------

(defn- test-namespace?
  "True when `ns-name` is one of the project's test namespaces, which
  [[collect-schemas!]] skips so test helpers are never instrumented."
  [ns-name]
  (let [n (str ns-name)]
    (or (= n "clai.test-support")
        (str/ends-with? n "-test"))))

(defn clai-namespaces
  "Return the loaded `clai` namespaces eligible for instrumentation, sorted
  by name. Dynamically loaded namespaces (for example, a provider written at
  runtime) are included the next time [[collect-schemas!]] runs."
  []
  (->> (all-ns)
       (map ns-name)
       (filter #(str/starts-with? (str %) "clai."))
       (remove test-namespace?)
       sort
       vec))

(defn collect-schemas!
  "Collect the `:malli/schema` metadata from every public Var in the loaded
  `clai` namespaces, registering the schemas with Malli. Returns the collected
  vars."
  []
  (let [nses   (clai-namespaces)
        schema (mi/clj-collect! {:ns nses})]
    (tel/log! {:level :debug
               :id    ::collected
               :data  {:namespaces (count nses)
                       :schemas    (count schema)}}
              "Collected malli function schemas")
    schema))

(defn instrument!
  "Collect the loaded `clai` namespaces' function schemas and instrument their
  Vars, so the functions validate their arguments and return values when
  called. Run it again after loading new `clai` namespaces. Safe to call
  repeatedly: existing instrumentation is replaced, not nested. Returns the
  instrumented Vars."
  []
  (collect-schemas!)
  (let [vars (mi/instrument!)]
    (tel/log! {:level :debug
               :id    ::instrumented
               :data  {:vars (count vars)}}
              "Enabled malli runtime instrumentation")
    vars))

(defn unstrument!
  "Remove Malli instrumentation from the instrumented Vars."
  []
  (mi/unstrument!)
  nil)

;; ---------------------------------------------------------------------------
;; Validation
;; ---------------------------------------------------------------------------

(defn validate!
  "Validate `value` against malli `schema`, returning `value` when it is
  valid or throwing an `ex-info` with a human-readable explanation otherwise.

  `label` names what is being validated (for example `\"chat request\"`) and
  appears in both the error message and the logged signal, so a bad request in
  a log is easy to trace back to its caller."
  [schema value label]
  (if-let [errors (and schema (m/explain schema value))]
    (let [explained (me/humanize errors)]
      (tel/log! {:level :error
                 :id    ::invalid-value
                 :data  {:label label :errors explained}}
                (str "Invalid " label))
      (throw (ex-info (str "Invalid " label ": " (pr-str explained))
                      {:label   label
                       :schema  schema
                       :value   value
                       :errors  errors})))
    value))

;; ---------------------------------------------------------------------------
;; Errors
;; ---------------------------------------------------------------------------

(defn error-message
  "Return the message of `e`, falling back to its class name when the
  throwable carries no message."
  [e]
  (or (ex-message e) (str (class e))))

;; ---------------------------------------------------------------------------
;; Bytes
;; ---------------------------------------------------------------------------

(defn ->bytes
  "Coerce `x` to a byte array.

  Accepts a byte array, `InputStream`, `File`, `URL`, or path string. Returns
  nil for nil or any other type, leaving the caller to decide whether that is
  an error."
  [x]
  (cond
    (nil? x)   nil
    (bytes? x) x

    (or (instance? InputStream x)
        (instance? File x)
        (instance? URL x)
        (string? x))
    (with-open [in  (io/input-stream x)
                out (ByteArrayOutputStream.)]
      (io/copy in out)
      (.toByteArray out))

    :else nil))

(defn read-at-most
  "Read up to `n` bytes from `in`, returning a byte array (possibly shorter).
  Stops at EOF."
  [^InputStream in n]
  (let [buf (byte-array n)]
    (loop [off 0]
      (if (>= off n)
        buf
        (let [read-n (.read in buf off (- n off))]
          (if (neg? read-n)
            (Arrays/copyOf buf off)
            (recur (+ off read-n))))))))

(defn read-text
  "Read at most `max-bytes` from `in` as UTF-8 text.

  Returns `{:text ... :truncated? ...}`; text past the cap is left unread."
  [^InputStream in max-bytes]
  (let [data       (read-at-most in (inc max-bytes))
        truncated? (> (alength ^bytes data) max-bytes)
        ^bytes kept (if truncated? (Arrays/copyOf ^bytes data (int max-bytes)) data)]
    {:text       (String. kept StandardCharsets/UTF_8)
     :truncated? truncated?}))

;; ---------------------------------------------------------------------------
;; Maps
;; ---------------------------------------------------------------------------

(defn select-present
  "Return the entries of `m` whose keys are in `ks` and whose values are
  non-nil, in the order of `ks`."
  [m ks]
  (into {}
        (keep (fn [k] (when-some [v (get m k)] [k v])))
        ks))

;; ---------------------------------------------------------------------------
;; EDN files
;; ---------------------------------------------------------------------------

(defn read-edn-file
  "Read `file` as EDN, returning its value (nil for an empty file).

  Read failures are logged under `opts`' `:error-id` and rethrown as an
  `ex-info` naming the file, so a malformed file is easy to spot. `opts`:

    :error-id  the telemere signal id for the failure
    :label     what to call the file in the error message (default \"EDN\")
    :data      extra data to include in the error signal
    :readers   a `clojure.edn/read` tag-reader map, when custom tagged
               literals are expected"
  ([file] (read-edn-file file nil))
  ([^File file {:keys [error-id label data readers]
                :or   {label "EDN"}}]
   (try
     (with-open [r (PushbackReader. (io/reader file))]
       (edn/read (cond-> {:eof nil}
                   readers (assoc :readers readers))
                 r))
     (catch Throwable e
       (tel/error! {:id   error-id
                    :data (merge {:file (.getAbsolutePath file)} data)}
                   e)
       (throw (ex-info (str "Failed to read " label " "
                            (.getAbsolutePath file) ": "
                            (error-message e))
                       {:file file :cause e}))))))
