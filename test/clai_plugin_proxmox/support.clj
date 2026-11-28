(ns clai-plugin-proxmox.support
  "Test helpers for the Proxmox plugin: a fake `ssh` binary.

  The plugin runs the Proxmox CLI through `ssh`, so a shell script on disk is
  enough to exercise the whole pipeline -- quoting, argument order, JSON
  parsing, and failure handling -- without a network."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *ssh-log*
  "Path of the file the fake `ssh` writes its arguments to."
  nil)

(defn- delete-tree!
  "Recursively delete `file` and whatever it contains."
  [^File file]
  (when (and file (.exists file))
    (when (.isDirectory file)
      (doseq [child (.listFiles file)]
        (delete-tree! child)))
    (.delete file)))

(defn- fake-ssh-script
  "A shell script that records its arguments in `log` and prints `out` and
  `err` before exiting with `exit`."
  [log out err exit]
  (str "#!/bin/sh\n"
       "printf '%s\\n' \"$@\" > '" log "'\n"
       "cat <<'CLAI_SSH_OUT'\n" (or out "") "\nCLAI_SSH_OUT\n"
       "cat >&2 <<'CLAI_SSH_ERR'\n" (or err "") "\nCLAI_SSH_ERR\n"
       "exit " (int exit) "\n"))

(defn with-fake-ssh
  "Run `f` with a fake `ssh` binary and call it with the server map that uses
  it.

  `opts` may set `:out` (the stdout the fake prints), `:err` (its stderr), and
  `:exit` (its exit code, 0 by default). Each invocation appends nothing to
  [[*ssh-log*]], which it overwrites, so the calls in `f` should read it
  between them, or be a single call."
  [{:keys [out err exit] :or {exit 0}} f]
  (let [dir (.toFile (Files/createTempDirectory
                      "clai-proxmox-test"
                      (make-array FileAttribute 0)))]
    (try
      (let [log    (str (io/file dir "ssh.log"))
            script (io/file dir "ssh")]
        (spit script (fake-ssh-script log out err exit))
        (.setExecutable script true)
        (binding [*ssh-log* log]
          (f {:host "pve.example.com" :user "root"
              :ssh  (.getAbsolutePath script)})))
      (finally
        (delete-tree! dir)))))

(defn logged-args
  "The arguments the fake `ssh` recorded, in order."
  []
  (->> (slurp *ssh-log*)
       str/split-lines
       (remove str/blank?)
       vec))
