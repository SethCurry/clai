(ns clai.daemon.http.resources
  "Views over the agent's sessions, configurations, plugins, tools, and the
  files inside a session's working directory.

  The handlers in `clai.daemon.http.handlers` and the socket messages in
  `clai.daemon.http.websocket` both answer with these shapes, so the browser
  sees the same session summary and file listing whichever transport asked."
  (:require [clai.agent.configs :as configs]
            [clai.agent.core :as agent]
            [clai.providers.ollama.prompt :as ollama-prompt]
            [clai.daemon.files :as files]
            [clai.daemon.http.request :as request]
            [clai.postgres.plugins :as plugins]
            [clai.session.namespace :as session-ns]
            [clai.session.operations :as session]))

;; ---------------------------------------------------------------------------
;; Session helpers
;; ---------------------------------------------------------------------------

(defn- session-summary
  "The public shape of a session: identifiers, title, cwd, and selected
  config, without history."
  [session]
  (select-keys session [:sessionId :title :cwd :configId :createdAt]))

(defn session-payload
  "Load `session-id` and return the summary plus the event updates a chat view
  should replay. Returns nil when the session does not exist.

  The session's REPL namespace (`sessions.<id>`) is created or refreshed as a
  side effect, so the web REPL can evaluate in the namespace attached to the
  session."
  {:malli/schema [:-> :map [:or :string :int] [:maybe :map]]}
  [agent session-id]
  (when-let [loaded (session/load-session! agent {:sessionId (str session-id)})]
    (session-ns/build! {:session {:sessionId (str (:sessionId loaded))
                              :cwd       (:cwd loaded)}})
    (assoc (session-summary loaded)
           :updates (ollama-prompt/history->updates (:history loaded)))))

(defn list-sessions
  "List sessions for the UI."
  {:malli/schema [:-> :map [:sequential :map]]}
  [agent]
  (:sessions (session/list-sessions! agent {})))

(defn list-agent-configs
  "List the stored agent configurations for the UI."
  {:malli/schema [:-> :map [:sequential :map]]}
  [agent]
  (:configs (configs/list-agent-configs! agent {})))

(defn list-plugins
  "List the installed plugins for the UI's plugin picker."
  {:malli/schema [:-> :map [:sequential :map]]}
  [agent]
  (:plugins (plugins/list-plugins! agent {})))

(defn list-tools
  "List the tools a session can enable, for the UI's tool picker."
  {:malli/schema [:-> :map [:sequential :map]]}
  [agent]
  (:tools (agent/list-tools! agent {})))

;; ---------------------------------------------------------------------------
;; Session filesystem helpers
;; ---------------------------------------------------------------------------

(defn completions
  "Resolve `request`'s `path` and `limit` query parameters into the path
  completion entries the composer offers, relative to `cwd`."
  {:malli/schema [:-> :string :map :map]}
  [cwd request]
  (let [{:strs [path limit]} (request/query-params request)]
    (files/list-entries {:root  cwd
                         :path  path
                         :limit (request/parse-limit limit)})))

(defn directory-listing
  "Resolve `request`'s `path` and `limit` query parameters into the directory
  listing the file explorer shows.

  Unlike [[completions]] this always lists dotfiles: an explorer that hid
  `.github` or `.clai` would be lying about the tree."
  {:malli/schema [:-> :string :map :map]}
  [cwd request]
  (let [{:strs [path limit]} (request/query-params request)]
    (files/list-entries {:root            cwd
                         :path            path
                         :limit           (request/parse-limit limit)
                         :include-hidden? true})))

(defn file-preview
  "Read the file named by `request`'s `path` query parameter, relative to
  `cwd`. Returns nil when `cwd` holds no readable file at that path."
  {:malli/schema [:-> :string :map [:maybe :map]]}
  [cwd request]
  (files/read-file {:root cwd :path (get (request/query-params request) "path")}))
