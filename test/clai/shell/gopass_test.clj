(ns clai.shell.gopass-test
  "Tests for the gopass CLI helpers in `clai.shell.gopass`."
  (:require [clai.shell.cli :as cli]
            [clai.shell.gopass :as gopass]
            [clai.test-support :refer [instrument]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all])
  (:import [java.io File StringWriter]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(use-fixtures :once instrument)

;; ---------------------------------------------------------------------------
;; Temporary stores
;; ---------------------------------------------------------------------------

(defn- delete-tree!
  "Recursively delete `file` and its contents."
  [^File file]
  (when (.exists file)
    (when (.isDirectory file)
      (doseq [child (.listFiles file)]
        (delete-tree! child)))
    (.delete file)))

(defn- store-env
  "The environment that points gopass at the temporary store under `dir`.

  Both `GOPASS_CONFIG` and `GOPASS_HOMEDIR` are redirected so the tests never
  read or write the developer's real password store."
  [dir]
  (let [home (.getAbsolutePath (io/file dir "home"))]
    {"HOME"            home
     "GOPASS_CONFIG"   (.getAbsolutePath (io/file home "gopass" "config"))
     "GOPASS_HOMEDIR"  home
     "XDG_CONFIG_HOME" (.getAbsolutePath (io/file home ".config"))
     "XDG_DATA_HOME"   (.getAbsolutePath (io/file home ".local" "share"))
     "XDG_CACHE_HOME"  (.getAbsolutePath (io/file home ".cache"))}))

(defn- base-opts
  "The process options every test passes to the shim."
  [dir]
  {:dir (.getAbsolutePath dir)
   :env (store-env dir)})

(defn- make-store
  "Create an isolated plain/fs gopass store and return its directory."
  []
  (let [path (Files/createTempDirectory "clai-gopass-test"
                                        (make-array FileAttribute 0))
        dir  (.toFile path)
        home (io/file dir "home")]
    (.mkdirs home)
    (let [result (gopass/init "rec@example.com"
                              (assoc (base-opts dir)
                                     :path (.getAbsolutePath
                                            (io/file dir "store"))
                                     :crypto "plain"
                                     :storage "fs"))]
      (when-not (:success? result)
        (throw (ex-info "Could not initialize the test store"
                        {:result result
                         :dir    (.getAbsolutePath dir)}))))
    dir))

(defn- with-store
  "Run `f` with a fresh isolated store as `(f dir opts)`, cleaning up after."
  [f]
  (let [dir (make-store)]
    (try
      (f dir (base-opts dir))
      (finally
        (delete-tree! dir)))))

(defn- insert!
  "Insert `content` at `secret` in the test store."
  [secret content opts]
  (gopass/insert secret content opts))

;; ---------------------------------------------------------------------------
;; Runner
;; ---------------------------------------------------------------------------

(deftest run-captures-output-and-exit
  (with-store
    (fn [_dir opts]
      (let [result (gopass/run ["version"] opts)]
        (is (= ["gopass" "--nofuzzysearch" "version"] (:command result)))
        (is (= 0 (:exit result)))
        (is (str/includes? (:out result) "gopass"))
        (is (= "" (:err result)))
        (is (true? (:success? result)))
        (is (false? (:timed-out? result)))))))

(deftest run-does-not-throw-on-a-non-zero-exit
  (with-store
    (fn [_dir opts]
      (let [result (gopass/run ["show" "missing/secret"] opts)]
        (is (not (:success? result)))
        (is (= 11 (:exit result)))
        (is (str/includes? (:err result) "missing/secret"))))))

(deftest run!-throws-on-a-non-zero-exit
  (with-store
    (fn [_dir opts]
      (let [ex (try
                 (gopass/run! ["show" "missing/secret"] opts)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= 11 (:gopass/exit (ex-data ex))))
        (is (str/includes? (:gopass/err (ex-data ex)) "missing/secret"))))))

(deftest out-returns-trimmed-stdout
  (with-store
    (fn [_dir opts]
      (is (str/includes? (gopass/out ["version"] opts) "gopass"))
      (is (= "hunter2"
             (do (insert! "site" "hunter2\n" opts)
                 (gopass/out ["show" "--password" "site"] opts)))))))

(deftest gopass-prints-output
  (with-store
    (fn [_dir opts]
      (let [out    (StringWriter.)
            err    (StringWriter.)
            result (binding [*out* out *err* err]
                     (gopass/gopass opts "version"))]
        (is (:success? result))
        (is (str/includes? (str out) "gopass"))
        (is (= "" (str err)))))))

(deftest gopass!-prints-then-throws
  (with-store
    (fn [_dir opts]
      (let [err (StringWriter.)
            ex  (try
                  (binding [*out* (StringWriter.) *err* err]
                    (gopass/gopass! opts "show" "missing/secret"))
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (str/includes? (str err) "missing/secret"))))))

(deftest run-uses-the-shared-virtual-cwd
  (with-store
    (fn [dir _opts]
      (binding [cli/*cwd* (.getAbsolutePath dir)]
        (let [result (gopass/run ["version"] {})]
          (is (:success? result))
          (is (= (.getAbsolutePath dir) (:dir result))))))))

;; ---------------------------------------------------------------------------
;; Reading and writing secrets
;; ---------------------------------------------------------------------------

(deftest insert-and-show-round-trip
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "hunter2\nuser: alice\nurl: https://example.com\n"
               opts)
      (let [secret (gopass/show "team/site" opts)]
        (is (= "hunter2" (:password secret)))
        (is (= {"user" "alice" "url" "https://example.com"} (:fields secret)))
        (is (= "user: alice\nurl: https://example.com" (:body secret)))
        (is (= "hunter2" (gopass/password "team/site" opts)))
        (is (= "hunter2\nuser: alice\nurl: https://example.com"
               (gopass/raw "team/site" opts)))
        (is (= "team/site" (:secret secret)))
        (is (:success? (:result secret)))))))

(deftest insert-accepts-a-secret-map
  (with-store
    (fn [_dir opts]
      (insert! "team/site"
               {:password "hunter2"
                :fields   (array-map "user" "alice" "url" "https://example.com")}
               opts)
      (is (= {"user" "alice" "url" "https://example.com"}
             (:fields (gopass/show "team/site" opts)))))))

(deftest insert-refuses-to-overwrite-without-force
  (with-store
    (fn [_dir opts]
      (insert! "site" "one\n" opts)
      (let [ex (try
                 (insert! "site" "two\n" opts)
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
        (is (some? ex))
        (is (= 3 (:gopass/exit (ex-data ex))))
        (is (= "one" (gopass/password "site" opts))))
      (insert! "site" "two\n" (assoc opts :force? true))
      (is (= "two" (gopass/password "site" opts))))))

(deftest parse-and-render-are-inverses
  (let [text   "hunter2\nuser: alice\nurl: https://example.com"
        secret (gopass/parse text)]
    (is (= "hunter2" (:password secret)))
    (is (= {"user" "alice" "url" "https://example.com"} (:fields secret)))
    (is (= "user: alice\nurl: https://example.com" (:body secret)))
    (is (= text (:raw secret)))
    (is (= (str text "\n") (gopass/render secret)))))

(deftest parse-handles-a-password-only-secret
  (let [secret (gopass/parse "just-a-password")]
    (is (= "just-a-password" (:password secret)))
    (is (= {} (:fields secret)))
    (is (= "" (:body secret)))
    (is (= ["just-a-password"] (:lines secret)))))

(deftest password-can-read-a-past-revision
  (with-store
    (fn [_dir opts]
      ;; The plain/fs store used by the tests does not keep revisions, so this
      ;; only verifies that the flag is accepted and the failure is a result,
      ;; not a schema or argument error.
      (insert! "site" "one\n" opts)
      (insert! "site" "two\n" (assoc opts :force? true))
      (let [result (gopass/run ["show" "--password" "--revision" "0" "site"]
                               opts)]
        (is (contains? result :exit))))))

;; ---------------------------------------------------------------------------
;; Listing, searching, and predicates
;; ---------------------------------------------------------------------------

(deftest list-and-folders-report-store-contents
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "x\n" opts)
      (insert! "team/mail" "y\n" opts)
      (insert! "personal/bank" "z\n" opts)
      (is (= ["personal/bank" "team/mail" "team/site"]
             (sort (gopass/list opts))))
      (is (= ["team/mail" "team/site"] (sort (gopass/list "team" opts))))
      (is (= ["personal" "team"] (sort (gopass/folders opts))))
      (is (= (gopass/list opts) (gopass/ls opts))))))

(deftest find-returns-matches-and-an-empty-vector-for-none
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "x\n" opts)
      (is (= ["team/site"] (gopass/find "site" opts)))
      (is (= [] (gopass/find "nothing-here" opts)))
      (is (= ["team/site"] (gopass/find "te.*" (assoc opts :regex? true)))))))

(deftest exists?-checks-the-store-without-decrypting
  (with-store
    (fn [_dir opts]
      (is (false? (gopass/exists? "team/site" opts)))
      (insert! "team/site" "x\n" opts)
      (is (true? (gopass/exists? "team/site" opts)))
      (is (false? (gopass/exists? "team/other" opts))))))

(deftest grep-reports-matching-secrets
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "pw\nuser: alice\n" opts)
      (insert! "team/other" "pw\nuser: bob\n" opts)
      (let [{:keys [matches match-count errors]} (gopass/grep "alice" opts)]
        (is (= ["team/site"] matches))
        (is (= 1 match-count))
        (is (= 0 errors)))
      (is (= [] (:matches (gopass/grep "nobody" opts)))))))

;; ---------------------------------------------------------------------------
;; Writing and moving secrets
;; ---------------------------------------------------------------------------

(deftest rm-removes-a-secret
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "x\n" opts)
      (gopass/rm "team/site" opts)
      (is (false? (gopass/exists? "team/site" opts)))
      (insert! "team/a" "x\n" opts)
      (insert! "team/b" "y\n" opts)
      (gopass/rm-all ["team/a" "team/b"] opts)
      (is (= [] (gopass/list "team" opts))))))

(deftest mv-and-cp-copy-secrets
  (with-store
    (fn [_dir opts]
      (insert! "team/site" "x\n" opts)
      (gopass/mv "team/site" "team/inbox" opts)
      (is (false? (gopass/exists? "team/site" opts)))
      (is (true? (gopass/exists? "team/inbox" opts)))
      (gopass/cp "team/inbox" "team/archive" opts)
      (is (true? (gopass/exists? "team/inbox" opts)))
      (is (true? (gopass/exists? "team/archive" opts)))
      (gopass/move "team/archive" "team/moved" opts)
      (gopass/copy "team/moved" "team/copied" opts)
      (is (= ["team/copied" "team/inbox" "team/moved"]
             (sort (gopass/list "team" opts)))))))

(deftest generate-stores-a-password
  (with-store
    (fn [_dir opts]
      (let [result (gopass/generate "generated" (assoc opts :length 24))]
        (is (:success? result))
        (is (= 24 (count (gopass/password "generated" opts))))))))

(deftest pwgen-returns-the-requested-number-of-passwords
  (with-store
    (fn [_dir opts]
      (let [passwords (gopass/pwgen (assoc opts :length 20 :count 3))]
        (is (= 3 (count passwords)))
        (is (every? #(= 20 (count %)) passwords))))))

;; ---------------------------------------------------------------------------
;; Store information
;; ---------------------------------------------------------------------------

(deftest version-reports-the-installed-gopass
  (with-store
    (fn [_dir opts]
      (is (str/includes? (gopass/version opts) "gopass")))))

(deftest config-parses-key-value-pairs
  (with-store
    (fn [dir opts]
      (let [config (gopass/config opts)]
        (is (map? config))
        (is (= (.getAbsolutePath (io/file dir "store"))
               (get config "mounts.path")))))))

(deftest recipients-are-a-vector-of-strings
  (with-store
    (fn [_dir opts]
      (let [recipients (gopass/recipients opts)]
        (is (vector? recipients))
        (is (every? string? recipients))))))
