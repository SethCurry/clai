(ns clai.agent.system-prompt
  "The system prompt a session opens with.

  A session's system prompt is assembled from two sources: the configured
  prompt -- the daemon's `:system-prompt` from `clai.config`, or the
  `:system-prompt` of the agent configuration the session selected -- and
  the project instructions found in an `AGENTS.md` in the session's working
  directory. The assembly runs through the `:system-prompt` plugin hooks
  (`clai.plugins/assemble-system-prompt`), so an active plugin can add to,
  replace, or post-process the result before it is recorded.

  [[system-prompt-for]] builds the prompt for one session; [[system-history]]
  shapes it as the opening history a new session records: one system
  message, or nothing when the session has neither a configured prompt nor
  project instructions."
  (:require [clai.plugins :as plugins]
            [clai.util :as util]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Project instructions
;; ---------------------------------------------------------------------------

(def ^:private agents-md-filename
  "The project-instructions file read from a session's working directory."
  "AGENTS.md")

(defn- read-agents-md
  "Read `<cwd>/AGENTS.md`, returning its contents as a string.

  Returns nil when `cwd` is blank, the file is absent, unreadable, or blank,
  so a missing project-instructions file is simply a no-op. Read failures are
  logged and treated like a missing file rather than failing session setup."
  [cwd]
  (when-not (str/blank? cwd)
    (let [file (io/file (str cwd) agents-md-filename)]
      (try
        (when (and (.isFile file) (.canRead file))
          (let [contents (slurp file :encoding "UTF-8")]
            (when-not (str/blank? contents)
              contents)))
        (catch Throwable e
          (tel/log! {:level :warn
                     :id    ::agents-md-read-failed
                     :data  {:path  (str file)
                             :error (util/error-message e)}}
                    "Failed to read AGENTS.md; continuing without it")
          nil)))))

(defn- default-system-prompt
  "Assemble the default system prompt from a plugin-hook context.

  Project instructions are appended to the configured system prompt (with a
  blank line between them); when no system prompt is configured, they become
  the system prompt. Returns nil when neither is available."
  [{:keys [sys-prompt agents-md]}]
  (when (or (some? sys-prompt) (some? agents-md))
    (str/join "\n\n" (remove nil? [sys-prompt agents-md]))))

;; ---------------------------------------------------------------------------
;; Assembly
;; ---------------------------------------------------------------------------

(defn system-prompt-for
  "Build a session's system prompt from the configured `sys-prompt`, the
  `AGENTS.md` in `cwd`, and the `plugins` active for the session.

  The default assembly is wrapped by the `:system-prompt` plugin hooks, which
  may add to, replace, or post-process the result."
  [sys-prompt cwd plugins]
  (plugins/assemble-system-prompt
   {:sys-prompt sys-prompt
    :cwd        cwd
    :agents-md  (read-agents-md cwd)
    :plugins    plugins}
   default-system-prompt))

(defn system-history
  "The opening history for a session: a system message built from the
  configured `sys-prompt` plus any `AGENTS.md` in `cwd`, or nothing when
  neither is present. `plugins` selects the `:system-prompt` hooks that run."
  [sys-prompt cwd plugins]
  (if-let [prompt (system-prompt-for sys-prompt cwd plugins)]
    [{:role "system" :content prompt}]
    []))
