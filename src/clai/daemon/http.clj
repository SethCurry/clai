(ns clai.daemon.http
  "HTTP and WebSocket daemon for the `clai` web UI.

  The browser cannot speak nREPL's bencode transport, so this namespace
  serves two things from the same JVM as the agent:

    * a JSON HTTP API for sessions, agent configurations, plugins, the
      registered git repositories and worktrees, notes, session-scoped
      filesystem reads, usage statistics about the sessions and their tool
      calls, and introspection of this JVM's Clojure namespaces
      (`/api/sessions`, `/api/agent-configs`, `/api/plugins`,
      `/api/git-repos`, `/api/git-worktrees`, `/api/notes`,
      `/api/notes/search`, `/api/sessions/<id>/completions`,
      `/api/sessions/<id>/files`, `/api/sessions/<id>/file`,
      `/api/namespaces`, `/api/namespaces/<ns>/vars`,
      `/api/namespaces/<ns>/var`, `/api/stats/overview`, `/api/stats/tools`,
      `/api/stats/sessions`, `/api/health`),
      and
    * a WebSocket at `/ws` that streams agent updates and forwards Clojure
      evaluations to the running nREPL server.

  It also serves the built React application from `web/dist` (configurable via
  [[start-server!]]'s `:root` option), so `clai web` can host both the API and
  the UI from one port. During development the Vite dev server proxies `/api`
  and `/ws` to this daemon.

  Everything but the login form's own three calls is authenticated.
  `POST /api/auth/login` checks a username and password against the `app_user`
  table (`clai.daemon.postgres.users`) and answers with an `HttpOnly` session
  cookie (`clai.daemon.http.cookies`); `GET /api/auth/me` reports whether the
  request carries a live session, and `POST /api/auth/logout` revokes it. Every
  other `/api/` route, and the `/ws` upgrade, answers 401
  `{\"error\": \"Authentication required\"}` without one. The React build itself
  is served unauthenticated, since the login page lives in it.

  Agent operations run in-process through `clai.agent.core`; the nREPL
  connection is used only for the REPL tab. A prompt runs in a background
  future and its event updates are pushed to the socket as they happen.

  This namespace holds the lifecycle only; the parts live alongside it:

    * `clai.daemon.http.state` -- `State`, `StartOptions`, `RouteContext`
    * `clai.daemon.http.response` -- JSON encoding and response construction
    * `clai.daemon.http.request` -- decoding a Ring request
    * `clai.daemon.http.authentication` -- the session guard and its routes
    * `clai.daemon.http.resources` -- session and filesystem views
    * `clai.daemon.http.handlers` -- the JSON API's route handlers
    * `clai.daemon.http.routing` -- the routing table and dispatch
    * `clai.daemon.http.static` -- serving the React build
    * `clai.daemon.http.websocket` -- the `/ws` listener and messages
    * `clai.daemon.http.cookies` -- the session cookie"
  (:require [clai.agent.core :as agent]
            [clai.daemon.http.request :as request]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.routing :as routing]
            [clai.daemon.http.state :as state]
            [clai.daemon.postgres.users :as users]
            [clai.log]
            [clai.plugins :as plugins]
            [clai.util :as util]
            [clojure.java.io :as io]
            [ring.adapter.jetty :as jetty]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; The Ring handler
;; ---------------------------------------------------------------------------

(defn handler
  "Build the Ring handler for `state`.

  The return value is a plain Ring handler; tests can call it with request
  maps without starting Jetty."
  {:malli/schema [:-> #'state/State [:fn fn?]]}
  [state]
  (fn [request]
    (try
      ;; Ring's WebSocket responses are handled by the adapter, not written as
      ;; ordinary HTTP responses, so they are returned unchanged.
      (routing/route state request)
      (catch Throwable e
        (tel/error! {:id   ::request-failed
                     :data {:method (:request-method request)
                            :uri    (request/request-path request)}}
                    e)
        (response/json-response 500 {:error (util/error-message e)})))))

;; ---------------------------------------------------------------------------
;; Server lifecycle
;; ---------------------------------------------------------------------------

(defn- bound-port
  "The port Jetty actually bound to, useful when `:port` was 0."
  [^org.eclipse.jetty.server.Server server]
  (when server
    (let [^org.eclipse.jetty.server.ServerConnector connector
          (first (.getConnectors server))]
      (when connector
        (.getLocalPort connector)))))

(defn start-server!
  "Start the HTTP/WebSocket daemon and return `{:server ... :port ...}`.

  Options:

    :host        interface to bind (default `0.0.0.0`)
    :port        HTTP port (default 8080; 0 lets the OS choose)
    :root        directory containing the React build (default `web/dist`)
    :nrepl-port  port of the nREPL server the REPL tab should use
    :agent       agent map to use instead of `(agent/make-agent)`

  Every request needs a session except the login form itself; see the
  namespace docstring. The accounts live in the agent's database, and
  `schema/schema.sql` seeds `admin`/`admin` for local use.

  The server does not block; pass the returned `:server` to [[stop-server!]]."
  {:malli/schema [:-> [:maybe #'state/StartOptions] :map]}
  [{:keys [host port root nrepl-port agent]
    :or   {host "0.0.0.0" port 8080 root "web/dist"}}]
  (let [agent (or agent (agent/make-agent))
        _     (when-let [postgres (:postgres agent)]
                (plugins/load-configured! postgres))
        state {:agent       agent
               :auth        (users/make-service (:postgres agent))
               :root        (.getCanonicalFile (io/file root))
               :nrepl-port  nrepl-port
               :connections (atom #{})
               :prompts     (atom #{})}
        server (jetty/run-jetty (handler state)
                                {:host              host
                                 :port              port
                                 :join?             false
                                 :ws-idle-timeout   600000
                                 ;; Tool output can be large; the Ring
                                 ;; default would close the socket mid-stream.
                                 :ws-max-text-size  (* 16 1024 1024)
                                 :ws-max-binary-size (* 16 1024 1024)})]
    (tel/log! {:level :info
               :id    ::started
               :data  {:host host
                       :port (bound-port server)
                       :root (str (:root state))
                       :nrepl-port nrepl-port}}
              "Started clai HTTP daemon")
    {:server server
     :host   host
     :port   (bound-port server)
     :state  state}))

(defn stop-server!
  "Stop a server returned by [[start-server!]]."
  {:malli/schema [:-> :map :nil]}
  [{:keys [server]}]
  (when server
    (.stop ^org.eclipse.jetty.server.Server server))
  nil)
