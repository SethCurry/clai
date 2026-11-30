(ns clai.agent.sessions
  "The agent's session operations: create, load, list, rename, resume, and
  delete.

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
            [clai.util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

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
