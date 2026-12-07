(ns user
  "REPL helpers for driving the clai agent in-process.

  Telemere normally sends `clai`'s signals to stderr. From this REPL they go
  to a file instead, so log output doesn't interleave with the conversation."
  (:require [clai.util]
            [taoensso.telemere :as tel]))

(def log-file
  "Where this REPL appends Telemere signals."
  "target/logs/clai.log")

(defn log-to-file!
  "Replace Telemere's stderr handler with one that appends signals to `path`.
  Returns the path."
  ([] (log-to-file! log-file))
  ([path]
   (tel/remove-handler! :clai/console)
   (tel/add-handler! :clai/file
                     (tel/handler:file {:path path})
                     {:async nil})
   path))

;; Switch handlers before loading `clai.repl`: loading it creates the default
;; agent, which emits a configuration signal.
(log-to-file!)

(require '[clai.repl :refer :all])
(require '[clai.shell.modules.browser :as browser])
(require '[clai.shell.modules.cli :as cli])
(require '[clai.shell.modules.docker :as docker])
(require '[clai.shell.modules.git :as git])
(require '[clai.shell.modules.task :as task])
(require '[clai.shell.modules.help :refer [help!]])
(require '[clojure.pprint :refer [pprint]])
