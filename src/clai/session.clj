(ns clai.session
  "The session half of `clai`: the operations that create, load, list,
  rename, resume, and delete sessions, and the Clojure namespace each
  session's code runs in.

  ## Session namespaces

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
      (ensure! {:session {:sessionId \"12\"}})              ; build on first use

  ## Session operations

  Every operation takes the agent map from `clai.agent.core/make-agent`
  first and an options map second -- the shape the daemon's HTTP layer and
  the REPL dispatch on. Sessions persist through `clai.daemon.postgres.sessions`.

  A new session records the system prompt assembled by
  `clai.agent.system-prompt`: the selected agent configuration's prompt (or
  the agent's configured prompt), plus any `AGENTS.md` in the session's
  working directory.

  Naming a session from its first prompt is `clai.agent.titles`'s job (see
  `clai.agent.titles/name-session!`); these operations only ever carry an
  explicit `:title`."
  (:require [clai.agent.system-prompt :as system-prompt]
            [clai.daemon.postgres.configs :as agent-configs]
            [clai.daemon.postgres.sessions :as store]
            [clai.plugins :as plugins]
            [clai.util]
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

;; ---------------------------------------------------------------------------
;; Session helpers
;; ---------------------------------------------------------------------------

(defn- sync-session-cwd
  "Return `session` with `:cwd` replaced by `cwd` -- persisting the change --
  when the caller supplied a different working directory."
  [postgres session cwd]
  (if (and (some? cwd) (not= (str cwd) (:cwd session)))
    (store/save-session postgres (assoc session :cwd (str cwd)))
    session))

(defn- session-summary
  "Shape one session-store summary for the session picker.

  Sessions carry `createdAt` rather than an update timestamp, so that is what
  the picker sorts and displays. `:title` is nil until the session is named."
  [{:keys [sessionId title cwd configId createdAt]}]
  (cond-> {:sessionId sessionId
           :title     title
           :cwd       (or cwd "")}
    (some? configId)  (assoc :configId configId)
    (some? createdAt) (assoc :createdAt createdAt)))

;; ---------------------------------------------------------------------------
;; Session operations
;; ---------------------------------------------------------------------------

(defn new-session!
  "Create a session for `{:keys [cwd title configId]}` and record its system
  prompt (the selected agent configuration's prompt, or the configured prompt,
  plus any `AGENTS.md`). The selected configuration's `:plugins` choose the
  plugins active for the session; when it has none, the agent's `:plugins`
  apply (nil means every enabled plugin). Returns `{:sessionId id :configId
  id}`."
  {:malli/schema [:-> :map [:map
                            [:cwd {:optional true} [:maybe :string]]
                            [:title {:optional true} [:maybe :string]]
                            [:configId {:optional true}
                             [:maybe [:or :string :int]]]]
                  :map]}
  [agent {:keys [cwd title configId]}]
  (let [{:keys [postgres sys-prompt]} agent
        config     (if (str/blank? (str configId))
                     nil
                     (or (agent-configs/load-config postgres (str configId))
                         (throw (ex-info (str "No agent configuration " configId)
                                         {:configId configId}))))
        plugins    (if (and config (contains? config :plugins))
                     (:plugins config)
                     (:plugins agent))
        session    (store/create-session postgres
                                          {:cwd      cwd
                                           :title    title
                                           :configId (:configId config)})
        sys-prompt (or (:system-prompt config) sys-prompt)]
    (run! #(store/append-history postgres (:sessionId session) %)
          (system-prompt/system-history sys-prompt (:cwd session) plugins))
    (cond-> {:sessionId (:sessionId session)}
      (some? (:configId session)) (assoc :configId (:configId session)))))

(defn load-session!
  "Load and optionally re-root a persisted session.

  `opts` is `{:keys [sessionId cwd]}`. When `cwd` differs from the stored
  working directory it is persisted. Returns the full session map, or nil when
  `sessionId` names no recorded session."
  {:malli/schema [:-> :map [:map [:sessionId {:optional true} [:maybe :string]]
                            [:cwd {:optional true} [:maybe :string]]]
                  [:maybe :map]]}
  [agent {:keys [sessionId cwd]}]
  (let [{:keys [postgres]} agent]
    (when-not (str/blank? (str sessionId))
      (when-let [session (store/load-session postgres sessionId)]
        (let [session (sync-session-cwd postgres session cwd)]
          (tel/log! {:level :info
                     :id    ::session-loaded
                     :data  {:sessionId sessionId
                             :cwd       (:cwd session)
                             :messages  (count (:history session))}}
                    "Loaded session")
          session)))))

(defn session-cwd!
  "Return `sessionId`'s working directory, or nil when no such session is
  recorded.

  Reads only the session's metadata row, so callers that do not need the
  conversation -- such as the web UI's path completion -- avoid loading
  its history or triggering [[load-session!]]'s side effects."
  {:malli/schema [:-> :map [:map [:sessionId {:optional true} [:maybe :string]]]
                  [:maybe :string]]}
  [agent {:keys [sessionId]}]
  (when-not (str/blank? (str sessionId))
    (store/session-cwd (:postgres agent) (str sessionId))))

(defn list-sessions!
  "List recorded sessions, optionally filtered to `opts`'s exact `:cwd`.
  Returns `{:sessions [summary ...]}`."
  {:malli/schema [:-> :map [:map [:cwd {:optional true} [:maybe :string]]] :map]}
  [agent {:keys [cwd]}]
  (let [postgres  (:postgres agent)
        summaries (cond->> (store/list-session-summaries postgres)
                    (some? cwd) (filter #(= cwd (:cwd %))))]
    (tel/log! {:level :debug
               :id    ::session-list
               :data  {:count (count summaries)}}
              "Listed sessions")
    {:sessions (mapv session-summary summaries)}))

(defn delete-session!
  "Delete the session named by `opts`'s `:sessionId`."
  {:malli/schema [:-> :map [:map [:sessionId :string]] :map]}
  [agent {:keys [sessionId]}]
  (store/delete-session (:postgres agent) sessionId)
  (tel/log! {:level :debug
             :id    ::session-dropped
             :data  {:sessionId sessionId}}
            "Dropped session")
  {})

(defn rename-session!
  "Set the human-readable title of the session named by `opts`'s
  `:sessionId`. A blank `:title` clears it. Returns the updated session
  summary, or nil when the session is unknown."
  {:malli/schema [:-> :map [:map
                            [:sessionId :string]
                            [:title {:optional true} [:maybe :string]]]
                  [:maybe :map]]}
  [agent {:keys [sessionId title]}]
  (when-let [renamed (store/rename-session (:postgres agent)
                                           sessionId title)]
    (tel/log! {:level :info
               :id    ::session-renamed
               :data  {:sessionId sessionId :title (:title renamed)}}
              "Renamed session")
    (session-summary renamed)))

(defn resume-session!
  "Resume the session named by `opts`.

  Session ids are assigned by the database, so a requested id that is not
  recorded cannot be reused: an unknown session degrades to a new session
  (with the configured system prompt plus any `AGENTS.md` in `cwd`) and the
  reply carries the new id."
  {:malli/schema [:-> :map [:map [:sessionId {:optional true} [:maybe :string]]
                            [:cwd {:optional true} [:maybe :string]]] :map]}
  [agent {:keys [cwd] :as opts}]
  (if-let [session (load-session! agent opts)]
    (do
      (tel/log! {:level :debug
                 :id    ::session-resumed
                 :data  {:sessionId (:sessionId session)}}
                "Resumed existing session")
      {:sessionId (:sessionId session)})
    {:sessionId (:sessionId (new-session! agent {:cwd cwd}))}))
