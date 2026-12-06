(ns clai.agent.tools.builtin.eval
  "Built-in `eval_clojure` tool, which evaluates Clojure code in the agent's
  own running runtime.

  Code runs in the namespace the call's session owns, `sessions.<session-id>`
  (see `clai.postgres.sessions`), which is the namespace a user REPL in
  that session sits in and which is seeded with helpers for inspecting the
  live session: the tools the agent can call, the session's stored history,
  the namespaces and Vars of the running process, and the active plugins. A
  call without a session (one made from a plain REPL, for example) runs in
  `clai.home.core` instead, which provides the same helpers.

  While a call is being evaluated, its session context is bound to
  [[*context*]] so that evaluated code can look at the live session."
  (:require [clai.agent.tools.builtin.common :as common]
            [clai.postgres.sessions :as session]
            [clai.util :as util]
            [clojure.string :as str]
            [taoensso.telemere :as tel])
  (:import [java.io PrintWriter StringWriter]
           [java.nio.charset StandardCharsets]))

;; ---------------------------------------------------------------------------
;; Limits
;; ---------------------------------------------------------------------------

(def max-result-bytes
  "How much of an `eval_clojure` result is returned to the model. Results
  longer than this are cut so one evaluation cannot flood the session history."
  common/max-output-bytes)

(def ^:private max-trace-frames
  "How many stack frames [[error-text]] shows from a failed evaluation."
  10)

(def ^:private print-length
  "`*print-length*` used for the result value, so printing an infinite or huge
  collection terminates. Truncated output ends in `...`."
  200)

(def ^:private print-level
  "`*print-level*` used for the result value, so printing deeply nested data
  stays readable. Truncated output ends in `#`."
  20)

;; ---------------------------------------------------------------------------
;; Evaluation environment
;; ---------------------------------------------------------------------------

(def fallback-namespace
  "Namespace that `eval_clojure` code runs in when the call names neither a
  `namespace` argument nor a session: the agent's helper namespace,
  `clai.home.core`.

  A call that runs in a session evaluates in the session's own namespace
  instead, see [[session-namespace]]."
  "clai.home.core")

(def ^:dynamic *context*
  "The session context of the `eval_clojure` call being evaluated: the `ctx`
  map described by `clai.agent.tools.schema/tool-ctx`, carrying at least
  `:cwd` and, in a live agent, `:session-id`, `:model`, `:tool-registry`, and
  `:postgres`.

  The helpers seeded into the session's namespace read it, so evaluated code
  can inspect the session it is running in. It is nil outside a tool call, for
  example when code is evaluated from a plain REPL."
  nil)

