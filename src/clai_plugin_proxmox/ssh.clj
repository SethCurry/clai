(ns clai-plugin-proxmox.ssh
  "Run commands on a remote host over OpenSSH.

  This is the transport the `clai-plugin-proxmox` plugin uses to reach a
  Proxmox VE node: the Proxmox API's own CLI, `pvesh`, exists only on the
  node, so every shim call is one non-interactive `ssh` invocation.

  The core primitive is [[run]]. It starts `ssh` directly (never through a
  shell) and captures stdout and stderr separately, returning the same result
  map as `clai.shell.cli/run` without throwing when the remote command exits
  non-zero:

      (run {:host \"pve.example.com\"} [\"pvesh\" \"get\" \"/version\"])
      ;; => {:command [\"ssh\" \"-o\" \"BatchMode=yes\" ... \"pve.example.com\" \"pvesh\" ...]
      ;;     :exit 0
      ;;     :out \"{...}\"
      ;;     :err \"\"
      ;;     :success? true
      ;;     :timed-out? false}

  [[check!]] turns a failed result into an `ex-info` carrying the command,
  exit code, stdout, and stderr.

  Two details keep this usable from a REPL:

    * ssh concatenates the remote arguments into a command line that the
      remote shell parses again, so [[quote-arg]] quotes each one. A value
      with a space in it therefore arrives as one word.
    * [[command]] sends `BatchMode=yes` and a connect timeout first, and then
      the caller's `:ssh-options`, so a missing key fails in a second instead
      of waiting for a password prompt that a REPL cannot answer. ssh lets a
      later option win, so a server configuration can override either one.

  A server is just connection information, `clai-plugin-proxmox.ssh/Server`:

      {:host     \"root@pve.example.com\"   ; required, may carry the user
       :user     \"root\"                   ; or name the user here
       :port     22
       :identity \"/home/me/.ssh/id_pve\"   ; -i
       :ssh      \"ssh\"                    ; the local binary
       :ssh-options [\"-o\" \"StrictHostKeyChecking=accept-new\"]}"
  (:require [clai.shell.cli :as cli]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Configuration
;; ---------------------------------------------------------------------------

(def default-ssh
  "The `ssh` binary used when a server does not name one."
  "ssh")

(def default-options
  "The ssh flags sent before the caller's `:ssh-options`. They keep a REPL call
  from blocking: a command that needs a passphrase fails instead of waiting for
  a terminal that is not there, and an unreachable host times out. Because ssh
  uses the last value of a repeated option, a server's `:ssh-options` can
  override them."
  ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"])

(def NonBlankString
  "A string with at least one character."
  [:string {:min 1}])

(def Server
  "How to reach a host over SSH: the `[user@]host` to connect to, plus optional
  port, identity file, ssh binary, and extra ssh flags."
  [:map
   [:host NonBlankString]
   [:user {:optional true} [:maybe NonBlankString]]
   [:port {:optional true} [:maybe [:or :int NonBlankString]]]
   [:identity {:optional true} [:maybe NonBlankString]]
   [:ssh {:optional true} [:maybe NonBlankString]]
   [:ssh-options {:optional true} [:maybe [:sequential :string]]]])

;; ---------------------------------------------------------------------------
;; Command construction
;; ---------------------------------------------------------------------------

(def ^:private safe-remote-arg
  "Arguments matching this need no quoting: every character in it is passed
  through the remote shell unchanged."
  #"[A-Za-z0-9_@%+=:,./-]+")

(defn quote-arg
  "Quote `arg` for the remote shell, so ssh's command line reaches the remote
  program as a single word.

  Arguments made only of plain characters are returned unchanged, which keeps
  ordinary commands readable. Everything else is wrapped in single quotes,
  with an embedded single quote written as `'\\''`.

      (quote-arg \"--output-format\") ;=> \"--output-format\"
      (quote-arg \"two words\")       ;=> \"'two words'\"
      (quote-arg \"it's\")            ;=> \"'it'\\''s'\""
  {:malli/schema [:-> :any :string]}
  [arg]
  (let [arg (cli/arg->string arg)]
    (if (re-matches safe-remote-arg arg)
      arg
      (str "'" (str/replace arg "'" "'\\''") "'"))))

(defn target
  "The `[user@]host` argument ssh connects to.

  `:user` is only prepended when it is given and `:host` does not already name
  a user, so `{:host \"root@pve\"}` and `{:host \"pve\" :user \"root\"}` both
  mean the same thing."
  {:malli/schema [:-> #'Server :string]}
  [{:keys [host user]}]
  (let [host (cli/arg->string host)
        user (some-> user cli/arg->string str/trim not-empty)]
    (if (or (nil? user) (str/includes? host "@"))
      host
      (str user "@" host))))

(defn command
  "The local argv that runs `remote-args` on `server` over SSH.

  `remote-args` is a string or a collection of strings, keywords, and symbols;
  each argument is quoted with [[quote-arg]] and follows the `[user@]host`
  argument. `:port` and `:identity` become `-p` and `-i`, [[default-options]]
  come next, and `:ssh-options` are appended so they can override them."
  {:malli/schema [:-> #'Server [:or :string :keyword :symbol [:sequential :any]]
                  [:sequential :string]]}
  [server remote-args]
  (let [{:keys [port identity ssh ssh-options]} server]
    (-> [(or ssh default-ssh)]
        (cond-> (some? port)     (conj "-p" (cli/arg->string port))
                (some? identity) (conj "-i" (cli/arg->string identity)))
        (into default-options)
        (into (cli/normalize-args ssh-options))
        (conj (target server))
        (into (map quote-arg (cli/normalize-args remote-args))))))

;; ---------------------------------------------------------------------------
;; Runner
;; ---------------------------------------------------------------------------

(defn run
  "Run `remote-args` on `server` over SSH and capture the output.

  `opts` may contain:

    :timeout  milliseconds to wait, or nil to wait forever
    :in       stdin contents (a string, byte array, or InputStream)
    :env      extra environment variables for the local ssh process
    :dir      working directory for the local ssh process

  Returns a map with `:command` (the local argv), `:dir`, `:exit`, `:out`,
  `:err`, `:success?`, and `:timed-out?`. A non-zero exit is not an error; use
  [[check!]] for that."
  {:malli/schema [:-> #'Server [:or :string :keyword :symbol [:sequential :any]]
                  [:? [:maybe :map]] :map]}
  ([server remote-args] (run server remote-args {}))
  ([server remote-args opts]
   (let [[program & args] (command server remote-args)]
     (cli/run program (vec args) (or opts {})))))

(defn check!
  "Return `result` when the remote command succeeded, or throw an `ex-info`
  describing the failure. `opts` may contain `:label` (the program name used
  in the message, default `\"ssh\"`) and `:data-prefix` (a namespace for the
  exception data keys), as for `clai.shell.cli/check!`."
  {:malli/schema [:-> :map [:? [:maybe :map]] :map]}
  ([result] (check! result {}))
  ([result opts]
   (cli/check! result (merge {:label "ssh" :data-prefix "ssh"} opts))))
