(ns clai.daemon.http.request
  "Reading a Ring request: its path, query string, JSON body, and origin.

  The route handlers and the WebSocket handler both go through here, so a
  request is decoded the same way whether it arrived over HTTP or over the
  socket's handshake."
  (:require [cheshire.core :as json]
            [clai.daemon.http.response :as response]
            [clai.util :as util]
            [clojure.string :as str]
            [ring.util.codec :as codec]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def QueryParams
  "A request's query string, decoded into a `{\"key\" \"value\"}` map."
  [:map-of :string :string])

;; ---------------------------------------------------------------------------
;; Path and query
;; ---------------------------------------------------------------------------

(defn request-path
  "The path of `request`, without any query string."
  {:malli/schema [:-> :map :string]}
  [request]
  (or (:path-info request) (:uri request) "/"))

(defn query-params
  "Decode `request`'s query string into a `{\"key\" \"value\"}` map."
  {:malli/schema [:-> :map #'QueryParams]}
  [request]
  ;; `form-decode` answers an empty string for an empty query string, so
  ;; normalize that back to the empty map a request without one should carry.
  (let [decoded (codec/form-decode (or (:query-string request) ""))]
    (if (map? decoded) decoded {})))

(defn parse-limit
  "Parse a `limit` query parameter, returning nil when it is absent or not a
  number so `clai.daemon.files/list-entries` falls back to its default."
  {:malli/schema [:-> :any [:maybe :int]]}
  [value]
  (when (string? value)
    (try
      (parse-long (str/trim value))
      (catch Throwable _ nil))))

;; ---------------------------------------------------------------------------
;; JSON bodies
;; ---------------------------------------------------------------------------

(defn- read-json-body
  "Read `request`'s body as a JSON object, returning `{}` for an empty body.
  Throws an `ex-info` when the body is not a JSON object."
  [request]
  (let [text (some-> (:body request) slurp)
        value (if (str/blank? text)
                {}
                (json/parse-string text true))]
    (if (map? value)
      value
      (throw (ex-info "Request body must be a JSON object"
                      {:body value})))))

(defn with-json-body
  "Call `f` with `request`'s decoded JSON body.

  A malformed body, and anything `f` throws while interpreting it, becomes a
  400 response: that is what an invalid payload or a rejected write means to
  the caller."
  {:malli/schema [:-> :map
                  [:=> [:cat :map] #'response/Response]
                  #'response/Response]}
  [request f]
  (try
    (f (read-json-body request))
    (catch Throwable e
      (response/json-response 400 {:error (util/error-message e)}))))

;; ---------------------------------------------------------------------------
;; Origin checks
;; ---------------------------------------------------------------------------

(defn loopback-origin?
  "True when `request` is a browser request from a loopback origin.

  Browsers do not apply the same-origin policy to WebSockets, so the daemon
  must check the Origin header itself. Non-browser clients (which send no
  Origin) are allowed, and the Vite dev server is allowed because it runs on
  loopback."
  {:malli/schema [:-> :map :boolean]}
  [request]
  (if-let [origin (get-in request [:headers "origin"])]
    (try
      (contains? #{"localhost" "127.0.0.1" "::1" "[::1]"}
                 (some-> (.getHost (java.net.URI. origin)) str/lower-case))
      (catch Throwable _ false))
    true))