(defn- empty-namespace
  "Create the namespace named `sym` with nothing but `clojure.core` referred,
  for a runtime where [[fallback-namespace]] cannot be loaded. Returns the
  namespace."
  [sym]
  (let [n (create-ns sym)]
    (binding [*ns* n]
      (refer 'clojure.core))
    n))

(defn load-namespace
  "Resolve `ns-name` (a string or symbol) to a loaded namespace, requiring it
  if it is not loaded yet. Returns nil when it cannot be loaded, so the caller
  can decide whether that is an error."
  {:malli/schema [:-> [:or :string :symbol] [:maybe :any]]}
  [ns-name]
  (let [sym (symbol (str ns-name))]
    (or (find-ns sym)
        (try
          (require sym)
          (find-ns sym)
          (catch Throwable e
            (tel/log! {:level :debug
                       :id    ::eval-namespace-require-failed
                       :data  {:namespace (str sym)
                               :error     (util/error-message e)}}
                      "Could not load namespace for eval_clojure")
            nil)))))

(defn session-namespace
  "The namespace `ctx`'s session runs in, built on first use from `:session-id`
  and `:cwd`, or nil when the call names no session.

  It is the namespace the agent's code, the user's REPL, and the web REPL
  panel all evaluate in, so a `def` made here is visible to all of them."
  {:malli/schema [:-> [:map] [:maybe :any]]}
  [ctx]
  (when-let [id (:session-id ctx)]
    (session/ensure! {:session {:sessionId (str id) :cwd (:cwd ctx)}})))

(defn eval-namespace
  "The namespace object to evaluate in, given the tool call's `args` and
  `ctx`.

  An explicit `namespace` argument names it and is required from the class
  path when it is not loaded. Otherwise the call's session namespace is used
  ([[session-namespace]]), and [[fallback-namespace]] when the call has no
  session. Throws when an explicitly named namespace cannot be loaded."
  {:malli/schema [:-> [:map] [:map] :any]}
  [{:keys [namespace]} ctx]
  (let [ns-name (str namespace)]
    (if (str/blank? ns-name)
      (or (session-namespace ctx)
          (load-namespace fallback-namespace)
          (empty-namespace fallback-namespace))
      (or (load-namespace ns-name)
          (throw (ex-info (str "No such namespace: " ns-name
                               "; pass `namespace` as a loaded namespace such "
                               "as \"clojure.string\"")
                          {:namespace ns-name}))))))

;; ---------------------------------------------------------------------------
;; Evaluation
;; ---------------------------------------------------------------------------

(defn- evaluate
  "Evaluate `code` in namespace object `target`, capturing its printed output.

  Returns `{:printed <string> :value <value>}` on success, or
  `{:printed <string> :error <throwable>}` when evaluation throws."
  [code target]
  (if (str/blank? code)
    {:printed "" :value nil}
    (let [sw (StringWriter.)
          pw (PrintWriter. sw)]
      (try
        (let [value (binding [*out* pw
                              *err* pw
                              *ns*  target]
                      (eval (read-string code)))]
          (.flush pw)
          {:printed (str sw) :value value})
        (catch Throwable e
          (.flush pw)
          {:printed (str sw) :error e})))))

(defn- resolve-eval-namespace
  "The namespace object `args` and `ctx` evaluate in, or a Throwable naming the
  problem when it cannot be resolved (an unknown `namespace` argument, for
  example), so [[eval-clojure-fn]] can report it as text like any other
  error."
  [args ctx]
  (try
    (eval-namespace args ctx)
    (catch Throwable e
      e)))

(defn- root-cause
  "The innermost cause of `error`, which is where the real message of a wrapped
  exception such as the compiler's lives."
  [^Throwable error]
  (loop [e error]
    (if-let [cause (.getCause e)] (recur cause) e)))

(defn- error-text
  "Render `error` as an `Error: ...` line, the message of its innermost cause
  when that says more, the `ex-data` of the exception when it carries any, and
  the first [[max-trace-frames]] stack frames."
  [^Throwable error]
  (let [cause (root-cause error)]
    (str "Error: " (util/error-message error)
         (when-not (identical? cause error)
           (str "\n  caused by: " (util/error-message cause)))
         (when-let [data (ex-data error)]
           (str "\n" (pr-str data)))
         (when-let [frames (seq (.getStackTrace error))]
           (str "\n" (str/join "\n" (map str (take max-trace-frames frames))))))))

(defn- value-text
  "Print `value` as `pr-str` does, bounded by [[print-length]] and
  [[print-level]]. A value that cannot be printed is reported instead of
  failing the evaluation."
  [value]
  (try
    (binding [*print-length* print-length
              *print-level*  print-level]
      (pr-str value))
    (catch Throwable e
      (str "<unprintable value: " (util/error-message e) ">"))))

(defn- truncate-result
  "Cut `text` to at most `max-bytes` UTF-8 bytes, appending a marker that says
  a prefix is all that is shown."
  [text max-bytes]
  (let [^String s     (str text)
        byte-length   (fn [^String x]
                        (alength (.getBytes x StandardCharsets/UTF_8)))]
    (if (<= (byte-length s) max-bytes)
      s
      (loop [n (min (count s) max-bytes)]
        (let [prefix (subs s 0 n)]
          (if (or (zero? n) (<= (byte-length prefix) max-bytes))
            (str prefix "\n… [truncated at " max-bytes " bytes]")
            (recur (quot n 2))))))))

(defn eval-clojure-fn
  "Tool: evaluate a string of Clojure code in the agent's own Clojure
  runtime and return the printed result.

  The code is evaluated in the namespace [[eval-namespace]] picks: an explicit
  `namespace` argument, otherwise the namespace of the call's session --
  `sessions.<session-id>`, the same namespace the user's REPL sits in -- so
  unqualified symbols resolve against that namespace's refers and imports.
  Both printed stdout/stderr (`*out*`/`*err*`) and the evaluation value (via
  `pr-str`) are captured, and the session context is bound to [[*context*]].
  Exceptions are reported, not rethrown."
  {:malli/schema [:-> [:map [:code {:optional true} [:maybe :string]]
                       [:namespace {:optional true} [:maybe :string]]]
                  [:maybe [:map]] :string]}
  [{:keys [code namespace]} ctx]
  (binding [*context* ctx]
    (let [target (resolve-eval-namespace {:namespace namespace} ctx)
          {:keys [printed value error]} (if (instance? Throwable target)
                                        {:printed "" :error target}
                                        (evaluate (str code) target))
          result (if error (error-text error) (value-text value))]
      (truncate-result
       (str (when-not (str/blank? printed)
              (str printed (when-not (str/ends-with? printed "\n") "\n")))
            "=> " result)
       max-result-bytes))))

;; ---------------------------------------------------------------------------
;; Tool definition
;; ---------------------------------------------------------------------------

;; The `eval_clojure` description shown to the model. It doubles as the tool's
;; usage documentation: models reach for a tool they understand, so it says
;; when to prefer evaluation over another tool round, which namespace the code
;; runs in and what that namespace already provides, which helpers report the
;; live session, and that `def` is how a value survives to the next call and
;; into the user's own REPL in the same namespace. Keep it in sync with
;; `clai.postgres.sessions` and `clai.home.core`.
(def tool-description
  "Evaluate one Clojure expression in the same live JVM the agent runs in,
  and get back what it printed plus `=> <pr-str value>`. State persists
  between calls (same process), and `*out*`/`*err*` are captured. Errors come
  back as text, not thrown.

  USE THIS TOOL OFTEN. Before writing code that calls a function, ask one
  question about the running system, or grep the project, evaluate instead --
  it is usually one cheap call where read_file/run_command/another tool round
  would take several. Reaching for it is expected, not a last resort:
  - Look things up: (doc clai.util/error-message), (ns-publics 'clai.plugins),
    (apropos \"session\"), (source clai.util/error-message),
    (vars 'clai.agent.core), (var-detail \"clai.util\" \"error-message\").
  - Inspect the live agent: (tools) lists every tool you can call right now
    (id + description, straight from the live registry, including ones a
    config or plugin added); (tool \"run_command\") gives that tool's full
    schema, i.e. its exact argument names, so you can call it correctly the
    first time. Also (context), (session), (history), (active-plugins).
  - Read the project: (slurp \"src/clai/agent/core.clj\"),
    (->> (file-seq (io/file \".\")) (map str) (filter #(.endsWith ^String % \".clj\")) (take 20)).
  - Compute or transform data with real code instead of by hand: cheshire
    (`json` alias) for JSON, clojure.string, regexes, sorting, counting,
    (shell/sh \"git\" \"status\").
  - Try a fix before reporting it: (require 'my.ns :reload) then call the
    function; run the suite with
    (shell/sh \"lein\" \"test\" :dir \"/path/to/project\") and read :out.

  SAVE WHAT YOU FIND WITH `def`. The user has a REPL open in this same
  namespace, so a Var you define is immediately visible to them, inspectable
  in their next input, and cheap for both of you to reuse:
  - (def failing (filter :failed? (run-tests))) -- then (count failing) or
    (map :name failing) here, or the user types it themselves.
  - Prefer (def x ...) over recomputing an expensive value in a later call,
    and name Vars for what they hold (slow-test-names, not a or tmp1) so the
    user can read your scratchpad.
  - `def` a value instead of hiding it in a `let` when it is worth a second
    look; a `let` binding disappears when the call returns.
  - Only real state that must outlive the process belongs in a file instead;
    scratch values are fine as Vars.

  What the namespace gives you:
  - Code runs in this session's namespace, `sessions.<session-id>`, unless
    `namespace` says otherwise. That is the namespace the user's REPL sits in
    for this session, seeded for exploration: aliases eval, registry,
    sessions, clj, plugins, json, shell, io, str and refers pprint, doc,
    source, dir, apropos, find-doc, plus the helpers (help), (tools),
    (tool id), (context), (session), (history), (vars ns),
    (var-detail ns var), (active-plugins). Call (help) for a cheat sheet.
  - (context) returns the live session: its :cwd is where relative paths and
    shell commands should point, and :session-id identifies this session.
    Code runs in the JVM's own directory ((System/getProperty \"user.dir\")),
    so build absolute paths from (:cwd (context)) when the two differ.
  - (history) returns this session's stored messages (user, assistant, tool
    calls and results) as maps -- read it before repeating work or claiming
    something was not tried.
  - Only one form is read: wrap several in (do ...) or (->> ...).

  Keep results small (a few dozen lines); huge values are truncated. Use the
  `namespace` argument to evaluate elsewhere, e.g. \"clojure.string\"; the
  namespace must be loadable.")

(def ^:private eval-clojure-spec
  {:type "function"
   :function
   {:name "eval_clojure"
    :description tool-description
    :parameters
    {:type "object"
     :properties
     {"code"
      {"type" "string"
       "description" (str "One Clojure expression to evaluate. Wrap several "
                          "forms in (do ...). Use (def name ...) to keep a "
                          "value for later calls and for the user's REPL in "
                          "the same namespace. Its printed output and value "
                          "are returned.")}
      "namespace"
      {"type" "string"
       "description" (str "Namespace to evaluate the code in. Defaults to "
                          "this session's namespace, sessions.<session-id>, "
                          "the namespace the user's REPL sits in for this "
                          "session, preloaded with session-inspection "
                          "helpers. A namespace that is not loaded yet is "
                          "required from the classpath.")}}
     :required ["code"]}}})

(defn tools
  "Return the built-in Clojure evaluation tool maps."
  {:malli/schema [:-> [:vector :map]]}
  []
  [{:id "eval_clojure" :handler eval-clojure-fn :spec eval-clojure-spec}])
