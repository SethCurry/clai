(ns clai.daemon.http.authentication
  "Who may call the API: the login form's own routes, the session check that
  guards everything else, and the cookie that carries a session."
  (:require [clai.daemon.http.cookies :as cookies]
            [clai.daemon.http.request :as request]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.state :as state]
            [clai.daemon.postgres.users :as users]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Which paths need a session
;; ---------------------------------------------------------------------------

(def ^:private public-routes
  "The `[method path]` pairs reachable without a session: the login form's own
  calls. Everything else under `/api/`, and the `/ws` upgrade, needs one.

  Logout is here so that a session that has already expired can still clear its
  cookie; revoking a token the caller does not hold does nothing."
  #{[:post "/api/auth/login"]
    [:get "/api/auth/me"]
    [:post "/api/auth/logout"]})

(defn public-route?
  "True when a request for `method` on `uri` may go ahead without a session."
  {:malli/schema [:-> :keyword :string boolean?]}
  [method uri]
  (contains? public-routes [method uri]))

(defn api-path?
  "True when `uri` names the API or the WebSocket, that is, something that
  needs authentication. Everything else is the static React build, which has
  to load before there is any way to log in."
  {:malli/schema [:-> :string boolean?]}
  [uri]
  (or (= uri "/ws") (str/starts-with? uri "/api/")))

;; ---------------------------------------------------------------------------
;; The current user
;; ---------------------------------------------------------------------------

(defn request-user
  "The user `request` is authenticated as, or nil when it carries no live
  session.

  The token is the session cookie a browser sends back, or an
  `Authorization: Bearer <token>` header; both are read by
  `clai.daemon.http.cookies/request-token`. It is checked against the
  `auth_token` table."
  {:malli/schema [:-> #'state/State :map [:maybe #'users/User]]}
  [state request]
  (when-let [token (cookies/request-token request)]
    ((:resolve-token (:auth state)) token)))

(defn unauthorized
  "The 401 that every authenticated route answers without a live session.

  `www-authenticate` names the schemes the daemon accepts, so a non-browser
  client can tell what to send."
  {:malli/schema [:-> #'response/Response]}
  []
  (response/json-response 401 {:error "Authentication required"}
                          {"www-authenticate"
                           "Cookie realm=\"clai\", Bearer realm=\"clai\""}))

;; ---------------------------------------------------------------------------
;; Auth route handlers
;; ---------------------------------------------------------------------------

(defn login-handler
  "Sign in with the request body's `username` and `password`.

  A match answers 200 with the user and an `HttpOnly` session cookie; wrong
  credentials answer 401, which is what the login form reports."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [state request]}]
  (request/with-json-body request
    (fn [{:keys [username password]}]
      (let [username (str username)
            password (str password)
            {:keys [auth]} state]
        (cond
          (or (str/blank? username) (str/blank? password))
          (response/json-response 400
                                  {:error "Both username and password are required"})

          :else
          (if-let [user ((:authenticate auth) username password)]
            (let [{:keys [token]} ((:issue-token auth) (:userId user))]
              (tel/log! {:level :debug
                         :id    ::login-succeeded
                         :data  {:userId (:userId user)
                                 :username (:username user)}}
                        "Signed in to the clai daemon")
              (response/json-response 200 {:authenticated true :user user}
                                      {"set-cookie" (cookies/session-cookie token)}))
            (do
              ;; The username is logged, the password never is, so a stream of
              ;; failures is visible without spilling credentials.
              (tel/log! {:level :warn
                         :id    ::login-failed
                         :data  {:username username}}
                        "Rejected a clai login attempt")
              (response/json-response 401
                                      {:error "Invalid username or password"}))))))))

(defn session-handler
  "Report whether the request carries a live session, and whose it is.

  Answers 200 whether or not it does: the login page asks this as it loads, and
  a 401 there would be an expected-but-noisy error in the browser console."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [state request]}]
  (if-let [user (request-user state request)]
    (response/json-response 200 {:authenticated true :user user})
    (response/json-response 200 {:authenticated false :user nil})))

(defn logout-handler
  "Revoke the request's session token and clear the cookie."
  {:malli/schema [:-> #'state/RouteContext #'response/Response]}
  [{:keys [state request]}]
  (when-let [token (cookies/request-token request)]
    ((:revoke-token (:auth state)) token))
  (response/json-response 200 {:authenticated false :user nil}
                          {"set-cookie" (cookies/cleared-session-cookie)}))
