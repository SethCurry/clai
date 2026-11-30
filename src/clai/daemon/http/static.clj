(ns clai.daemon.http.static
  "Serving the built React application from the daemon.

  The browser loads the build before it can log in, so these files are the one
  part of the daemon that is not behind the API's session check."
  (:require [clai.daemon.http.response :as response]
            [clojure.string :as str]
            [ring.util.mime-type :as mime]
            [ring.util.response :as ring-response])
  (:import [java.io File]))

(def ^:private static-index
  "The file served for `/` and for client-side routes."
  "index.html")

(defn- file-response
  "Serve a file below `root`, adding a cache-friendly content type.

  `ring.util.response/file-response` already rejects paths that escape the
  root."
  {:malli/schema [:-> [:fn #(instance? File %)] :string [:maybe :map]]}
  [root path]
  (when-let [resp (ring-response/file-response path {:root (.getPath ^File root)})]
    (if (ring-response/get-header resp "content-type")
      resp
      (ring-response/content-type resp
                                  (or (mime/ext-mime-type path)
                                      "application/octet-stream")))))

(defn static-response
  "Serve the React build, falling back to `index.html` for client-side routes."
  {:malli/schema [:-> [:fn #(instance? File %)] :string #'response/Response]}
  [root uri]
  (let [path (if (= uri "/") static-index (subs uri 1))]
    (or (file-response root path)
        (when-not (or (str/includes? (last (str/split path #"/")) ".")
                      (str/starts-with? uri "/api")
                      (str/starts-with? uri "/assets/"))
          (file-response root static-index))
        (response/json-response 404 {:error "Not found"}))))
