(ns clai.daemon.http.response
  "Encoding values as JSON and building the Ring responses the API returns."
  (:require [cheshire.core :as json])
  (:import [java.time Instant]
           [java.util Date]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def Response
  "A Ring response, as returned by every route handler."
  [:map
   [:status :int]
   [:headers [:maybe :map]]
   [:body :any]])

;; ---------------------------------------------------------------------------
;; JSON helpers
;; ---------------------------------------------------------------------------

(defn- json-safe
  "Recursively make `value` safe for `cheshire.core/generate-string`.

  Agent tool events carry `java.time.Instant` values and nREPL responses can
  contain sets, neither of which Cheshire encodes by default."
  [value]
  (cond
    (nil? value)                    nil
    (or (string? value)
        (number? value)
        (boolean? value))           value
    (instance? Instant value)       (str value)
    (instance? Date value)          (str (.toInstant ^Date value))
    (keyword? value)                (name value)
    (symbol? value)                 (str value)
    (map? value)                    (into {}
                                          (map (fn [[k v]]
                                                 [(if (keyword? k) (name k) (str k))
                                                  (json-safe v)]))
                                          value)
    (coll? value)                   (mapv json-safe value)
    :else                           (str value)))

(defn ->json
  "Encode `value` as a JSON string."
  {:malli/schema [:-> :any :string]}
  [value]
  (json/generate-string (json-safe value)))

;; ---------------------------------------------------------------------------
;; Response construction
;; ---------------------------------------------------------------------------

(defn json-response
  "Build a Ring response carrying `body` as JSON."
  {:malli/schema [:function
                  [:=> [:cat :int :any] #'Response]
                  [:=> [:cat :int :any :map] #'Response]]}
  ([status body] (json-response status body {}))
  ([status body headers]
   {:status  status
    :headers (merge {"content-type" "application/json; charset=utf-8"
                     "cache-control" "no-store"}
                    headers)
    :body    (->json body)}))

(defn not-found
  "A JSON 404 response carrying `message` as its `:error`."
  {:malli/schema [:-> :string #'Response]}
  [message]
  (json-response 404 {:error message}))
