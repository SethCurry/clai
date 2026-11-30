(ns clai.daemon.http.state
  "The schemas describing what the HTTP daemon threads through every request.

  `clai.daemon.http/start-server!` builds a [[State]] once and hands it to the
  Ring handler; every WebSocket connection closes over that same map.
  [[RouteContext]] is what one route handler receives, built by
  `clai.daemon.http.routing/dispatch` from the state and the request."
  (:require [clai.daemon.postgres.users :as users])
  (:import [java.io File]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def StartOptions
  "Options accepted by `clai.daemon.http/start-server!`."
  [:map
   [:host {:optional true} :string]
   [:port {:optional true} [:int {:min 0 :max 65535}]]
   [:root {:optional true} [:or :string [:fn #(instance? File %)]]]
   [:nrepl-port {:optional true} [:maybe [:int {:min 1 :max 65535}]]]
   [:agent {:optional true} [:maybe :map]]])

(def State
  "Shared server state passed to the Ring handler.

  `:auth` holds the authentication operations (`clai.daemon.postgres.users`),
  bound to the daemon's database client."
  [:map
   [:agent :map]
   [:auth #'users/AuthService]
   [:root [:fn #(instance? File %)]]
   [:nrepl-port [:maybe [:int {:min 1 :max 65535}]]]
   [:connections [:fn #(instance? clojure.lang.Atom %)]]
   [:prompts [:fn #(instance? clojure.lang.Atom %)]]])

(def RouteContext
  "What one route handler receives: the daemon [[State]], the Ring `request`,
  the `agent` it operates on, the path `params` captured by the route template,
  and the decoded `query` parameters.

  Handlers do not receive the authenticated user: every account has the same
  reach, so only the guard in `clai.daemon.http.routing/route` needs to know
  which one signed in."
  [:map
   [:state #'State]
   [:request :map]
   [:agent :map]
   [:params [:map-of :keyword :string]]
   [:query [:map-of :string :string]]])
