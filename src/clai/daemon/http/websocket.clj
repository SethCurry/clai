(ns clai.daemon.http.websocket
  "The browser-facing WebSocket: connection lifecycle and message handling.

  The socket carries the same operations as the JSON API, but pushes their
  results instead of answering a request: session and plugin lists, prompt
  runs whose agent updates stream as they happen, and nREPL evaluations for the
  REPL tab. `clai.daemon.http.routing` upgrades `/ws` to the listener
  [[make-listener]] builds."
  (:require [cheshire.core :as json]
            [clai.agent.configs :as configs]
            [clai.agent.core :as agent]
            [clai.daemon.http.resources :as resources]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.state :as state]
            [clai.daemon.nrepl :as nrepl-bridge]
            [clai.session.operations :as session]
            [clai.session.events :as events]
            [clai.util :as util]
            [ring.websocket :as ws]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def Connection
  "Per-WebSocket connection state. Tests can supply a fake `:send` function
  instead of a real socket."
  [:map
   [:send fn?]
   [:nrepl [:fn #(instance? clojure.lang.Atom %)]]
   [:prompt-running [:fn #(instance? clojure.lang.Atom %)]]
   [:socket {:optional true} :any]])

;; ---------------------------------------------------------------------------
;; Sending messages
;; ---------------------------------------------------------------------------

(defn send!
  "Send `message` to the WebSocket connection `conn` as JSON.

  Sending on a closed socket is a no-op: prompts may outlive the tab that
  started them, and that should not fail the agent loop."
  {:malli/schema [:-> #'Connection :map :nil]}
  [conn message]
  (try
    ((:send conn) message)
    (catch Throwable e
      (tel/log! {:level :debug
                 :id    ::websocket-send-failed
                 :data  {:error (util/error-message e)}}
                "Could not send WebSocket message")))
  nil)

(defn- send-error!
  "Send an error response, echoing `request-id` when the request carried one."
  [conn request-id message]
  (send! conn (cond-> {:type "error" :message (str message)}
                (some? request-id) (assoc :requestId request-id))))

(defn- send-update!
  "Send one agent event update for `session-id`."
  [conn session-id update]
  (send! conn {:type      "update"
               :sessionId (str session-id)
               :update    update}))

(defn- send-session-renamed!
  "Send `session`'s summary so the browser can retitle the open conversation
  and its sidebar entry.

  `request-id` is echoed when the rename answers a `rename_session` request;
  a title the agent generated on its own has no request to answer, so it is
  sent without one."
  {:malli/schema [:-> #'Connection [:maybe :string] :map :nil]}
  [conn request-id session]
  (send! conn (cond-> {:type      "session_renamed"
                       :sessionId (:sessionId session)
                       :session   session}
                (some? request-id) (assoc :requestId request-id))))

;; ---------------------------------------------------------------------------
;; Prompts and evaluations
;; ---------------------------------------------------------------------------

(defn- ensure-nrepl!
  "Return `conn`'s nREPL connection, opening one on first use.

  Throws an `ex-info` when the daemon was started without an nREPL port."
  [state conn]
  (or @(:nrepl conn)
      (if-let [port (:nrepl-port state)]
        (let [connection (nrepl-bridge/connect! {:port port})]
          (reset! (:nrepl conn) connection)
          connection)
        (throw (ex-info "This daemon has no nREPL server configured"
                        {:clai/no-nrepl true})))))

(defn- claim-prompt!
  "Atomically reserve `session-id` in the global `prompts` set.

  Returns true when this caller acquired the session, false when another
  WebSocket is already prompting the same session."
  {:malli/schema [:-> [:fn #(instance? clojure.lang.Atom %)] :string :boolean]}
  [prompts session-id]
  (let [claimed? (volatile! false)]
    (swap! prompts
           (fn [running]
             (if (contains? running session-id)
               (do (vreset! claimed? false) running)
               (do (vreset! claimed? true) (conj running session-id)))))
    @claimed?))

(defn- run-prompt!
  "Start a prompt on `session-id` in a background future.

  The user prompt and every agent update are streamed to the socket, and an
  untitled session's generated title arrives as a `session_renamed` message
  ([[send-session-renamed!]]), so the browser retitles the session while its
  first prompt runs. Only one prompt may run per WebSocket, and only one
  prompt may run per session across all WebSockets, so reconnects and multiple
  tabs cannot interleave history."
  [state conn request-id session-id prompt]
  (let [session-id (str session-id)
        prompts    (:prompts state)]
    (cond
      (not (compare-and-set! (:prompt-running conn) false true))
      (send-error! conn request-id
                   "A prompt is already running for this connection")

      (not (claim-prompt! prompts session-id))
      (do
        (reset! (:prompt-running conn) false)
        (send-error! conn request-id
                     "A prompt is already running for this session"))

      :else
      (do
        (send-update! conn session-id (events/text-event "user_prompt" prompt))
        (future
          (try
            (let [result (agent/run-prompt! (:agent state)
                                            {:sessionId session-id
                                             :prompt    prompt
                                             :on-update #(send-update! conn
                                                                       session-id
                                                                       %)
                                             :on-title  #(send-session-renamed!
                                                          conn nil %)})]
              (send! conn {:type      "prompt_done"
                           :requestId request-id
                           :sessionId session-id
                           :result    result}))
            (catch Throwable e
              (tel/error! {:id   ::prompt-failed
                           :data {:sessionId session-id}}
                          e)
              (send-error! conn request-id
                           (str "Prompt failed: " (util/error-message e))))
            (finally
              (swap! prompts disj session-id)
              (reset! (:prompt-running conn) false))))))))

(defn- handle-eval!
  "Evaluate `code` through nREPL and stream each response to `conn`."
  [state conn request-id code ns]
  (let [connection (ensure-nrepl! state conn)]
    (doseq [response (nrepl-bridge/eval! connection code ns)]
      (send! conn {:type      "eval"
                   :requestId request-id
                   :response  response}))
    (send! conn {:type "eval_done" :requestId request-id})))

;; ---------------------------------------------------------------------------
;; Message dispatch
;; ---------------------------------------------------------------------------

(defn handle-message!
  "Handle one JSON WebSocket message from the browser.

  Client messages are:

      {\"type\": \"list_sessions\"}
      {\"type\": \"new_session\", \"cwd\": \"/path\", \"configId\": \"3\"}
      {\"type\": \"load_session\", \"sessionId\": \"12\"}
      {\"type\": \"rename_session\", \"sessionId\": \"12\", \"title\": \"Fix the build\"}
      {\"type\": \"delete_session\", \"sessionId\": \"12\"}
      {\"type\": \"list_agent_configs\"}
      {\"type\": \"load_agent_config\", \"configId\": \"3\"}
      {\"type\": \"load_agent_config\", \"name\": \"fast\"}
      {\"type\": \"list_plugins\"}
      {\"type\": \"list_tools\"}
      {\"type\": \"prompt\", \"sessionId\": \"12\", \"prompt\": \"...\"}
      {\"type\": \"eval\", \"code\": \"(+ 1 1)\", \"ns\": \"user\"}

  Every response echoes the request's optional `requestId`. Prompt updates
  arrive separately as `update` messages so a chat view can render them as
  they happen."
  {:malli/schema [:-> #'state/State #'Connection :any :nil]}
  [state conn raw]
  (try
    (let [{:keys [type requestId cwd sessionId configId name title prompt code ns]
           :as _message}
          (if (string? raw)
            (json/parse-string raw true)
            (throw (ex-info "WebSocket messages must be text" {})))]
      (case (str type)
        "list_sessions"
        (send! conn {:type      "sessions"
                     :requestId requestId
                     :sessions  (resources/list-sessions (:agent state))})

        "list_agent_configs"
        (send! conn {:type      "agent_configs"
                     :requestId requestId
                     :configs   (resources/list-agent-configs (:agent state))})

        "list_plugins"
        (send! conn {:type      "plugins"
                     :requestId requestId
                     :plugins   (resources/list-plugins (:agent state))})

        "list_tools"
        (send! conn {:type      "tools"
                     :requestId requestId
                     :tools     (resources/list-tools (:agent state))})

        "load_agent_config"
        (if-let [config (configs/load-agent-config! (:agent state)
                                                  {:configId configId
                                                   :name     name})]
          (send! conn {:type      "agent_config"
                       :requestId requestId
                       :config    config})
          (send-error! conn requestId "No matching agent configuration"))

        "new_session"
        (let [{:keys [sessionId]} (session/new-session! (:agent state)
                                                      {:cwd      (some-> cwd str)
                                                       :configId (some-> configId str)})]
          (send! conn {:type      "session"
                       :requestId requestId
                       :session   (resources/session-payload (:agent state)
                                                             sessionId)}))

        "load_session"
        (if-let [session (resources/session-payload (:agent state) sessionId)]
          (send! conn {:type      "session"
                       :requestId requestId
                       :session   session})
          (send-error! conn requestId (str "No session " sessionId)))

        "delete_session"
        (do
          (session/delete-session! (:agent state) {:sessionId (str sessionId)})
          (send! conn {:type      "deleted"
                       :requestId requestId
                       :sessionId (str sessionId)}))

        "rename_session"
        (if (and (string? sessionId) (or (nil? title) (string? title)))
          (if-let [session (session/rename-session! (:agent state)
                                                  {:sessionId (str sessionId)
                                                   :title     title})]
            (send-session-renamed! conn requestId session)
            (send-error! conn requestId (str "No session " sessionId)))
          (send-error! conn requestId
                       "rename_session requires sessionId and an optional title"))

        "prompt"
        (if (and (string? sessionId) (string? prompt))
          (run-prompt! state conn requestId sessionId prompt)
          (send-error! conn requestId "prompt requires sessionId and prompt"))

        "eval"
        (if (string? code)
          (handle-eval! state conn requestId code ns)
          (send-error! conn requestId "eval requires code"))

        (send-error! conn requestId (str "Unknown message type: " type))))
    (catch Throwable e
      (tel/error! {:id ::websocket-message-failed} e)
      (send-error! conn nil (util/error-message e))))
  nil)

;; ---------------------------------------------------------------------------
;; WebSocket listener
;; ---------------------------------------------------------------------------

(defn make-listener
  "Create the Ring WebSocket listener for one browser connection."
  {:malli/schema [:-> #'state/State :map]}
  [state]
  (let [conn (atom nil)]
    {:on-open
     (fn [socket]
       (let [connection {:socket         socket
                         :send           (fn [message]
                                           (when (ws/open? socket)
                                             (ws/send socket (response/->json message))))
                         :nrepl          (atom nil)
                         :prompt-running (atom false)}]
         (reset! conn connection)
         (swap! (:connections state) conj socket)
         (send! connection {:type       "hello"
                            :nreplPort  (:nrepl-port state)
                            :provider   (:provider (:agent state))
                            :model      (:model (:agent state))})))

     :on-message
     (fn [_socket raw]
       (when-let [connection @conn]
         (handle-message! state connection raw)))

     :on-error
     (fn [_socket throwable]
       (tel/error! {:id ::websocket-error} throwable))

     :on-close
     (fn [socket _code _reason]
       (when-let [connection @conn]
         (nrepl-bridge/close! @(:nrepl connection))
         (swap! (:connections state) disj socket)
         (reset! conn nil)))}))
