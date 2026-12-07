(ns clai.daemon.http.routing
  "The API's routing table: matching a Ring request to a handler.

  The table is a vector of `{:method :regex :params :handler}` maps, matched in
  order. Literal paths and deeper templates come first so that a template
  capturing a path segment cannot swallow them. The conventional resources
  share one builder, [[crud-routes]], and their per-resource differences live
  in the specs below it."
  (:require [clai.agent.configs :as configs]
            [clai.daemon.http.authentication :as authentication]
            [clai.daemon.http.handlers :as handlers]
            [clai.daemon.http.request :as request]
            [clai.daemon.http.resources :as resources]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.state :as state]
            [clai.daemon.http.static :as static]
            [clai.daemon.http.websocket :as websocket]
            [clai.postgres.plugins :as plugins]
            [clai.lib.git :as git]
            [clai.shell.modules.notes :as notes]
            [clojure.string :as str]
            [ring.util.codec :as codec]
            [ring.websocket :as ws])
  (:import [java.util.regex Pattern]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def CrudSpec
  "How [[crud-routes]] reaches one stored resource.

  `:id` names the path parameter (for example `:noteId`); every function
  receives the agent first and already-decoded string ids. `:label` is the
  human name used in 404 messages, and `:list` may filter on the query
  parameters."
  [:map
   [:path :string]
   [:id keyword?]
   [:label :string]
   [:list fn?]
   [:load fn?]
   [:create fn?]
   [:update fn?]
   [:delete fn?]])

;; ---------------------------------------------------------------------------
;; Building the CRUD routes
;; ---------------------------------------------------------------------------

