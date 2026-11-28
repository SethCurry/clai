(ns clai.shell.gopass
  "REPL-friendly helpers for driving the `gopass` CLI.

  The core primitive is [[run]]. It starts `gopass` directly (never through a
  shell), captures stdout and stderr separately, and returns a result map
  without throwing when gopass exits non-zero:

      (run [\"ls\" \"--json\"])
      ;; => {:command [\"gopass\" \"--nofuzzysearch\" \"ls\" \"--json\"]
      ;;     :dir \"/current/dir\"
      ;;     :exit 0
      ;;     :out \"[...]\"
      ;;     :err \"\"
      ;;     :success? true
      ;;     :timed-out? false}

  [[gopass]] is the interactive counterpart: it prints stdout/stderr as gopass
  itself would and returns the same map. [[run!]] and [[gopass!]] throw an
  `ex-info` when gopass fails; the exception's data carries the command, exit
  code, stdout, and stderr.

  The named helpers are silent and return result maps or parsed values:

      (->> (list)
           (filter #(str/starts-with? % \"work/\"))
           (map #(get-in (show %) [:fields \"user\"])))

      (insert \"work/mail\" {:password \"hunter2\"
                            :fields   {\"user\" \"alice\"
                                       \"url\"  \"imap.example.com\"}})

      (password \"work/mail\")   ;=> \"hunter2\"
      (find \"mail\")            ;=> [\"work/mail\"]
      (exists? \"work/mail\")    ;=> true

  A secret is parsed into a [[Secret]] map by [[show]]: `:password` is the
  first line, `:fields` holds the `key: value` lines after it, and `:raw` keeps
  the whole entry. [[render]] turns such a map back into gopass content, so a
  secret can be read, transformed, and written back:

      (insert \"work/mail\" (update (show \"work/mail\") :fields assoc \"otp\" \"...\")
              {:force? true})

  The working directory is virtual and shared with the other CLI helper
  namespaces. It comes from `:dir`, then the calling namespace's own `*cwd*`
  (each session namespace created by `clai.repl` has one), then the
  process-wide `clai.shell.cli/*cwd*`, then the JVM's working directory. It
  matters for `:path` on [[init]] and [[clone]] and for relative files named by
  `:qr`:

      (binding [*cwd* \"/tmp\"]        ; in a session namespace
        (init {:path \"store\" :crypto \"plain\" :storage \"fs\"}))

  Commands are kept non-interactive by default. gopass's fuzzy finder is a
  full-screen TUI, so `--nofuzzysearch` is added unless `:no-fuzzy-search?
  false` is given; `GOPASS_NO_NOTIFY` and `GOPASS_NO_REMINDER` are set so a
  REPL is not interrupted by update notices or store reminders. Pass `:env` to
  add or remove process environment variables for a single call.

  Some gopass commands report a finding with a non-zero exit code rather than a
  failure: `find` exits 10 when nothing matches, `audit` exits 14 when it finds
  issues, `fsck` exits 15, and `doctor` exits 21. [[find]] returns an empty
  vector for its no-match code but throws on other errors; [[audit]], [[fsck]],
  [[doctor]], and [[history]] return the result map so the exit code stays
  inspectable. The destructive helpers use [[run!]] and throw."
  (:refer-clojure :exclude [cat find list run! sync])
  (:require [cheshire.core :as json]
            [clai.shell.cli :as cli]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Configuration
;; ---------------------------------------------------------------------------

(def default-executable
  "The `gopass` binary used when [[*executable*]] is not bound."
  "gopass")

(def ^:dynamic *executable*
  "Command or path used to invoke gopass.

  Defaults to [[default-executable]]. Bind it to use a different binary, a
  wrapper script, or a test double:

      (binding [*executable* \"/usr/local/bin/gopass\"] (version))"
  default-executable)

(def ^:private default-env
  "Environment defaults that keep gopass quiet in a REPL: no update notices and
  no store reminders. Pass `:env` to override either value for a single call."
  {"GOPASS_NO_NOTIFY"   "true"
   "GOPASS_NO_REMINDER" "true"})

(def Secret
  "A parsed gopass secret.

  `:password` is the first line, `:fields` maps every `key: value` line after
  it to its value, `:body` is that remainder as text, `:lines` is the whole
  secret split into lines, and `:raw` is the secret without the trailing
  newline gopass prints."
  [:map
   [:password [:maybe :string]]
   [:fields [:map-of :string :string]]
   [:body :string]
   [:lines [:sequential :string]]
   [:raw :string]])

;; ---------------------------------------------------------------------------
;; Command construction
;; ---------------------------------------------------------------------------

(defn- global-args
  "The global gopass flags selected by `opts`.

  `--nofuzzysearch` is on by default because the fuzzy finder is a full-screen
  TUI that would take over a REPL; pass `:no-fuzzy-search? false` to allow it.
  `:yes?` answers any confirmation with yes, and `:no-sync?` disables gopass's
  automatic store sync for the call."
  {:malli/schema [:-> [:maybe :map] [:sequential :string]]}
  [{:keys [yes? no-fuzzy-search? no-sync?]}]
  (cond-> []
    yes?                            (conj "--yes")
    (not (false? no-fuzzy-search?)) (conj "--nofuzzysearch")
    no-sync?                        (conj "--nosync")))

(defn- command
  "The complete gopass argument vector for `args`: global flags first, then the
  subcommand and its arguments, then the caller's raw `:extra-args`."
  {:malli/schema [:-> [:or :string [:sequential :any]] [:maybe :map]
                  [:sequential :string]]}
  [args opts]
  (into (into (global-args opts) (cli/normalize-args args))
        (cli/normalize-args (:extra-args opts))))

;; ---------------------------------------------------------------------------
;; Runner
;; ---------------------------------------------------------------------------

(defn- run-opts
  "Merge gopass's quiet-by-default environment into `opts`."
  {:malli/schema [:-> [:maybe :map] :map]}
  [opts]
  (update (or opts {}) :env #(merge default-env %)))

(defn run
  "Run gopass with `args` and capture its output.

  `args` is a string or a sequential collection of strings, keywords, and
  symbols; arguments are passed to gopass verbatim, so no shell quoting or
  escaping is involved. `opts` may contain:

    :dir              working directory (defaults to the calling namespace's
                      `*cwd*`, then `user.dir`)
    :timeout          milliseconds to wait, or nil to wait forever
    :in               stdin contents (a string, byte array, or InputStream)
    :env              extra environment variables; a nil value removes one
    :extra-args       additional raw arguments appended after `args`
    :yes?             answer yes to gopass's confirmation prompts
    :no-fuzzy-search? disable the fuzzy finder (default true)
    :no-sync?         disable automatic syncing for this call

  Returns a map with `:command`, `:dir`, `:exit`, `:out`, `:err`, `:success?`,
  and `:timed-out?`. A non-zero exit is not an error; use [[run!]] for that."
  {:malli/schema [:-> [:or :string :keyword :symbol [:sequential :any]]
                  [:? [:maybe :map]] :map]}
  ([args] (run args {}))
  ([args opts]
   (cli/run (or *executable* default-executable)
            (command args opts)
            (assoc (run-opts opts)
                   :label       "gopass"
                   :data-prefix "gopass"))))

(defn check!
  "Return `result` when gopass succeeded, or throw an `ex-info` describing the
  failure. The exception's data contains the command, exit, stdout, and stderr."
  {:malli/schema [:-> :map [:? [:maybe :map]] :map]}
  ([result] (check! result {}))
  ([result opts]
   (cli/check! result (merge {:label "gopass" :data-prefix "gopass"} opts))))

(defn run!
  "Like [[run]], but throw when gopass exits non-zero. Returns the result map."
  {:malli/schema [:-> [:or :string :keyword :symbol [:sequential :any]]
                  [:? [:maybe :map]] :map]}
  ([args] (run! args {}))
  ([args opts] (check! (run args opts))))

(defn gopass
  "Run gopass and print its stdout and stderr, like the `gopass` command
  itself.

  Takes variadic arguments plus an optional options map, in any position:

      (gopass \"show\" \"work/mail\")
      (gopass {:yes? true} \"rm\" \"old/secret\")
      (gopass [\"ls\" \"--json\"])

  Returns [[run]]'s result map. A non-zero exit is not thrown; use [[gopass!]]
  for that."
  {:malli/schema [:=> [:cat [:* :any]] :map]}
  [& args]
  (let [[opts args] (cli/split-args args)]
    (cli/echo-result! "gopass" (run args opts))))

(defn gopass!
  "Like [[gopass]], but throw when gopass exits non-zero after printing its
  output."
  {:malli/schema [:=> [:cat [:* :any]] :map]}
  [& args]
  (let [[opts args] (cli/split-args args)]
    (check! (cli/echo-result! "gopass" (run args opts)))))

(defn out
  "Run gopass and return its trimmed stdout, throwing when it fails."
  {:malli/schema [:-> [:or :string :keyword :symbol [:sequential :any]]
                  [:? [:maybe :map]] :string]}
  ([args] (out args {}))
  ([args opts] (str/trim (:out (run! args opts)))))

;; ---------------------------------------------------------------------------
;; Secret parsing
;; ---------------------------------------------------------------------------

(defn- strip-final-newline
  "Remove at most one trailing newline, and a preceding carriage return, which
  is what gopass adds to a secret when printing it."
  {:malli/schema [:-> :any :string]}
  [text]
  (str/replace (str text) #"\r?\n\z" ""))

(def ^:private field-pattern
  "A `key: value` line of a gopass secret; the key cannot contain a colon."
  #"^([^:]+):[ \t]?(.*)$")

(defn- parse-fields
  "Parse the `key: value` lines of a secret into a map of string keys, keeping
  the first value when a key repeats."
  {:malli/schema [:-> [:sequential :string] [:map-of :string :string]]}
  [lines]
  (reduce (fn [fields line]
            (if-let [[_ k v] (re-matches field-pattern line)]
              (let [k (str/trim k)]
                (if (contains? fields k)
                  fields
                  (assoc fields k v)))
              fields))
          {}
          lines))

(defn parse
  "Parse raw gopass content into a [[Secret]] map.

  The first line becomes `:password`; every later `key: value` line is added
  to `:fields`; `:body` is the text after the password line, `:lines` is the
  content split into lines, and `:raw` is the content with the trailing newline
  removed. Use [[render]] for the inverse."
  {:malli/schema [:-> :string #'Secret]}
  [text]
  (let [text  (strip-final-newline text)
        lines (vec (str/split text #"\r?\n" -1))
        [password & rest-lines] lines]
    {:password password
     :fields   (parse-fields rest-lines)
     :body     (str/join "\n" rest-lines)
     :lines    lines
     :raw      text}))

(defn render
  "Render a secret map as gopass content.

  `:password` is written on the first line. `:body` is then written when
  present; otherwise each `:fields` entry becomes a `key: value` line.
  The result ends with a newline, which is how gopass stores a secret, so a
  map read with [[show]] can be written back with [[insert]]:

      (insert \"work/mail\" (show \"work/mail\"))"
  {:malli/schema [:-> :map :string]}
  [{:keys [password fields body]}]
  (let [tail (cond
               (string? body) (strip-final-newline body)
               (seq fields)   (->> fields
                                   (map (fn [[k v]]
                                          (str (cli/arg->string k) ": "
                                               (cli/arg->string v))))
                                   (str/join "\n"))
               :else          "")]
    (if (str/blank? tail)
      (str (or password "") "\n")
      (str (or password "") "\n" tail "\n"))))

;; ---------------------------------------------------------------------------
;; Listing, searching, and reading
;; ---------------------------------------------------------------------------

(defn- parse-json
  "Parse gopass's JSON output, returning nil for blank text."
  {:malli/schema [:-> :any :any]}
  [text]
  (when-not (str/blank? (str text))
    (json/parse-string (str text) true)))

(defn- parse-string-array
  "Parse a JSON array of strings from gopass, returning [] for blank output and
  coercing a lone string to a one-element vector."
  {:malli/schema [:-> :any [:sequential :string]]}
  [text]
  (let [value (parse-json text)]
    (cond
      (nil? value)        []
      (sequential? value) (mapv str value)
      :else               [(str value)])))

(defn- strip-folder-slash
  "Remove the trailing slash gopass puts on folder names."
  {:malli/schema [:-> :any :string]}
  [folder]
  (str/replace (str folder) #"/+$" ""))

(defn list
  "Return the secret paths in the store as a vector of strings.

  By default the list is flat, as printed by `gopass ls --json`. Pass a
  `prefix` to list only that folder, `:folders? true` to list folders instead
  of secrets, or `:limit` to bound the tree depth. Options are accepted alone
  or as the second argument:

      (list)                  ;=> [\"work/mail\" \"personal/bank\"]
      (list \"work\")          ;=> [\"work/mail\"]
      (list {:folders? true}) ;=> [\"work\" \"personal\"]

  A listing that fails because the store is not initialized throws; a prefix
  that does not exist, which gopass reports with exit code 10, is returned as
  an empty vector. See [[run]] for the non-throwing primitive."
  {:malli/schema [:-> [:? [:maybe [:or :string :map]]]
                  [:? [:maybe :map]]
                  [:sequential :string]]}
  ([] (list {}))
  ([prefix-or-opts]
   (if (map? prefix-or-opts)
     (list nil prefix-or-opts)
     (list prefix-or-opts {})))
  ([prefix opts]
   (let [{:keys [folders? limit]} opts
         args   (cond-> ["ls" "--json"]
                  folders?      (conj "--folders")
                  (some? limit) (conj "--limit" (str limit))
                  (some? prefix) (conj (cli/arg->string prefix)))
         result (run args opts)]
     (cond
       (:success? result)
       (let [paths (parse-string-array (:out result))]
         (if folders?
           (mapv strip-folder-slash paths)
           paths))

       (= 10 (:exit result))
       []

       :else
       (check! result)))))

(defn ls
  "Alias for [[list]], matching the gopass subcommand name."
  {:malli/schema [:-> [:? [:maybe [:or :string :map]]]
                  [:? [:maybe :map]]
                  [:sequential :string]]}
  ([] (list))
  ([prefix-or-opts] (list prefix-or-opts))
  ([prefix opts] (list prefix opts)))

(defn folders
  "Return the store's folder names as a vector of strings, without the trailing
  slash gopass prints."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :string]]}
  ([] (folders {}))
  ([opts] (list nil (assoc opts :folders? true))))

(defn find
  "Return the secret paths matching `pattern` as a vector of strings.

  gopass returns exit code 10 when nothing matches; that is reported as an
  empty vector rather than an exception. Pass `:regex? true` to interpret
  `pattern` as a regular expression."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  [:sequential :string]]}
  ([pattern] (find pattern {}))
  ([pattern opts]
   (let [args (cond-> ["find" "--json"]
                (:regex? opts) (conj "--regex")
                :always        (conj (cli/arg->string pattern)))
         result (run args opts)]
     (cond
       (:success? result)    (parse-string-array (:out result))
       (= 10 (:exit result)) []
       :else                 (check! result)))))

(def ^:private grep-match-pattern
  "One `<secret> matches` line in gopass grep output."
  #"^(.+) matches$")

(def ^:private grep-summary-pattern
  "The `Scanned N secrets. M matches, E errors` trailer of gopass grep."
  #"Scanned (\d+) secrets?\. (\d+) matches?, (\d+) errors?")

(defn- parse-grep
  "Parse gopass grep's output into matches and the scanned/match/error counts."
  {:malli/schema [:-> :any :map]}
  [text]
  (let [lines   (mapv str/trim (str/split-lines (str text)))
        matches (->> lines
                     (keep #(some-> (re-matches grep-match-pattern %) second))
                     vec)
        summary (some #(re-matches grep-summary-pattern %) lines)]
    (cond-> {:matches matches}
      summary (assoc :scanned     (parse-long (nth summary 1))
                     :match-count (parse-long (nth summary 2))
                     :errors      (parse-long (nth summary 3))))))

(defn grep
  "Search decrypted secrets for `needle` and return a map describing the hits.

  The map contains `:matches` (secret paths), `:scanned`, `:match-count`, and
  `:errors` when gopass prints its summary, plus the raw `:raw` output and the
  underlying `:result` map. Pass `:regexp? true` to treat `needle` as an RE2
  regular expression.

      (:matches (grep \"alice\"))   ;=> [\"work/mail\"]"
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([needle] (grep needle {}))
  ([needle opts]
   (let [args (cond-> ["grep"]
                (:regexp? opts) (conj "--regexp")
                :always         (conj (cli/arg->string needle)))
         result (run! args opts)]
     (assoc (parse-grep (:out result))
            :raw    (:out result)
            :result result))))

(defn exists?
  "True when `secret` is present in the store.

  This lists the store instead of decrypting the secret, so it is cheap and
  does not trigger a GPG or age prompt. It returns false when the store cannot
  be listed."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :boolean]}
  ([secret] (exists? secret {}))
  ([secret opts]
   (let [result (run ["ls" "--json"] opts)]
     (and (:success? result)
          (boolean (some #{(cli/arg->string secret)}
                         (parse-string-array (:out result))))))))

(defn- read-args
  "Build the `show` argument vector used to read a raw secret."
  {:malli/schema [:-> [:or :string :keyword :symbol] [:maybe :map]
                  [:sequential :string]]}
  [secret {:keys [revision unsafe? safe?]}]
  (cond-> ["show" "--noparsing"]
    (some? revision) (conj "--revision" (cli/arg->string revision))
    unsafe?          (conj "--unsafe")
    safe?            (conj "--safe")
    :always          (conj (cli/arg->string secret))))

(defn raw
  "Return the raw content of `secret` as a string, without gopass's parsing and
  without the trailing newline.

  Options include `:revision` to read a past revision, `:unsafe?` to reveal
  safe content, and `:safe?` to hide it. A missing or undecryptable secret
  throws; use [[exists?]] to test for one."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :string]}
  ([secret] (raw secret {}))
  ([secret opts]
   (strip-final-newline (:out (run! (read-args secret opts) opts)))))

(defn show
  "Return `secret` parsed into a [[Secret]] map.

  The map holds `:password`, `:fields`, `:body`, `:lines`, and `:raw`, plus the
  secret path as `:secret` and the underlying result map as `:result`. Options
  are the same as [[raw]].

      (:password (show \"work/mail\"))                 ;=> \"hunter2\"
      (get-in (show \"work/mail\") [:fields \"user\"]) ;=> \"alice\""
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  #'Secret]}
  ([secret] (show secret {}))
  ([secret opts]
   (let [result (run! (read-args secret opts) opts)]
     (assoc (parse (:out result))
            :secret (cli/arg->string secret)
            :result result))))

(defn password
  "Return the password (the first line) of `secret`, without the trailing
  newline.

  This asks gopass for `--password` output, so it does not depend on
  [[parse]]. Options are the same as [[raw]]."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :string]}
  ([secret] (password secret {}))
  ([secret opts]
   (let [{:keys [revision unsafe? safe?]} opts
         args (cond-> ["show" "--password"]
                (some? revision) (conj "--revision" (cli/arg->string revision))
                unsafe?          (conj "--unsafe")
                safe?            (conj "--safe")
                :always          (conj (cli/arg->string secret)))]
     (strip-final-newline (:out (run! args opts))))))

(defn cat
  "Return the decoded content of the binary secret `secret` as a string.

  This wraps `gopass cat`, which base64-decodes the stored value. Use [[raw]]
  for a normal text secret."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :string]}
  ([secret] (cat secret {}))
  ([secret opts]
   (strip-final-newline (:out (run! ["cat" (cli/arg->string secret)] opts)))))

(defn otp
  "Return the one-time token stored in `secret` as a string.

  This wraps `gopass otp --password`. Options include `:qr` (write the QR code
  to a file), `:chained?` (chain the token to the password), `:clip?`, and
  `:also-clip?`."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :string]}
  ([secret] (otp secret {}))
  ([secret opts]
   (let [{:keys [qr chained? clip? also-clip?]} opts
         args (cond-> ["otp" "--password"]
                (some? qr) (conj "--qr" (cli/arg->string qr))
                chained?   (conj "--chained")
                clip?      (conj "--clip")
                also-clip? (conj "--alsoclip")
                :always    (conj (cli/arg->string secret)))]
     (str/trim (:out (run! args opts))))))

(defn sum
  "Return the SHA-256 checksum of the decoded binary secret `secret`."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :string]}
  ([secret] (sum secret {}))
  ([secret opts]
   (str/trim (:out (run! ["sum" (cli/arg->string secret)] opts)))))

;; ---------------------------------------------------------------------------
;; Writing secrets
;; ---------------------------------------------------------------------------

(defn insert
  "Create `secret` with `content`, which is a string, a byte array, or a secret
  map such as the one [[show]] returns (rendered with [[render]]).

  The content is fed to gopass on stdin. Options include `:force?` to overwrite
  an existing secret, `:multiline?` to allow a multiline entry, `:append?` to
  append to the existing content, `:echo?` to echo the entry, and
  `:commit-message`. Without `:force?`, gopass refuses to overwrite and exits
  non-zero, which [[run!]] turns into an exception:

      (insert \"work/mail\" \"hunter2\\nuser: alice\\n\")
      (insert \"work/mail\" {:password \"hunter2\"} {:force? true})"
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  :any
                  [:? [:maybe :map]]
                  :map]}
  ([secret content] (insert secret content {}))
  ([secret content opts]
   (let [{:keys [echo? multiline? append? commit-message]} opts
         content (cond
                   (map? content)    (render content)
                   (string? content) content
                   (bytes? content)  content
                   :else             (str content))
         args (cond-> ["insert"]
                (:force? opts) (conj "--force")
                echo?          (conj "--echo")
                multiline?     (conj "--multiline")
                append?        (conj "--append")
                (some? commit-message)
                (conj "--commit-message" (str commit-message))
                :always        (conj (cli/arg->string secret)))]
     (run! args (assoc opts :in content)))))

(defn generate
  "Generate a password for `secret` with gopass's password generator.

  Options include `:length` (default varies by generator), `:key` (replace a
  named key instead of the first line), `:symbols?`, `:strict?`, `:generator`
  (`\"cryptic\"`, `\"memorable\"`, `\"xkcd\"`, or an external one), `:edit?`,
  `:print?`, `:clip?`, `:force?` (overwrite an existing password), and
  `:commit-message`.

  Returns [[run]]'s result map. Read the generated password back with
  [[password]]:

      (generate \"work/new\" {:length 24})
      (password \"work/new\")"
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([secret] (generate secret {}))
  ([secret opts]
   (let [{:keys [length key symbols? generator strict? edit? print? clip?
                 commit-message]} opts
         args (cond-> ["generate"]
                (:force? opts)    (conj "--force")
                clip?             (conj "--clip")
                print?            (conj "--print")
                edit?             (conj "--edit")
                symbols?          (conj "--symbols")
                strict?           (conj "--strict")
                (some? generator) (conj "--generator"
                                        (cli/arg->string generator))
                (some? commit-message)
                (conj "--commit-message" (str commit-message))
                :always           (conj (cli/arg->string secret))
                (some? key)       (conj (cli/arg->string key))
                (some? length)    (conj (str length)))]
     (run! args opts))))

(defn pwgen
  "Generate and return passwords as a vector of strings, without storing them.

  Options include `:length`, `:count`, `:symbols?`, `:no-numerals?`,
  `:no-capitalize?`, `:ambiguous?`, `:one-per-line?`, `:memorable?`,
  `:memorable-capitalize?`, `:xkcd?`, `:sep`, `:lang`, `:capitalize?`, and
  `:numbers?`.

      (pwgen {:length 20 :count 3})"
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :string]]}
  ([] (pwgen {}))
  ([opts]
   (let [{:keys [length count symbols? no-numerals? no-capitalize? ambiguous?
                 one-per-line? memorable? memorable-capitalize? xkcd? sep lang
                 capitalize? numbers?]} opts
         args (cond-> ["pwgen"]
                symbols?              (conj "--symbols")
                no-numerals?          (conj "--no-numerals")
                no-capitalize?        (conj "--no-capitalize")
                ambiguous?            (conj "--ambiguous")
                one-per-line?         (conj "--one-per-line")
                memorable?            (conj "--memorable")
                memorable-capitalize? (conj "--memorable-capitalize")
                xkcd?                 (conj "--xkcd")
                (some? sep)           (conj "--xkcd-sep" (str sep))
                (some? lang)          (conj "--xkcd-lang" (str lang))
                capitalize?           (conj "--xkcd-capitalize")
                numbers?              (conj "--xkcd-numbers")
                (some? length)        (conj (str length))
                (some? count)         (conj (str count)))]
     (->> (:out (run! args opts))
          str/split-lines
          (map str/trim)
          (remove str/blank?)
          vec))))

(defn- rm-args
  "Build the `rm` argument vector for one secret."
  {:malli/schema [:-> [:or :string :keyword :symbol] [:maybe :map]
                  [:sequential :string]]}
  [secret opts]
  (cond-> ["rm"]
    (not (false? (:force? opts))) (conj "--force")
    (:recursive? opts)            (conj "--recursive")
    (some? (:commit-message opts))
    (conj "--commit-message" (str (:commit-message opts)))
    :always                       (conj (cli/arg->string secret))))

(defn rm
  "Remove one `secret` from the store.

  Deletion is forced by default, because gopass otherwise silently declines
  when it cannot prompt; pass `:force? false` to require confirmation. Options
  include `:recursive?` (remove a folder recursively) and `:commit-message`.
  Use [[rm-all]] to remove several secrets.

      (rm \"work/old\")"
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([secret] (rm secret {}))
  ([secret opts] (run! (rm-args secret opts) opts)))

(defn delete
  "Alias for [[rm]], matching one of gopass's subcommand names."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([secret] (rm secret))
  ([secret opts] (rm secret opts)))

(defn rm-all
  "Remove each secret in `secrets` and return a vector of result maps.

  gopass's `rm` accepts a single path per call, so this removes the secrets one
  at a time. It throws on the first removal that fails; use [[rm]] for a single
  secret or the raw [[run]] to keep going after a failure.

      (rm-all [\"work/a\" \"work/b\"])"
  {:malli/schema [:-> [:sequential [:or :string :keyword :symbol]]
                  [:? [:maybe :map]]
                  [:sequential :map]]}
  ([secrets] (rm-all secrets {}))
  ([secrets opts]
   (mapv #(rm % opts) (cli/normalize-args secrets))))

(defn mv
  "Move `from` to `to` in the store. Options include `:force?` (overwrite an
  existing destination) and `:commit-message`."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([from to] (mv from to {}))
  ([from to opts]
   (let [args (cond-> ["mv"]
                (:force? opts) (conj "--force")
                (some? (:commit-message opts))
                (conj "--commit-message" (str (:commit-message opts)))
                :always        (conj (cli/arg->string from)
                                     (cli/arg->string to)))]
     (run! args opts))))

(defn move
  "Alias for [[mv]], matching one of gopass's subcommand names."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([from to] (mv from to))
  ([from to opts] (mv from to opts)))

(defn cp
  "Copy `from` to `to` in the store. Options include `:force?` and
  `:commit-message`."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([from to] (cp from to {}))
  ([from to opts]
   (let [args (cond-> ["cp"]
                (:force? opts) (conj "--force")
                (some? (:commit-message opts))
                (conj "--commit-message" (str (:commit-message opts)))
                :always        (conj (cli/arg->string from)
                                     (cli/arg->string to)))]
     (run! args opts))))

(defn copy
  "Alias for [[cp]], matching one of gopass's subcommand names."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([from to] (cp from to))
  ([from to opts] (cp from to opts)))

(defn edit
  "Open `secret` in `$EDITOR` (or the editor named by `:editor`).

  Options include `:editor`, `:force?` (encrypt even when none of the local
  keys is a recipient), `:create?` (create a missing secret), and
  `:commit-message`. Editing needs a terminal; from a non-interactive REPL use
  [[insert]] instead."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([secret] (edit secret {}))
  ([secret opts]
   (let [{:keys [editor force? create? commit-message]} opts
         args (cond-> ["edit"]
                (some? editor) (conj "--editor" (cli/arg->string editor))
                force?         (conj "--force")
                create?        (conj "--create")
                (some? commit-message)
                (conj "--commit-message" (str commit-message))
                :always        (conj (cli/arg->string secret)))]
     (run! args opts))))

;; ---------------------------------------------------------------------------
;; Store administration
;; ---------------------------------------------------------------------------

(defn init
  "Initialize a password store, optionally for `gpg-id`.

  Options include `:path` (where to create the store), `:store` (its name),
  `:crypto` (`\"gpgcli\"`, `\"age\"`, or `\"plain\"`), and `:storage`
  (`\"gitfs\"`, `\"fs\"`, and others). The gpg-id may be omitted when an
  option map is given first:

      (init \"me@example.com\")
      (init {:path \"/tmp/store\" :crypto \"plain\" :storage \"fs\"})"
  {:malli/schema [:-> [:? [:maybe [:or :string :keyword :symbol :map]]]
                  [:? [:maybe :map]]
                  :map]}
  ([] (init nil {}))
  ([gpg-id-or-opts]
   (if (map? gpg-id-or-opts)
     (init nil gpg-id-or-opts)
     (init gpg-id-or-opts {})))
  ([gpg-id opts]
   (let [{:keys [path store crypto storage]} opts
         args (cond-> ["init"]
                (some? path)    (conj "--path" (cli/arg->string path))
                (some? store)   (conj "--store" (cli/arg->string store))
                (some? crypto)  (conj "--crypto" (cli/arg->string crypto))
                (some? storage) (conj "--storage" (cli/arg->string storage))
                (some? gpg-id)  (conj (cli/arg->string gpg-id)))]
     (run! args opts))))

(defn clone
  "Clone the password-store git repository `repo` into a local store.

  Options include `:path` (where to clone), `:mount-point` (mount the clone as
  a sub-store), `:crypto`, `:storage`, and `:check-keys?`."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([repo] (clone repo {}))
  ([repo opts]
   (let [{:keys [path mount-point crypto storage check-keys?]} opts
         args (cond-> ["clone"]
                (some? path)    (conj "--path" (cli/arg->string path))
                (some? crypto)  (conj "--crypto" (cli/arg->string crypto))
                (some? storage) (conj "--storage" (cli/arg->string storage))
                check-keys?     (conj "--check-keys")
                :always         (conj (cli/arg->string repo))
                (some? mount-point)
                (conj (cli/arg->string mount-point)))]
     (run! args opts))))

(defn sync
  "Synchronize the store with its git remote. Option `:store` names the store
  to sync."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (sync {}))
  ([opts]
   (run! (cond-> ["sync"]
           (some? (:store opts))
           (conj "--store" (cli/arg->string (:store opts))))
         opts)))

(defn git
  "Run a git command inside the password-store repository and echo its output.

  Takes variadic git arguments plus an optional options map in any position.
  Options include `:store`. Arguments are passed after `gopass git`, so they
  may be flags:

      (git \"status\" \"--short\")
      (git {:store \"work\"} \"log\" \"--oneline\" \"-5\")

  Returns [[run]]'s result map."
  {:malli/schema [:=> [:cat [:* :any]] :map]}
  [& args]
  (let [[opts args] (cli/split-args args)
        argv (cond-> ["git"]
               (some? (:store opts))
               (conj "--store" (cli/arg->string (:store opts)))
               :always (into (cli/normalize-args args)))]
    (cli/echo-result! "gopass git" (run argv opts))))

(defn version
  "Return the installed gopass version string."
  {:malli/schema [:-> [:? [:maybe :map]] :string]}
  ([] (version {}))
  ([opts] (out ["version"] opts)))

(def ^:private config-line-pattern
  "One `key = value` line of `gopass config` output."
  #"^([^=]+?)\s*=\s*(.*)$")

(defn config
  "Return gopass's configuration as a map of string keys to string values.

  Option `:store` limits the output to one store's settings:

      (config)
      ;; => {\"core.autosync\" \"true\", \"mounts.path\" \"...\", ...}"
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (config {}))
  ([opts]
   (let [{:keys [store]} opts
         args (cond-> ["config"]
                (some? store) (conj "--store" (cli/arg->string store)))
         text (:out (run! args opts))]
     (into {}
           (keep (fn [line]
                   (when-let [[_ k v] (re-matches config-line-pattern
                                                  (str/trimr line))]
                     [(str/trim k) v])))
           (str/split-lines text)))))

(defn recipients
  "Return the store's recipient key ids as a vector of strings.

  This wraps `gopass recipients --json`."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :string]]}
  ([] (recipients {}))
  ([opts]
   (parse-string-array (:out (run! ["recipients" "--json"] opts)))))

(defn history
  "Return `gopass history` for `secret` as a result map.

  Option `:password?` includes the passwords in the output. Stores without
  revision support (for example an `fs` store) report that in `:err` and a
  non-zero `:exit` instead of throwing."
  {:malli/schema [:-> [:or :string :keyword :symbol]
                  [:? [:maybe :map]]
                  :map]}
  ([secret] (history secret {}))
  ([secret opts]
   (run (cond-> ["history"]
          (:password? opts) (conj "--password")
          :always           (conj (cli/arg->string secret)))
        opts)))

(defn audit
  "Run `gopass audit` and return its result map.

  Auditing exits with code 14 when it finds issues, so the result is returned
  rather than thrown. Options include `:format` (`\"text\"`, `\"csv\"`,
  `\"html\"`, or `\"json\"`), `:output-file`, `:template`, `:full?`, and a
  `filter` for the secrets to scan."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (audit {}))
  ([opts]
   (let [{:keys [format output-file template full? filter]} opts
         args (cond-> ["audit"]
                (some? format)      (conj "--format" (cli/arg->string format))
                (some? output-file) (conj "--output-file"
                                          (cli/arg->string output-file))
                (some? template)    (conj "--template"
                                          (cli/arg->string template))
                full?               (conj "--full")
                (some? filter)      (conj (cli/arg->string filter)))]
     (run args opts))))

(defn fsck
  "Run `gopass fsck` and return its result map.

  Integrity problems make gopass exit with code 15, so the result is returned
  rather than thrown. Options include `:decrypt?`, `:store`, and a `filter`."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (fsck {}))
  ([opts]
   (let [{:keys [decrypt? store filter]} opts
         args (cond-> ["fsck"]
                decrypt?       (conj "--decrypt")
                (some? store)  (conj "--store" (cli/arg->string store))
                (some? filter) (conj (cli/arg->string filter)))]
     (run args opts))))

(defn doctor
  "Run `gopass doctor` and return its result map.

  Failing checks make gopass exit with code 21, so the result is returned
  rather than thrown. Options include `:verbose?` and `:recipients?`."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (doctor {}))
  ([opts]
   (let [args (cond-> ["doctor"]
                (:verbose? opts)    (conj "--verbose")
                (:recipients? opts) (conj "--recipients"))]
     (run args opts))))

(defn mounts
  "Return `gopass mounts` as a result map."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (mounts {}))
  ([opts] (run ["mounts"] opts)))
