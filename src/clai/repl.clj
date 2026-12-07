(ns clai.repl
  "A REPL-friendly, in-process client for the `clai` agent.

  [[current-agent]] is a delay producing a plain agent map built by
  `clai.agent.core/make-agent`, so loading this namespace does not create an
  agent by itself.
  The helpers here call its session and prompt operations directly; nothing
  goes through stdio or a wire protocol, so the agent can be driven from a
  REPL while stdout stays available for the conversation itself.

  Prompt updates arrive as event-shaped maps from `clai.session.events` and are
  rendered as they happen, so model text and tool activity are visible while
  the prompt runs.

  Typical use:

      (new!)                             ; start and select a session
      (prompt! \"summarize AGENTS.md\")    ; stream a reply
      (history!)                         ; print the conversation so far
      (resume! \"<session-id>\")           ; replay a previous conversation
      (disconnect!)                      ; drop the in-process agent reference

  Every session gets its own namespace, `sessions.<session-id>`, built by
  `clai.session.namespace/build!` (see that namespace). [[new!]] and
  [[resume!]] create or reuse it and move the REPL into it with `in-ns`, so the
  prompt and the agent's `eval_clojure` calls evaluate in the same namespace.
  It also gets its own `current-session` and `*cwd*` Vars, so returning to it
  keeps the helpers pointed at its session and its shell commands pointed at
  its working directory.

  [[current-session]] and [[current-agent]] are vars rather than atoms so a
  REPL can rebind or redefine them: `(with-redefs [current-agent my-agent]
  (new!))` drives a different agent."
  (:require [clai.agent.core :as agent]
            [clai.providers.ollama.prompt :as ollama-prompt]
            [clai.session.events :as events]
            [clai.postgres.plugins :as plugins]
            [clai.session.namespace :as session-ns]
            [clai.session.operations :as session]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; REPL state
;; ---------------------------------------------------------------------------

(def current-session
  "The session the helpers act on: a map carrying at least `:sessionId` (a bare
  id string is accepted too), or nil before [[new!]]/[[resume!]].

  [[new!]] and [[resume!]] keep this global selection up to date, but each
  session's namespace also gets a local `current-session`, which
  [[current-session-id]] prefers when the helpers are called there."
  nil)

(def current-agent
  "A delay producing the in-process agent [[connect!]] uses. It is forced
  when the connection is established, so redefining or rebinding it takes
  effect on the next connection and loading this namespace does not create an
  agent (or a database client) by itself."
  (delay (agent/make-agent)))

(defonce ^:private runtime
  ;; The live in-process agent, or nil: `{:agent <agent map>}`.
  (atom nil))

(defn connected?
  "True when an in-process agent connection is live."
  []
  (some? @runtime))

(defn current-session-id
  "The id of the session selected in the calling namespace, or nil.

  A session's namespace has its own `current-session`, so its helpers keep
  acting on that session even after another session is selected elsewhere.
  Namespaces that do not map `current-session` (application code calling the
  helpers directly, for example) fall back to the global [[current-session]]."
  []
  (let [v (ns-resolve *ns* 'current-session)]
    (session-ns/session-id (if (var? v) @v current-session))))

;; ---------------------------------------------------------------------------
;; Rendering event updates
;; ---------------------------------------------------------------------------

(def ^:private event-labels
  "Text-bearing event kinds and the label each is printed under."
  {"user_prompt"        "you"
   "agent_message"      "clai"
   "agent_thought"      "thinking"
   "session_compaction" "compacted"})

(defn- close-stream!
  "Terminate the currently open streamed text event, if any."
  [stream]
  (when (:open @stream)
    (println)
    (flush))
  (reset! stream {}))

(defn- render-text-event!
  "Print one text-bearing event, opening a new labelled line when the event
  kind changes."
  [stream kind update]
  (when (not= (:open @stream) kind)
    (close-stream! stream)
    (print (str (get event-labels kind kind) "> "))
    (swap! stream assoc :open kind))
  (print (events/content->text (:content update)))
  (flush))

(def ^:private terminal-tool-statuses
  "Tool call statuses that mean the call will not report any more output."
  #{"completed" "failed"})

(defn- render-tool-call!
  "Print a tool call's announcement and, once it reaches a terminal status,
  its id, status, and full output."
  [{:keys [id title name status output]}]
  (when (and (some? title) (not (contains? terminal-tool-statuses status)))
    (println (str "  [tool] " (or title name "tool"))))
  (when (contains? terminal-tool-statuses status)
    (println (str "  [tool] " id " " status))
    (doseq [line (remove str/blank? (str/split-lines (str output)))]
      (println (str "     " line)))))

(defn- render-event!
  "Render one event update on `*out*`."
  [stream update]
  (let [kind (:type update)]
    (cond
      (contains? event-labels kind)
      (render-text-event! stream kind update)

      (= "tool_call" kind)
      (do (close-stream! stream) (render-tool-call! update))

      :else
      (do (close-stream! stream)
          (println (str "  [" (or kind "event") "] " (pr-str update)))))))

(defn- render-title!
  "Announce an automatically generated session title on `*out*`, closing the
  open streamed line first so the note stands on its own."
  {:malli/schema [:-> [:fn #(instance? clojure.lang.Atom %)] [:maybe :string]
                  :nil]}
  [stream title]
  (close-stream! stream)
  (println (str "  [title] " title))
  (flush))

(defn- render-history!
  "Render the persisted `history` as event updates."
  [history]
  (let [stream (atom {})]
    (try
      (doseq [update (ollama-prompt/history->updates history)]
        (render-event! stream update))
      (finally
        (close-stream! stream)))))

;; ---------------------------------------------------------------------------
;; Connection
;; ---------------------------------------------------------------------------

(defn connect!
  "Connect to [[current-agent]] and return it. Idempotent while connected.

  The optional `agent` argument is an agent map to use instead of
  [[current-agent]]; it is used only when a new connection is created. When
  the agent carries a PostgreSQL client, the enabled plugins stored there are
  loaded before the connection is published."
  ([] (connect! (force (deref #'current-agent))))
  ([agent]
   (or (:agent @runtime)
       (do
         (when-let [postgres (:postgres agent)]
           (plugins/load-configured! postgres))
         (reset! runtime {:agent agent})
         agent))))

(defn disconnect!
  "Drop the in-process agent connection. Safe to call when already
  disconnected; returns true when it closed a connection."
  []
  (when @runtime
    (reset! runtime nil)
    true))

;; ---------------------------------------------------------------------------
;; Shell
;; ---------------------------------------------------------------------------

(defn $
  "Run `command` with `sh -c`, printing its stdout and stderr.

  Output is printed after the command finishes: stdout goes to `*out*` and
  stderr to `*err*`. Returns the `clojure.java.shell/sh` result map
  (`{:out ... :err ... :exit ...}`); a non-zero exit status is not an error."
  [command]
  (let [{:keys [out err] :as result} (shell/sh "sh" "-c" (str command))]
    (print out)
    (flush)
    (binding [*out* *err*]
      (print err)
      (flush))
    result))

;; ---------------------------------------------------------------------------
;; Session selection
;; ---------------------------------------------------------------------------

(defn- select-session!
  "Make `session` current and move the REPL into the namespace built for it.

  `clai.session.namespace/build!` creates or updates `sessions.<id>`;
  `*ns*` is then switched there with `in-ns`, so the prompt and subsequent
  evaluations run in the session's namespace -- the same namespace the agent's
  `eval_clojure` evaluates in."
  [session]
  (alter-var-root #'current-session (constantly session))
  (let [ns (session-ns/build! {:session session})]
    (in-ns (ns-name ns))
    session))

;; ---------------------------------------------------------------------------
;; REPL helpers
;; ---------------------------------------------------------------------------

(defn- latest-session
  "The most recently created session reported by the agent, or nil."
  [agent]
  (let [{:keys [sessions]} (session/list-sessions! agent {})]
    (last (sort-by #(str (:createdAt %)) sessions))))

(def NewSessionOpts
  "Malli schema for the options map accepted by [[new!]]."
  [:map
   [:cwd {:optional true} [:maybe :string]]])

(defn new!
  "Start a new agent session, make it the [[current-session]], and move the
  REPL into the session's namespace, `sessions.<id>`.

  `opts` is a map with optional `:cwd` (defaults to the JVM's working
  directory); a bare string is read as the working directory. Returns the new
  session map."
  {:malli/schema [:function
                  [:=> [:cat] session-ns/Session]
                  [:=> [:cat [:maybe [:or NewSessionOpts :string]]]
                   session-ns/Session]]}
  ([] (new! nil))
  ([opts]
   (let [opts    (if (string? opts) {:cwd opts} opts)
         agent   (connect!)
         cwd     (or (:cwd opts) (str (System/getProperty "user.dir")))
         session (assoc (session/new-session! agent {:cwd cwd}) :cwd cwd)]
     (select-session! session))))

(def ResumeOpts
  "Malli schema for the argument accepted by [[resume!]]."
  [:map
   [:sessionId {:optional true} [:maybe :string]]
   [:cwd {:optional true} [:maybe :string]]])

(defn resume!
  "Resume an existing session, replaying its history to the display, make it
  the [[current-session]], and move the REPL into the session's namespace,
  `sessions.<id>`.

  With no argument this resumes the session selected in the calling namespace
  when one is selected, and otherwise the most recently created session the
  agent lists. An argument may be a session id or a map with `:sessionId` and
  optionally `:cwd`. An unknown id degrades to a new session. Returns the
  resumed session map."
  {:malli/schema [:function
                  [:=> [:cat] session-ns/Session]
                  [:=> [:cat [:maybe [:or ResumeOpts :string]]]
                   session-ns/Session]]}
  ([] (resume! nil))
  ([arg]
   (let [agent   (connect!)
         opts    (cond
                   (nil? arg)  {}
                   (map? arg)  arg
                   :else       {:sessionId (str arg)})
         chosen  (or (:sessionId opts) (current-session-id))
         summary (when-not chosen (latest-session agent))
         id      (or chosen (:sessionId summary))]
     (if-let [session (when id
                        (session/load-session!
                         agent
                         (cond-> {:sessionId (str id)}
                           (some? (:cwd opts)) (assoc :cwd (str (:cwd opts))))))]
       (do
         (render-history! (:history session))
         (select-session! session))
       (let [cwd (or (:cwd opts)
                     (:cwd summary)
                     (str (System/getProperty "user.dir")))]
         (select-session!
          (assoc (session/new-session! agent {:cwd cwd}) :cwd cwd)))))))

(defn history!
  "Print the history of the current session.

  With no argument this reads [[current-session]]. An argument may be a
  session id or a map with `:sessionId` and optionally `:cwd` to read another
  session's history. Returns the loaded session map, or nil when it does not
  exist."
  ([] (history! nil))
  ([arg]
   (let [agent (connect!)
         opts  (cond
                 (nil? arg)  {}
                 (map? arg)  arg
                 :else       {:sessionId (str arg)})
         id    (or (:sessionId opts) (current-session-id))]
     (when (nil? id)
       (throw (ex-info "No current session; call (new!) or (resume! ...) first."
                       {:clai/no-session true})))
     (when-let [session (session/load-session!
                         agent
                         (cond-> {:sessionId (str id)}
                           (some? (:cwd opts)) (assoc :cwd (str (:cwd opts)))))]
       (render-history! (:history session))
       session))))

(defn prompt!
  "Send `content` to the current session and stream the agent's reply.

  An untitled session is named from its first prompt; the generated title is
  printed as a `[title]` line (see `clai.session.titles`). A session whose
  history outgrows the agent's token budget is compacted first, and its summary
  is printed as a `compacted>` line (see `clai.session.compaction`).

  `content` is a string or event content blocks. `opts` may carry an explicit
  `:sessionId`. Returns the prompt result (`{:stopReason \"end_turn\"}`)."
  ([content] (prompt! content nil))
  ([content opts]
   (let [agent  (connect!)
         id     (or (:sessionId opts) (current-session-id))]
     (when (nil? id)
       (throw (ex-info "No current session; call (new!) or (resume! ...) first."
                       {:clai/no-session true})))
     (let [stream (atom {})]
       (try
         (agent/run-prompt! agent
                            {:sessionId (str id)
                             :prompt    content
                             :on-update #(render-event! stream %)
                             :on-title  #(render-title! stream (:title %))})
         (finally
           (close-stream! stream)))))))
