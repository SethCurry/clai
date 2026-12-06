(ns clai.postgres.sessions
  "Agent session storage and operations.

  ## Storage

  Sessions live in the two tables declared in `schema/schema.sql` and created
  by `clai.postgres.core/ensure-schema!`:

      agent_session        id, title, working_directory, created_at
      agent_session_event  append-only event log, one typed JSONB per row

  Every storage function here takes a `clai.postgres.core/Client` as its
  first argument. Build one with `clai.postgres.core/open` (which applies the
  schema immediately), or with `clai.postgres.core/make-client`; either way
  the first storage operation ensures the schema (once per client, see
  `clai.postgres.core/ready`), so a `make-client` client needs no explicit
  `clai.postgres.core/ensure-schema!` call. Because a session is database
  rows, mutations are transactional and a session is visible to every process
  sharing the database.

  A session is one `agent_session` row: a database-assigned id (exposed as a
  string), an optional human-readable title, and the session's working
  directory. Its conversation is the ordered `agent_session_event` rows that
  reference it.

  The event log is message-granular: `append-history` derives the event's
  `event_type` from the chat message's role (`user`/`system` -> `user_prompt`,
  a plain `assistant` message -> `agent_message`, an assistant message
  carrying `:thinking` -> `agent_thought`, an assistant message with
  `:tool_calls` or a `tool` result -> `tool_call`) and stores the whole message
  map in the event's `content`. Reading a history therefore needs only
  `content`, which keeps the Ollama chat request exactly as it was written;
  `event_type` makes the log queryable. `clojure_form` is reserved for
  recording evaluated Clojure forms as events of their own.

  A session that outgrows its token budget is compacted
  (`clai.agent.compaction`), and a compaction never rewrites the log:
  [[append-compaction]] appends one `compaction` event whose payload is the
  summary and how many messages it leaves verbatim. Reading the history
  applies it -- the events before a compaction event are ignored, the summary
  is appended to the session's system prompt, and the messages the event keeps
  follow it -- so the log stays a complete audit trail while
  [[session-history]] returns only what the model is sent. See
  `clai.events.compaction`.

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

  Every session operation takes the agent map from
  `clai.agent.core/make-agent` first and an options map second -- the shape the
  daemon's HTTP layer and the REPL dispatch on. They sit alongside the storage
  functions above, which take a client instead.

  A new session records the system prompt assembled by
  `clai.agent.system-prompt`: the selected agent configuration's prompt (or
  the agent's configured prompt), plus any `AGENTS.md` in the session's
  working directory.

  Naming a session from its first prompt is `clai.agent.titles`'s job (see
  `clai.agent.titles/name-session!`); these operations only ever carry an
  explicit `:title`.

  ## Example

      (require '[clai.postgres.core :as pg]
               '[clai.postgres.sessions :as sessions])

      (def client (pg/open {:host \"localhost\"
                            :database \"clai\"
                            :user \"clai\"
                            :password \"secret\"}))

      (def session (sessions/create-session client {:cwd \"/tmp/project\"}))
      (sessions/append-history client (:sessionId session)
                               {:role \"user\" :content \"hello\"})
      (sessions/load-session client (:sessionId session))"
  (:require [clai.agent.system-prompt :as system-prompt]
            [clai.postgres.core :as postgres]
            [clai.postgres.configs :as agent-configs]
            [clai.events.compaction :as event-compaction]
            [clai.plugins :as plugins]
            [clai.util]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [taoensso.telemere :as tel])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def non-empty-string
  "A string of at least one character."
  postgres/non-empty-string)

(def message
  "A chat message stored in a session's history, shaped like an Ollama chat
  message."
  [:map
   [:role non-empty-string]
   [:content {:optional true} [:or :string [:sequential [:map]]]]
   [:thinking {:optional true} [:maybe :string]]
   [:images {:optional true} [:sequential :string]]
   [:tool_calls {:optional true} [:sequential [:map]]]])

(def session
  "A session state map, as returned by [[create-session]], [[load-session]],
  and [[list-sessions]]. `:title` is nil for an untitled session."
  [:map
   [:sessionId non-empty-string]
   [:title [:maybe :string]]
   [:cwd :string]
   [:configId {:optional true} [:maybe non-empty-string]]
   [:createdAt {:optional true} [:maybe :string]]
   [:history {:optional true} [:vector message]]])

(def session-summary
  "A session state map without `:history`."
  [:map
   [:sessionId non-empty-string]
   [:title [:maybe :string]]
   [:cwd :string]
   [:configId {:optional true} [:maybe non-empty-string]]
   [:createdAt {:optional true} [:maybe :string]]])

(def create-session-opts
  "Options accepted by [[create-session]]."
  [:map
   [:cwd {:optional true} [:or :string [:fn #(instance? File %)]]]
   [:title {:optional true} [:maybe :string]]
   [:configId {:optional true} [:maybe [:or non-empty-string :int]]]])

(def save-session-state
  "A session map accepted by [[save-session]]: the history is replaced and a
  missing `:sessionId` creates a new session. A missing or blank `:title`
  leaves the stored title untouched; use [[rename-session]] to clear it."
  [:map
   [:sessionId {:optional true} [:maybe [:or non-empty-string :int]]]
   [:title {:optional true} [:maybe :string]]
   [:configId {:optional true} [:maybe [:or non-empty-string :int]]]
   [:cwd [:or :string [:fn #(instance? File %)]]]
   [:createdAt {:optional true} [:maybe :string]]
   [:history {:optional true} [:vector message]]])

;; ---------------------------------------------------------------------------
;; Row conversion
;; ---------------------------------------------------------------------------

(defn- normalize-title
  "A trimmed session title, or nil when `title` is blank."
  [title]
  (let [title (some-> title str str/trim)]
    (when-not (str/blank? title) title)))

(defn- row->summary
  "Convert an `agent_session` row to the session summary shape."
  [row]
  (cond-> {:sessionId (str (:id row))
           :title     (normalize-title (:title row))
           :cwd       (:working-directory row)}
    (some? (:agent-config-id row))
    (assoc :configId (str (:agent-config-id row)))

    (some? (:created-at row))
    (assoc :createdAt (postgres/timestamp->iso (:created-at row)))))

(defn- row->session
  "Convert an `agent_session` row plus its `history` to a session state map."
  [row history]
  (assoc (row->summary row) :history history))

(defn- row->event
  "One `agent_session_event` row as `{:id .. :type .. :content ..}`, where
  `:content` is the parsed JSONB payload: a chat message, or a compaction's
  `{:summary .. :keep ..}`."
  [row]
  {:id      (:id row)
   :type    (:event-type row)
   :content (or (postgres/parse-json (:content row) nil) {})})

(defn- compaction-event?
  "True when `event` is a compaction event, which holds no message."
  [event]
  (= "compaction" (:type event)))

(defn- system-message?
  "True when `message` is one of the system messages that open a session."
  [message]
  (= "system" (:role message)))

(defn- apply-compaction
  "Fold compaction `event` into the `history` read so far: the summary takes
  the place of everything before it, except the session's system messages
  (which it is appended to) and the last `:keep` messages."
  [history {:keys [summary keep]}]
  (let [[systems messages] (split-with system-message? history)]
    (into (event-compaction/append-summary systems summary)
          (take-last (long (or keep 0)) messages))))

(defn- events->history
  "Fold an ordered `events` list into the session history the model is sent."
  [events]
  (reduce (fn [history event]
            (if (compaction-event? event)
              (apply-compaction history (:content event))
              (conj history (:content event))))
          []
          events))

(defn ^:no-doc session-key
  "`id` as the `agent_session.id` key it names, or nil when it does not name a
  row.

  Session ids are exposed as strings, and `INSERT` returns the numeric key, so
  both are accepted. Anything non-numeric (for example an externally minted
  UUID) returns nil instead of throwing."
  [id]
  (when (some? id)
    (when-let [n (if (number? id) id (parse-long (str id)))]
      (when (pos? n) n))))

(defn ^:no-doc message->event-type
  "The `agent_session_event_type_t` value recorded for chat `message`."
  [message]
  (let [role (:role message)]
    (cond
      (= role "assistant") (cond
                             (seq (:tool_calls message)) "tool_call"
                             (some? (:thinking message)) "agent_thought"
                             :else                       "agent_message")
      (= role "tool")      "tool_call"
      ;; User turns, and the internal system prompt that opens a session.
      :else                "user_prompt")))

;; ---------------------------------------------------------------------------
;; Session SQL
;; ---------------------------------------------------------------------------

(def ^:private select-session-sql
  "SELECT id, title, working_directory, agent_config_id, created_at
     FROM agent_session
    WHERE id = ?")

(def ^:private list-sessions-sql
  "SELECT id, title, working_directory, agent_config_id, created_at
     FROM agent_session
    ORDER BY created_at, id")

(def ^:private insert-session-sql
  "INSERT INTO agent_session (title, working_directory, agent_config_id)
   VALUES (?, ?, ?)
   RETURNING id, title, working_directory, agent_config_id, created_at")

;; A missing or blank `:title` in `save-session` keeps the stored title, so
;; callers that only move a session's cwd do not wipe it.
(def ^:private update-session-sql
  "UPDATE agent_session
      SET working_directory = ?, agent_config_id = ?, title = COALESCE(?, title)
    WHERE id = ?")

(def ^:private rename-session-sql
  "UPDATE agent_session
      SET title = ?
    WHERE id = ?")

(def ^:private select-history-sql
  "SELECT id, event_type::text AS event_type, content::text AS content
     FROM agent_session_event
    WHERE agent_session_id = ?
    ORDER BY id")

(def ^:private insert-event-sql
  "INSERT INTO agent_session_event (agent_session_id, event_type, content)
   VALUES (?, CAST(? AS agent_session_event_type_t), CAST(? AS jsonb))")

(def ^:private insert-event-if-session-sql
  "INSERT INTO agent_session_event (agent_session_id, event_type, content)
   SELECT ?, CAST(? AS agent_session_event_type_t), CAST(? AS jsonb)
    WHERE EXISTS (SELECT 1 FROM agent_session WHERE id = ?)")

(defn- canonical-cwd
  "The working directory recorded for a session: `File`s and strings are used
  as given, anything else falls back to the JVM's current directory."
  [cwd]
  (cond
    (instance? File cwd) (str cwd)
    (string? cwd)        cwd
    :else                (str (.getCanonicalFile (io/file ".")))))

(defn- history-from
  "Read the history `id`'s model is sent from `connectable`: its event log
  with the session's compactions applied."
  [connectable id]
  (events->history
   (map row->event
        (postgres/exec! connectable ::load-history select-history-sql [id]))))

(defn- insert-event!
  "Append `message` to session `id`'s event log."
  [connectable id message]
  (postgres/exec-one! connectable ::insert-event insert-event-sql
                      [id
                       (message->event-type message)
                       (postgres/->json message "Session message")]))

(defn- insert-compaction!
  "Append a `compaction` event to session `id`'s event log: everything before
  it is summarized by `summary`, except the last `keep` messages."
  [connectable id summary keep]
  (postgres/exec! connectable ::insert-compaction insert-event-sql
                  [id
                   "compaction"
                   (postgres/->json {:summary summary :keep keep}
                                    "Session compaction")]))

(defn- replace-history!
  "Replace session `id`'s event log with `history`."
  [connectable id history]
  (postgres/exec! connectable ::clear-history
                  "DELETE FROM agent_session_event WHERE agent_session_id = ?"
                  [id])
  (doseq [message history]
    (insert-event! connectable id message)))

(defn- warn-unknown-session
  "Log a warning for a mutation targeting a session that does not exist."
  [op session-id]
  (tel/log! {:level :warn
             :id    ::unknown-session
             :data  {:op op :sessionId session-id}}
            "Session not found"))

;; ---------------------------------------------------------------------------
;; Session lifecycle
;; ---------------------------------------------------------------------------

(defn save-session
  "Persist `state` as a session, replacing its message history.

  A `state` without `:sessionId` creates a new session row and returns the
  saved state (including the database-assigned `:sessionId`). A `:sessionId`
  that does not name a row (including an id that is not a database key, such
  as a UUID) returns nil with a warning instead of creating a caller-named
  row.

  A missing or blank `:title` leaves the stored title unchanged; use
  [[rename-session]] to set or clear it."
  {:malli/schema [:-> #'postgres/client-schema #'save-session-state
                  [:maybe #'session]]}
  [client state]
  (let [client  (postgres/ready client)
        state   (-> state
                    (assoc :cwd (canonical-cwd (:cwd state)))
                    (assoc :history (vec (or (:history state) []))))
        _       (postgres/validate! save-session-state state "save-session")
        given   (:sessionId state)
        id      (session-key given)
        config  (session-key (:configId state))
        title   (normalize-title (:title state))
        history (:history state)]
    (jdbc/with-transaction [tx (:datasource client)]
      (if-let [row (cond
                     (nil? given)
                     (postgres/exec-one! tx ::create-session
                                         insert-session-sql
                                         [title (:cwd state) config])

                     id
                     (let [result (postgres/exec-one! tx ::save-session
                                                      update-session-sql
                                                      [(:cwd state) config
                                                       title id])]
                       (when (pos? (postgres/updated-count result))
                         (postgres/exec-one! tx ::reload-session
                                             select-session-sql [id]))))]
        (let [saved (do (replace-history! tx (:id row) history)
                        (row->session row history))]
          (tel/log! {:level :debug
                     :id    ::session-saved
                     :data  {:sessionId (:sessionId saved)
                             :messages  (count history)}}
                    "Saved PostgreSQL session")
          saved)
        (do
          (warn-unknown-session ::save-session given)
          nil)))))

(defn create-session
  "Create and persist a new session, returning its state map.

  Options:

    :cwd       the working directory for the session (defaults to the JVM's
               current directory). The agent also reads `<cwd>/AGENTS.md` for
               project instructions.
    :title     an optional human-readable title for the session.
    :configId  an `agent_config` id to associate with the session. The row is
               validated by the database's foreign key."
  {:malli/schema [:function
                  [:=> [:cat #'postgres/client-schema] #'session]
                  [:=> [:cat #'postgres/client-schema
                         [:maybe #'create-session-opts]]
                   #'session]]}
  ([client] (create-session client nil))
  ([client {:keys [cwd title configId]}]
   (let [session (save-session client {:cwd      (canonical-cwd cwd)
                                       :title    title
                                       :configId configId
                                       :history  []})]
     (tel/log! {:level :info
                :id    ::session-created
                :data  {:sessionId (:sessionId session)
                        :cwd       (:cwd session)
                        :title     (:title session)
                        :configId  (:configId session)}}
               "Created PostgreSQL session")
     session)))

(defn load-session
  "Read and return the state map for `session-id`, or nil when no such session
  is recorded."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe #'session]]}
  [client session-id]
  (let [client (postgres/ready client)]
    (when-let [id (session-key session-id)]
      (let [datasource (:datasource client)]
        (when-let [row (postgres/exec-one! datasource ::load-session
                                          select-session-sql [id])]
          (row->session row (history-from datasource id)))))))

(defn lookup-session
  "Alias for [[load-session]]."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe #'session]]}
  [client session-id]
  (load-session client session-id))

(defn delete-session
  "Delete `session-id` and its event log. Returns true when a session was
  removed, false otherwise."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string boolean?]}
  [client session-id]
  (let [client   (postgres/ready client)
        id       (session-key session-id)
        result   (when id
                   (postgres/exec-one! (:datasource client) ::delete-session
                                       "DELETE FROM agent_session WHERE id = ?"
                                       [id]))
        deleted? (pos? (postgres/updated-count result))]
    (tel/log! {:level :debug
               :id    ::session-deleted
               :data  {:sessionId session-id :deleted? deleted?}}
              "Deleted PostgreSQL session")
    deleted?))

(defn rename-session
  "Set `session-id`'s human-readable title, returning the updated summary, or
  nil when the session is unknown. `title` is trimmed, and a blank title
  clears the stored title."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe :string] [:maybe #'session-summary]]}
  [client session-id title]
  (let [client (postgres/ready client)]
    (if-let [id (session-key session-id)]
      (let [datasource (:datasource client)
            title      (normalize-title title)
            result     (postgres/exec-one! datasource ::rename-session
                                           rename-session-sql
                                           [title id])]
        (if (pos? (postgres/updated-count result))
          (do
            (tel/log! {:level :debug
                       :id    ::session-renamed
                       :data  {:sessionId session-id :title title}}
                      "Renamed PostgreSQL session")
            (row->summary (postgres/exec-one! datasource ::load-session
                                              select-session-sql [id])))
          (do
            (warn-unknown-session ::rename-session session-id)
            nil)))
      (do
        (warn-unknown-session ::rename-session session-id)
        nil))))

(defn session-exists?
  "Return true when `session-id` is recorded."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string boolean?]}
  [client session-id]
  (let [client (postgres/ready client)]
    (boolean
     (when-let [id (session-key session-id)]
       (postgres/exec-one! (:datasource client) ::session-exists
                           "SELECT 1 AS one FROM agent_session WHERE id = ?"
                           [id])))))

(defn session-cwd
  "Return the working directory recorded for `session-id`, or nil when no such
  session is recorded.

  Reads only the session's metadata row, so this is much cheaper than
  [[load-session]] for callers that do not need the conversation -- the web
  UI's path completion runs on every keystroke."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string [:maybe :string]]}
  [client session-id]
  (let [client (postgres/ready client)]
    (when-let [id (session-key session-id)]
      (some-> (postgres/exec-one! (:datasource client) ::load-session
                                  select-session-sql [id])
              row->summary
              :cwd))))

(defn list-sessions
  "Return every session state map, sorted by `:createdAt` ascending, with full
  histories. Use [[list-session-summaries]] for metadata only."
  {:malli/schema [:-> #'postgres/client-schema [:vector #'session]]}
  [client]
  (let [datasource (:datasource (postgres/ready client))
        rows       (postgres/exec! datasource ::list-sessions
                                   list-sessions-sql [])
        events     (postgres/exec! datasource ::list-events
                                   "SELECT agent_session_id, id,
                                           event_type::text AS event_type,
                                           content::text AS content
                                      FROM agent_session_event
                                     ORDER BY agent_session_id, id"
                                   [])
        by-session (reduce (fn [m row]
                             (update m (:agent-session-id row)
                                     (fnil conj [])
                                     (row->event row)))
                           {}
                           events)]
    (mapv (fn [row]
            (row->session row (events->history (get by-session (:id row) []))))
          rows)))

(defn list-session-summaries
  "Like [[list-sessions]] but returns only metadata (no histories), suitable
  for session pickers and other lightweight listings."
  {:malli/schema [:-> #'postgres/client-schema [:vector #'session-summary]]}
  [client]
  (mapv row->summary
        (postgres/exec! (:datasource (postgres/ready client)) ::list-session-summaries
                        list-sessions-sql [])))

;; ---------------------------------------------------------------------------
;; Session history
;; ---------------------------------------------------------------------------

(defn session-history
  "Return `session-id`'s history as the model is sent it: the messages its
  event log records, with the session's compactions applied (see
  [[append-compaction]]).

  Returns `[]` when the session is unknown or has no events."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:vector #'message]]}
  [client session-id]
  (if-let [id (session-key session-id)]
    (history-from (:datasource (postgres/ready client)) id)
    []))

(defn append-history
  "Append `msg` to session `session-id`'s event log. Returns the message that
  was appended, or nil (with a warning) when the session is unknown."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string #'message
                  [:maybe #'message]]}
  [client session-id msg]
  (postgres/validate! message msg "append-history")
  (let [client (postgres/ready client)
        result (when-let [id (session-key session-id)]
                 (postgres/exec-one!
                  (:datasource client) ::append-history
                  insert-event-if-session-sql
                  [id
                   (message->event-type msg)
                   (postgres/->json msg "Session message")
                   id]))]
    (if (pos? (postgres/updated-count result))
      (do
        (tel/log! {:level :debug
                   :id    ::history-appended
                   :data  {:sessionId session-id :role (:role msg)}}
                  "Appended message to PostgreSQL session history")
        msg)
      (do
        (warn-unknown-session ::append-history session-id)
        nil))))

(defn append-compaction
  "Record that `session-id`'s log is summarized from here on by `summary`, with
  the last `keep` messages left verbatim.

  Appends one `compaction` event and returns the updated session state map
  (whose `:history` is what the model is sent from now on), or nil when the
  session is unknown. Nothing is rewritten or deleted: the earlier events stay
  in the log, and the compaction event is what [[session-history]] uses to
  ignore them (see `clai.events.compaction`)."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string :string
                  [:int {:min 0}] [:maybe #'session]]}
  [client session-id summary keep]
  (let [client (postgres/ready client)
        keep   (long keep)]
    (if-let [id (session-key session-id)]
      (jdbc/with-transaction [tx (:datasource client)]
        (if-let [row (postgres/exec-one! tx ::load-session
                                         select-session-sql [id])]
          (do
            (insert-compaction! tx id (str summary) keep)
            (tel/log! {:level :info
                       :id    ::history-compacted
                       :data  {:sessionId session-id :keep keep}}
                      "Recorded a session compaction")
            (row->session row (history-from tx id)))
          (do
            (warn-unknown-session ::append-compaction session-id)
            nil)))
      (do
        (warn-unknown-session ::append-compaction session-id)
        nil))))

(defn replace-history
  "Replace `session-id`'s event log with `history`, returning the updated
  session state map, or nil when the session is unknown.

  Everything happens in one transaction, so a reader never sees the session
  half-emptied. Compaction does not use this -- it appends a compaction event
  instead (see [[append-compaction]]) -- so only callers that really mean to
  discard the log should use this."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:vector #'message] [:maybe #'session]]}
  [client session-id history]
  (let [client  (postgres/ready client)
        history (vec history)]
    (run! #(postgres/validate! message % "replace-history") history)
    (if-let [id (session-key session-id)]
      (jdbc/with-transaction [tx (:datasource client)]
        (if-let [row (postgres/exec-one! tx ::load-session
                                         select-session-sql [id])]
          (do
            (replace-history! tx id history)
            (tel/log! {:level :debug
                       :id    ::history-replaced
                       :data  {:sessionId session-id
                               :messages  (count history)}}
                      "Replaced PostgreSQL session history")
            (row->session row history))
          (do
            (warn-unknown-session ::replace-history session-id)
            nil)))
      (do
        (warn-unknown-session ::replace-history session-id)
        nil))))

(defn clear-history
  "Delete every event in `session-id` and return the updated state map, or nil
  when the session is unknown."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe #'session]]}
  [client session-id]
  (let [client (postgres/ready client)]
    (if-let [id (session-key session-id)]
      (jdbc/with-transaction [tx (:datasource client)]
        (if-let [row (postgres/exec-one! tx ::load-session
                                        select-session-sql [id])]
          (do
            (postgres/exec! tx ::clear-history
                            "DELETE FROM agent_session_event
                            WHERE agent_session_id = ?"
                            [id])
            (row->session row []))
          (do
            (warn-unknown-session ::clear-history session-id)
            nil)))
      (do
        (warn-unknown-session ::clear-history session-id)
        nil))))

;; ---------------------------------------------------------------------------
;; Session namespace schemas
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
    (save-session postgres (assoc session :cwd (str cwd)))
    session))

(defn- summary-view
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
        session    (create-session postgres
                                   {:cwd      cwd
                                    :title    title
                                    :configId (:configId config)})
        sys-prompt (or (:system-prompt config) sys-prompt)]
    (run! #(append-history postgres (:sessionId session) %)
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
      (when-let [session (load-session postgres sessionId)]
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
    (session-cwd (:postgres agent) (str sessionId))))

(defn list-sessions!
  "List recorded sessions, optionally filtered to `opts`'s exact `:cwd`.
  Returns `{:sessions [summary ...]}`."
  {:malli/schema [:-> :map [:map [:cwd {:optional true} [:maybe :string]]] :map]}
  [agent {:keys [cwd]}]
  (let [postgres  (:postgres agent)
        summaries (cond->> (list-session-summaries postgres)
                    (some? cwd) (filter #(= cwd (:cwd %))))]
    (tel/log! {:level :debug
               :id    ::session-list
               :data  {:count (count summaries)}}
              "Listed sessions")
    {:sessions (mapv summary-view summaries)}))

(defn delete-session!
  "Delete the session named by `opts`'s `:sessionId`."
  {:malli/schema [:-> :map [:map [:sessionId :string]] :map]}
  [agent {:keys [sessionId]}]
  (delete-session (:postgres agent) sessionId)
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
  (when-let [renamed (rename-session (:postgres agent)
                                     sessionId title)]
    (tel/log! {:level :info
               :id    ::session-renamed
               :data  {:sessionId sessionId :title (:title renamed)}}
              "Renamed session")
    (summary-view renamed)))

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