(defn- crud-routes
  "Build the five conventional REST routes -- list, create, read, update,
  delete -- for one stored resource described by `spec`.

  This is where the resources' shared shape lives: their paths differ only by
  base and id parameter, and their 404 messages only by `:label`."
  {:malli/schema [:-> #'CrudSpec [:vector :map]]}
  [{:keys [path id label list load create update delete]}]
  (let [item-path (str path "/:" (name id))
        missing   (fn [resource-id]
                    (response/not-found (str "No " label " " resource-id)))]
    [{:method   :get
      :template path
      :handler  (fn [{:keys [agent query]}]
                  (response/json-response 200 (list agent query)))}

     {:method   :post
      :template path
      :handler  (fn [{:keys [agent request]}]
                  (request/with-json-body request
                    #(response/json-response 201 (create agent %))))}

     {:method   :get
      :template item-path
      :handler  (fn [{:keys [agent params]}]
                  (let [resource-id (get params id)]
                    (if-let [resource (load agent resource-id)]
                      (response/json-response 200 resource)
                      (missing resource-id))))}

     {:method   :put
      :template item-path
      :handler  (fn [{:keys [agent params request]}]
                  (let [resource-id (get params id)]
                    (request/with-json-body request
                      #(if-let [resource (update agent resource-id %)]
                         (response/json-response 200 resource)
                         (missing resource-id)))))}

     {:method   :delete
      :template item-path
      :handler  (fn [{:keys [agent params]}]
                  (let [resource-id (get params id)]
                    (if (delete agent resource-id)
                      (response/json-response 200 {:deleted resource-id})
                      (missing resource-id))))}]))

;; ---------------------------------------------------------------------------
;; Matching
;; ---------------------------------------------------------------------------

(defn- compile-route
  "Turn `route`'s `:template` into a `:regex` plus the keyword `:params` it
  captures.

  A template is a path like `/api/notes/:noteId`, where a `:name` segment
  captures exactly one (percent-encoded) path segment."
  {:malli/schema [:-> :map :map]}
  [route]
  (let [segments  (remove str/blank? (str/split (:template route) #"/"))
        capture?  (fn [segment] (str/starts-with? segment ":"))
        regex     (str "^"
                       (str/join "" (map (fn [segment]
                                           (str "/"
                                                (if (capture? segment)
                                                  "([^/]+)"
                                                  (Pattern/quote segment))))
                                         segments))
                       "$")]
    (assoc route
           :regex  (re-pattern regex)
           :params (into [] (comp (filter capture?)
                                  (map #(keyword (subs % 1))))
                         segments))))

(defn- find-route
  "The first route in `routes` that matches `request`, as `[route params]`,
  with the path captures percent-decoded. Nil when nothing matches."
  {:malli/schema [:-> [:vector :map] :map
                  [:maybe [:tuple :map [:map-of :keyword :string]]]]}
  [routes request]
  (let [method (:request-method request)
        path   (request/request-path request)]
    (some (fn [{:keys [regex params] :as route}]
            (when-let [captures (and (= method (:method route))
                                     (re-matches regex path))]
              [route (zipmap params (map codec/url-decode (rest captures)))]))
          routes)))

;; ---------------------------------------------------------------------------
;; Resource specs
;; ---------------------------------------------------------------------------

(def ^:private agent-config-spec
  "How the API stores agent configurations."
  {:path   "/api/agent-configs"
   :id     :configId
   :label  "agent configuration"
   :list   (fn [agent _query] {:configs (resources/list-agent-configs agent)})
   :load   (fn [agent config-id]
             (configs/load-agent-config! agent {:configId config-id}))
   :create (fn [agent config]
             (configs/create-agent-config! agent config))
   :update (fn [agent config-id config]
             (configs/update-agent-config! agent (assoc config :configId config-id)))
   :delete (fn [agent config-id]
             (configs/delete-agent-config! agent {:configId config-id}))})

(def ^:private plugin-spec
  "How the API installs plugins. Every write reloads the daemon's plugin
  registry, so a stored change takes effect immediately."
  {:path   "/api/plugins"
   :id     :pluginId
   :label  "plugin"
   :list   (fn [agent _query] (plugins/list-plugins! agent {}))
   :load   (fn [agent plugin-id]
             (plugins/load-plugin! agent {:pluginId plugin-id}))
   :create (fn [agent plugin] (plugins/create-plugin! agent plugin))
   :update (fn [agent plugin-id plugin]
             (plugins/update-plugin! agent (assoc plugin :pluginId plugin-id)))
   :delete (fn [agent plugin-id]
             (plugins/delete-plugin! agent {:pluginId plugin-id}))})

(def ^:private git-repo-spec
  "How the API stores git repositories."
  {:path   "/api/git-repos"
   :id     :repoId
   :label  "git repository"
   :list   (fn [agent _query] (git/list-git-repos! agent {}))
   :load   (fn [agent repo-id] (git/load-git-repo! agent {:repoId repo-id}))
   :create (fn [agent repo] (git/create-git-repo! agent repo))
   :update (fn [agent repo-id repo]
             (git/update-git-repo! agent (assoc repo :repoId repo-id)))
   :delete (fn [agent repo-id] (git/delete-git-repo! agent {:repoId repo-id}))})

(def ^:private git-worktree-spec
  "How the API stores git worktrees. The listing filters on `?repoId=`."
  {:path   "/api/git-worktrees"
   :id     :worktreeId
   :label  "git worktree"
   :list   (fn [agent query]
             (git/list-git-worktrees! agent {:repoId (get query "repoId")}))
   :load   (fn [agent worktree-id]
             (git/load-git-worktree! agent {:worktreeId worktree-id}))
   :create (fn [agent worktree] (git/create-git-worktree! agent worktree))
   :update (fn [agent worktree-id worktree]
             (git/update-git-worktree! agent
                                        (assoc worktree :worktreeId worktree-id)))
   :delete (fn [agent worktree-id]
             (git/delete-git-worktree! agent {:worktreeId worktree-id}))})

(def ^:private note-spec
  "How the API stores notes. The search route lives in [[special-routes]]
  instead, because it must be matched before `/api/notes/:noteId`."
  {:path   "/api/notes"
   :id     :noteId
   :label  "note"
   :list   (fn [agent _query] (notes/list-notes! agent {}))
   :load   (fn [agent note-id] (notes/load-note! agent {:noteId note-id}))
   :create (fn [agent note] (notes/create-note! agent note))
   :update (fn [agent note-id note]
             (notes/update-note! agent (assoc note :noteId note-id)))
   :delete (fn [agent note-id] (notes/delete-note! agent {:noteId note-id}))})

;; ---------------------------------------------------------------------------
;; The routing table
;; ---------------------------------------------------------------------------

(def ^:private special-routes
  "The API routes that do not fit the CRUD shape [[crud-routes]] builds.

  They are listed before the generated resource routes, because the templates
  that capture a path segment would otherwise swallow a literal path
  (`/api/notes/search`) or a deeper route (`/api/sessions/:sessionId/files`)."
  [{:method :post :template "/api/auth/login"
    :handler authentication/login-handler}
   {:method :get :template "/api/auth/me"
    :handler authentication/session-handler}
   {:method :post :template "/api/auth/logout"
    :handler authentication/logout-handler}
   {:method :get :template "/api/health" :handler handlers/health-handler}
   {:method :get :template "/api/sessions" :handler handlers/sessions-handler}
   {:method :post :template "/api/sessions"
    :handler handlers/create-session-handler}
   {:method :get :template "/api/sessions/:sessionId/completions"
    :handler handlers/session-completions-handler}
   {:method :get :template "/api/sessions/:sessionId/files"
    :handler handlers/session-files-handler}
   {:method :get :template "/api/sessions/:sessionId/file"
    :handler handlers/session-file-handler}
   {:method :get :template "/api/sessions/:sessionId"
    :handler handlers/load-session-handler}
   {:method :delete :template "/api/sessions/:sessionId"
    :handler handlers/delete-session-handler}
   {:method :get :template "/api/notes/search"
    :handler handlers/note-search-handler}
   {:method :get :template "/api/stats/overview"
    :handler handlers/stats-overview-handler}
   {:method :get :template "/api/stats/tools"
    :handler handlers/stats-tools-handler}
   {:method :get :template "/api/stats/sessions"
    :handler handlers/stats-sessions-handler}
   {:method :get :template "/api/namespaces"
    :handler handlers/namespaces-handler}
   {:method :get :template "/api/namespaces/:namespace/vars"
    :handler handlers/namespace-vars-handler}
   {:method :get :template "/api/namespaces/:namespace/var"
    :handler handlers/namespace-var-handler}])

(def ^:private api-routes
  "The JSON API's routing table, first match wins. Literal paths and deeper
  templates come first so a capture template cannot swallow them."
  (into (mapv compile-route special-routes)
        (comp (mapcat crud-routes) (map compile-route))
        [agent-config-spec
         plugin-spec
         git-repo-spec
         git-worktree-spec
         note-spec]))

;; ---------------------------------------------------------------------------
;; Dispatching
;; ---------------------------------------------------------------------------

(defn- websocket-response
  "Upgrade `request` to a WebSocket listener, refusing browser origins outside
  loopback."
  {:malli/schema [:-> #'state/State :map :map]}
  [state request]
  (if (request/loopback-origin? request)
    {::ws/listener (websocket/make-listener state)}
    (response/json-response 403 {:error "WebSocket origin is not allowed"})))

(defn- fallback-response
  "Answer a path no route claimed: a JSON 404 under `/api/`, otherwise the
  static React build (or its 404)."
  {:malli/schema [:-> #'state/State :map :map]}
  [state request]
  (let [uri (request/request-path request)]
    (if (str/starts-with? uri "/api/")
      (response/json-response 404 {:error (str "No route for "
                                               (:request-method request) " "
                                               uri)})
      (static/static-response (:root state) uri))))

(defn- dispatch
  "Run the API route that matches `request`, or fall back to the static UI (or
  the JSON 404) when no route claims the path."
  {:malli/schema [:-> #'state/State :map :map]}
  [state request]
  (let [[route params] (find-route api-routes request)]
    (if route
      ((:handler route) {:state   state
                         :request request
                         :agent   (:agent state)
                         :params  params
                         :query   (request/query-params request)})
      (fallback-response state request))))

(defn route
  "Dispatch one Ring request to the WebSocket, the API routing table, or the
  static UI.

  The API and the WebSocket are closed by default: without a live session
  every request there answers 401, apart from the login form's own endpoints
  (`clai.daemon.http.authentication/public-routes`). The React build, login
  page included, is served to anyone, and never touches the database."
  {:malli/schema [:-> #'state/State :map :map]}
  [state request]
  (let [uri (request/request-path request)]
    (if-not (authentication/api-path? uri)
      (fallback-response state request)
      (let [public? (authentication/public-route? (:request-method request) uri)
            user    (when-not public? (authentication/request-user state request))]
        (cond
          (and (not public?) (nil? user))
          (authentication/unauthorized)

          (and (= uri "/ws") (ws/upgrade-request? request))
          (websocket-response state request)

          (= uri "/ws")
          (response/json-response 400 {:error "Expected a WebSocket upgrade"})

          :else
          (dispatch state request))))))
