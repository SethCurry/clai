(ns clai.daemon.http.handlers
  "The JSON API's route handlers, one function per endpoint.

  Each handler receives a `clai.daemon.http.state/RouteContext` and answers a
  Ring response; `clai.daemon.http.routing` decides which one runs. The
  resources' conventional list/create/read/update/delete handlers are built by
  `crud-routes` in that namespace instead, from the specs it holds."
  (:require [clai.agent.notes :as notes]
            [clai.agent.sessions :as sessions]
            [clai.agent.stats :as stats]
            [clai.daemon.http.request :as request]
            [clai.daemon.http.resources :as resources]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.state :as state]
            [clai.daemon.namespaces :as namespaces]
            [clai.util :as util]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Daemon health
;; ---------------------------------------------------------------------------

(defn health-handler
  "Report the daemon's liveness, model, connection count, and database status."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [state agent]}]
  (let [base {:nreplPort   (:nrepl-port state)
              :provider    (:provider agent)
              :model       (:model agent)
              :connections (count @(:connections state))}]
    (try
      (response/json-response
       200 (assoc base
                  :ok true
                  :sessions (count (resources/list-sessions agent))))
      (catch Throwable e
        (response/json-response 503 (assoc base
                                           :ok false
                                           :database "error"
                                           :error (util/error-message e)))))))

;; ---------------------------------------------------------------------------
;; Sessions
;; ---------------------------------------------------------------------------

(defn sessions-handler
  "List every session, as summaries, for the UI's session picker."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent]}]
  (response/json-response 200 {:sessions (resources/list-sessions agent)}))

(defn create-session-handler
  "Create a session from the request body's `cwd` and `configId` and return its
  chat view payload."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent request]}]
  (request/with-json-body request
    (fn [{:keys [cwd configId]}]
      (let [{:keys [sessionId]} (sessions/new-session! agent
                                                    {:cwd      (some-> cwd str)
                                                     :configId (some-> configId str)})]
        (response/json-response 201 (resources/session-payload agent sessionId))))))

(defn load-session-handler
  "Return one session's summary plus the updates a chat view should replay."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent params]}]
  (let [session-id (:sessionId params)]
    (if-let [session (resources/session-payload agent session-id)]
      (response/json-response 200 session)
      (response/not-found (str "No session " session-id)))))

(defn delete-session-handler
  "Delete the session named by the route."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent params]}]
  (let [session-id (:sessionId params)]
    (sessions/delete-session! agent {:sessionId session-id})
    (response/json-response 200 {:deleted session-id})))

(defn- with-session-cwd
  "Call `f` with the working directory of the session named by the route's
  `:sessionId`, or answer 404 when the session is unknown."
  {:malli/schema [:-> #'state/RouteContext
                  [:=> [:cat :string] #'response/Response]
                  #'response/Response]}
  [{:keys [agent params]} f]
  (let [session-id (:sessionId params)]
    (if-let [cwd (sessions/session-cwd! agent {:sessionId session-id})]
      (f cwd)
      (response/not-found (str "No session " session-id)))))

(defn session-completions-handler
  "List the path completions offered for a session's working directory."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [ctx]
  (with-session-cwd ctx
    (fn [cwd]
      (response/json-response 200 (resources/completions cwd (:request ctx))))))

(defn session-files-handler
  "List one directory inside a session's working directory, dotfiles included."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [ctx]
  (with-session-cwd ctx
    (fn [cwd]
      (response/json-response 200
                              (resources/directory-listing cwd (:request ctx))))))

(defn session-file-handler
  "Preview one file inside a session's working directory."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [ctx]
  (with-session-cwd ctx
    (fn [cwd]
      (if-let [file (resources/file-preview cwd (:request ctx))]
        (response/json-response 200 file)
        (response/not-found "No such file")))))

;; ---------------------------------------------------------------------------
;; Notes
;; ---------------------------------------------------------------------------

(defn note-search-handler
  "Search notes by BM25 relevance using the `q` and `limit` query parameters."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent query]}]
  (let [q     (get query "q")
        limit (request/parse-limit (get query "limit"))]
    (if (str/blank? (str q))
      (response/json-response 400 {:error "A search query is required"})
      (response/json-response 200 (notes/search-notes! agent {:q q :limit limit})))))

;; ---------------------------------------------------------------------------
;; Namespace introspection
;; ---------------------------------------------------------------------------

(defn namespaces-handler
  "List every namespace loaded in this JVM, for the namespace explorer."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [_ctx]
  (response/json-response 200 (namespaces/list-namespaces)))

(defn namespace-vars-handler
  "List the public Vars of the namespace named by the route."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [params]}]
  (response/json-response 200
                          (namespaces/namespace-vars (:namespace params))))

(defn namespace-var-handler
  "Return one Var's detail, named by the route's namespace and the `name`
  query parameter."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [params query]}]
  (let [namespace-name (:namespace params)
        var-name       (get query "name")]
    (if (str/blank? (str var-name))
      (response/json-response 400 {:error "A var name is required"})
      (if-let [detail (namespaces/var-detail namespace-name var-name)]
        (response/json-response 200 detail)
        (response/not-found (str "No var " namespace-name "/" var-name))))))

;; ---------------------------------------------------------------------------
;; Usage statistics
;; ---------------------------------------------------------------------------

(defn stats-overview-handler
  "Report the daemon's totals and averages across every session and tool."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent]}]
  (response/json-response 200
                          (:overview (stats/usage-stats! agent {}))))

(defn stats-tools-handler
  "Report per-tool usage: call counts, sessions reached, and character
  averages."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent]}]
  (response/json-response 200
                          (select-keys (stats/usage-stats! agent {}) [:tools])))

(defn stats-sessions-handler
  "Report per-session activity: prompts, replies, tool calls, and the
  characters each produced."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [agent]}]
  (response/json-response 200
                          (select-keys (stats/usage-stats! agent {}) [:sessions])))
