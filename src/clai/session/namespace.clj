(ns clai.session.namespace
  "The Clojure namespace a session's code runs in.

  Every session owns exactly one namespace, `sessions.<id>`. It is the
  namespace `eval_clojure` evaluates the agent's code in, the namespace
  `clai.repl/new!` and `clai.repl/resume!` move the user's REPL into, and the
  namespace the web daemon's REPL panel evaluates in. One namespace per
  session keeps `*cwd*` and the definitions made in it attached to the
  session they belong to, and it is what lets a `def` the agent makes be seen
  by the user sitting in the same session.

  A fresh namespace is seeded with the helpers of `clai.home.core` and
  `clai.repl` (see `seed!`), so code evaluated in it can inspect the session
  it runs in and drive that session. Building a namespace goes through the
  `:namespace-builder` plugin hook, so a plugin can seed extra Vars into a
  session's namespace; see `clai.plugins`.

      (ns-symbol \"12\")                                   ; => sessions.12
      (build! {:session {:sessionId \"12\" :cwd \"/repo\"}}) ; => the namespace
      (ensure! {:session {:sessionId \"12\"}})              ; build on first use"
  (:require [clai.plugins :as plugins]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def Session
  "Malli schema for the session maps a namespace can be built from."
  [:map
   [:sessionId :string]
   [:cwd {:optional true} [:maybe :string]]])

(def Namespace
  "Malli schema for a Clojure namespace object."
  [:fn #(instance? clojure.lang.Namespace %)])

(def BuildOpts
  "Malli schema for the options map [[build!]] accepts.

  `:session` is the session the namespace belongs to. `:namespace` overrides
  the default `sessions.<id>` name, `:cwd` overrides the working directory
  stored on the namespace's `*cwd*` Var, `:plugins` selects the
  `:namespace-builder` plugins that run, and `:seed-from` names the namespace
  whose aliases and Vars a fresh session namespace is seeded from
  ([[default-seed-namespace]])."
  [:map
   [:session Session]
   [:namespace {:optional true} [:maybe :symbol]]
   [:cwd {:optional true} [:maybe :string]]
   [:plugins {:optional true} [:maybe [:sequential :string]]]
   [:seed-from {:optional true} [:maybe :symbol]]])

;; ---------------------------------------------------------------------------
;; Naming
;; ---------------------------------------------------------------------------

(def ^:private ns-prefix
  "Prefix of the namespace a session's code runs in."
  "sessions")

(defn session-id
  "Read a session id out of a session map or a bare session id, as a string.
  Returns nil for nil."
  {:malli/schema [:-> [:maybe [:or :string :map]] [:maybe :string]]}
  [session]
  (cond
    (nil? session) nil
    (map? session) (some-> (:sessionId session) str)
    :else          (str session)))

(defn- ns-segment
  "A namespace-safe version of session id `id`.

  Session ids are database keys, but agents are free to render them however
  they like; characters that cannot appear in a namespace name are replaced
  with `_`."
  [id]
  (let [id (str id)]
    (if (str/blank? id)
      "unnamed"
      (str/replace id #"[^A-Za-z0-9_.-]" "_"))))

(defn ns-symbol
  "The symbol naming the namespace of `session`: `sessions.<id>`.

  `session` is a session map or a bare session id. The id is made
  namespace-safe by replacing everything but letters, digits, `.`, `_` and
  `-` with `_`."
  {:malli/schema [:-> [:or :string :map] :symbol]}
  [session]
  (symbol (str ns-prefix "." (ns-segment (session-id session)))))

;; ---------------------------------------------------------------------------
;; Seeding
;; ---------------------------------------------------------------------------

(def default-seed-namespace
  "The namespace a fresh session namespace is seeded from: the agent's
  helpers, `clai.home.core`.

  So that `eval_clojure` code finds `(tools)`, `(context)`, `(session)`,
  `(history)`, and the rest of the session-inspection helpers wherever it
  runs. A caller may name another namespace with `:seed-from`; the `clai.repl`
  helpers are always referred as well."
  'clai.home.core)

(defn- load-namespace
  "The namespace named `sym`, requiring it when it is on the class path and
  not loaded yet. Returns nil when it cannot be loaded, so an optional seed
  source never fails a build."
  [sym]
  (or (find-ns sym)
      (try
        (require sym)
        (find-ns sym)
        (catch Throwable e
          (tel/log! {:level :debug
                     :id    ::seed-namespace-require-failed
                     :data  {:namespace (str sym)
                             :error     (ex-message e)}}
                    "Could not load the namespace to seed a session namespace from")
          nil))))

(defn- refer-publics!
  "Refer every public Var of namespace `from` into `ns`."
  [ns from]
  (doseq [[sym v] (ns-publics from)]
    (.refer ^clojure.lang.Namespace ns sym v))
  ns)

(defn- refer-all!
  "Refer every Var of namespace `from`, and add its aliases (`git`, `docker`,
  `json`, ...), to `ns`, so code written in `ns` can use the same helpers."
  [ns from]
  (doseq [[alias target] (ns-aliases from)]
    (.addAlias ^clojure.lang.Namespace ns alias target))
  (doseq [[sym v] (ns-map from)
          :when (var? v)]
    (.refer ^clojure.lang.Namespace ns sym v))
  ns)

(defn- seed!
  "Fill a fresh session namespace `ns` with the REPL's helpers.

  `clai.repl`'s helpers are always referred, so a session namespace can drive
  its own session, and `from` ([[default-seed-namespace]] unless the caller
  chose another) contributes its aliases and Vars. Either source is skipped
  when it is not loadable, which keeps a session namespace usable in a runtime
  that has only part of `clai` on the class path."
  [ns from]
  (binding [*ns* ns]
    (refer 'clojure.core))
  (when-let [repl-ns (load-namespace 'clai.repl)]
    (refer-publics! ns repl-ns))
  (when-let [from-ns (load-namespace from)]
    (refer-all! ns from-ns))
  ns)

(defn- intern-session-var!
  "Intern `sym` with `value` in session namespace `ns` and return the Var.

  Seeding may have referred a Var of the same name from another namespace;
  drop such a refer first so the namespace gets its own Var instead of the
  \"already refers to\" warning a replacing `refer` prints."
  [ns sym value]
  (when-let [existing (get (ns-map ns) sym)]
    (when-not (and (var? existing)
                   (identical? ns (.ns ^clojure.lang.Var existing)))
      (ns-unmap ns sym)))
  (intern ns sym value))

;; ---------------------------------------------------------------------------
;; Building
;; ---------------------------------------------------------------------------

(defn- default-cwd
  "The working directory used when a session has none: the JVM's own."
  []
  (str (System/getProperty "user.dir")))

(defn- build-default
  "Create and return the namespace `opts` describes, without running plugin
  hooks.

  The namespace is `sessions.<id>` unless `opts` supplies `:namespace`. On
  first use it is seeded from `:seed-from` and its `:doc` is set; a namespace
  that already exists (because the session was visited earlier in this JVM)
  keeps the definitions made in it. Either way, its `current-session` Var is
  set to `:session` and its `*cwd*` Var is set to the effective working
  directory (`:cwd`, then the session's `:cwd`, then the JVM's working
  directory). The caller is responsible for switching into the returned
  namespace."
  [{:keys [session namespace cwd seed-from]
    :or   {seed-from default-seed-namespace}}]
  (let [cwd     (str (or cwd (:cwd session) (default-cwd)))
        session (assoc session :cwd cwd)
        id      (session-id session)
        ns-sym  (or namespace (ns-symbol session))
        ns      (find-ns ns-sym)
        fresh?  (nil? ns)
        ns      (or ns (create-ns ns-sym))]
    (when fresh?
      (seed! ns seed-from)
      (alter-meta! ns assoc
                   :doc (str "REPL namespace for clai session " id ".")))
    (let [v (intern-session-var! ns 'current-session session)]
      (alter-meta! v assoc
                   :doc (str "The clai session selected in this namespace ("
                             id ").")))
    (let [v (intern-session-var! ns '*cwd* cwd)]
      ;; Clojure 1.12 keeps dynamic-ness on the Var itself, so mark it there
      ;; as well as in the metadata (`def ^:dynamic` does both).
      (.setDynamic ^clojure.lang.Var v true)
      (alter-meta! v assoc
                   :dynamic true
                   :doc (str "Working directory for shell helpers called in "
                             "this clai session namespace (" id ").")))
    ns))

(defn build!
  "Create or refresh the namespace `opts` describes, a [[BuildOpts]] map, and
  return it.

  The default builder ([[build-default]]) creates or refreshes
  `sessions.<id>` as documented there. The `:namespace-builder` plugin hooks
  wrap it, so plugins can change options, seed extra Vars, or replace the
  resulting namespace entirely. Hooks run in plugin priority order and call
  `next` to continue.

  The caller is responsible for switching into the returned namespace."
  {:malli/schema [:-> BuildOpts Namespace]}
  [opts]
  (plugins/build-namespace opts build-default))

(defn ensure!
  "The namespace `opts` describes, building it when this JVM has not created
  it yet.

  Building runs the `:namespace-builder` plugin hooks, so this is the entry
  point for a caller that wants the session's namespace without caring
  whether it already exists -- `eval_clojure` using it as the namespace to
  evaluate in, for example. An existing namespace keeps the definitions made
  in it."
  {:malli/schema [:-> BuildOpts Namespace]}
  [opts]
  (or (find-ns (or (:namespace opts) (ns-symbol (:session opts))))
      (build! opts)))

