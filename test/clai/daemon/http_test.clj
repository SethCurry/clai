(ns clai.daemon.http-test
  "Tests for the HTTP/WebSocket daemon's routing and message handling.

  The agent is replaced with an atom-backed stub so these tests do not need
  PostgreSQL or Ollama."
  (:require [cheshire.core :as json]
            [clai.agent.configs :as configs]
            [clai.agent.core :as agent]
            [clai.agent.git :as git]
            [clai.agent.notes :as notes]
            [clai.agent.plugins :as plugins]
            [clai.agent.sessions :as sessions]
            [clai.agent.stats :as stats]
            [clai.daemon.http :as http]
            [clai.daemon.http.response :as response]
            [clai.daemon.http.routing :as routing]
            [clai.daemon.http.websocket :as websocket]
            [clai.test-support :refer [instrument quiet-logs]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [ring.websocket :as ws])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Instant]
           [java.util UUID]))

(use-fixtures :once quiet-logs)
(use-fixtures :once instrument)

(defn- new-session
  "Create a stub session in `store` with a random id."
  ([store cwd] (new-session store cwd nil))
  ([store cwd config-id]
   (let [id      (str (UUID/randomUUID))
         session (cond-> {:sessionId id
                          :cwd       (or cwd (str (.getCanonicalFile (io/file "."))))
                          :history   []}
                   config-id (assoc :configId config-id))]
     (swap! store assoc id session)
     session)))

(defn- with-fake-agent
  "Run `f` with the agent operations replaced by an atom-backed store."
  [store f]
  (with-redefs [sessions/new-session!
                (fn [_ {:keys [cwd configId]}]
                  (let [session (new-session store cwd configId)]
                    (cond-> {:sessionId (:sessionId session)}
                      configId (assoc :configId configId))))

                sessions/load-session!
                (fn [_ {:keys [sessionId]}]
                  (get @store (str sessionId)))

                sessions/list-sessions!
                (fn [_ _]
                  {:sessions (mapv #(select-keys % [:sessionId :cwd :configId])
                                   (vals @store))})

                sessions/session-cwd!
                (fn [_ {:keys [sessionId]}]
                  (get-in @store [(str sessionId) :cwd]))

                plugins/list-plugins!
                (fn [_ _] {:plugins []})

                sessions/delete-session!
                (fn [_ {:keys [sessionId]}]
                  (swap! store dissoc (str sessionId))
                  {})

                sessions/rename-session!
                (fn [_ {:keys [sessionId title]}]
                  (when-let [session (get @store (str sessionId))]
                    (let [title   (when-not (str/blank? (str title))
                                    (str/trim (str title)))
                          updated (assoc session :title title)]
                      (swap! store assoc (str sessionId) updated)
                      (select-keys updated [:sessionId :title :cwd :configId]))))

                agent/run-prompt!
                (fn [_ {:keys [prompt on-update]}]
                  (when on-update
                    (on-update {:type    "agent_message"
                                :content [{:type    "text"
                                           :content (str "echo " prompt)}]}))
                  {:stopReason "end_turn"})]
    (f)))

(defn- test-auth
  "A stand-in for the daemon's `users/AuthService`, so the tests do not need a
  database.

  `admin`/`admin` signs in, `test-token` is already issued, and minted and
  revoked tokens are tracked in an atom."
  []
  (let [tokens (atom #{"test-token"})]
    {:authenticate (fn [username password]
                     (when (and (= "admin" username) (= "admin" password))
                       {:userId "1" :username "admin"}))
     :issue-token  (fn [_user-id]
                     (swap! tokens conj "issued-token")
                     {:token "issued-token" :expiresAt "2030-01-01T00:00:00Z"})
     :resolve-token (fn [token]
                      (when (contains? @tokens token)
                        {:userId "1" :username "admin"}))
     :revoke-token (fn [token]
                     (boolean (when (contains? @tokens token)
                                (swap! tokens disj token)
                                true)))}))

(defn- state
  "Build daemon state around `store`, optionally with a static `root`."
  ([store] (state store (io/file ".")))
  ([store root]
   {:agent       {:model "test-model"}
    :auth        (test-auth)
    :root        root
    :nrepl-port  nil
    :connections (atom #{})
    :prompts     (atom #{})}))

(defn- request
  "Build a minimal, logged-in Ring request. `body`, when present, is encoded as
  JSON. A `?query` suffix in `uri` is moved to `:query-string`."
  ([method uri] (request method uri nil))
  ([method uri body]
   (let [[path query] (str/split uri #"\?" 2)]
     {:request-method method
      :uri            path
      :path-info      path
      :query-string   query
      :headers        {"content-type" "application/json"
                       "cookie"       "clai_session=test-token"}
      :body           (when (some? body)
                        (java.io.StringReader. (json/generate-string body)))})))

(defn- anonymous
  "`request` as an unauthenticated browser sends it: without a session cookie."
  [request]
  (update request :headers dissoc "cookie"))

(defn- body-text
  "Read a response body, whether it is a string or a `File` from
  `ring.util.response/file-response`."
  [response]
  (let [body (:body response)]
    (if (instance? File body)
      (slurp body)
      body)))

(defn- response-body
  "Parse a JSON response body."
  [response]
  (json/parse-string (body-text response) true))

(defn- with-temp-tree
  "Create a temporary directory holding a small tree, call `f` with its
  canonical `File`, and delete it afterwards.

      README.md
      .github/
      src/app.clj"
  [f]
  (let [root (.toFile (Files/createTempDirectory
                       "clai-explorer-" (make-array FileAttribute 0)))]
    (try
      (spit (io/file root "README.md") "# hi")
      (io/make-parents (io/file root "src/app.clj"))
      (spit (io/file root "src/app.clj") "(ns app)")
      (io/make-parents (io/file root ".github/workflows/ci.yml"))
      (f (.getCanonicalFile root))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file true))))))

(defn- wait-until
  "Wait up to two seconds for `pred` to become truthy."
  [pred]
  (let [deadline (+ (System/currentTimeMillis) 2000)]
    (loop []
      (cond
        (pred) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 10) (recur))))))

(deftest health-reports-the-daemon-status
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (let [handler (http/handler (state store))
              response (handler (request :get "/api/health"))
              body (response-body response)]
          (is (= 200 (:status response)))
          (is (= true (:ok body)))
          (is (= "test-model" (:model body)))
          (is (= 0 (:sessions body)))
          (is (nil? (:nreplPort body))))))))

(deftest health-reports-database-errors
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (with-redefs [sessions/list-sessions!
                      (fn [_ _] (throw (ex-info "database down" {})))]
          (let [handler (http/handler (state store))
                response (handler (request :get "/api/health"))
                body (response-body response)]
            (is (= 503 (:status response)))
            (is (= false (:ok body)))
            (is (= "error" (:database body)))
            (is (re-find #"database down" (:error body)))))))))

(deftest sessions-can-be-created-listed-loaded-and-deleted
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (let [handler (http/handler (state store))
              created (handler (request :post "/api/sessions" {:cwd "/tmp/project"}))
              session (response-body created)
              id      (:sessionId session)]

          (is (= 201 (:status created)))
          (is (string? id))
          (is (= "/tmp/project" (:cwd session)))
          (is (= [] (:updates session)))

          (let [listed (response-body (handler (request :get "/api/sessions")))]
            (is (= [id] (mapv :sessionId (:sessions listed)))))

          (let [loaded (handler (request :get (str "/api/sessions/" id)))]
            (is (= 200 (:status loaded)))
            (is (= id (:sessionId (response-body loaded)))))

          (let [deleted (handler (request :delete (str "/api/sessions/" id)))]
            (is (= 200 (:status deleted)))
            (is (= id (:deleted (response-body deleted)))))
          (is (= 404 (:status (handler (request :get (str "/api/sessions/" id)))))))))))

(deftest session-titles-can-be-renamed-and-cleared
  (let [store (atom {})
        sent  (atom [])
        conn  {:send           #(swap! sent conj %)
               :nrepl          (atom nil)
               :prompt-running (atom false)}]
    (with-fake-agent store
      (fn []
        (let [daemon-state (state store)
              session      (new-session store "/tmp/project")
              id           (:sessionId session)]
          (websocket/handle-message! daemon-state conn
                                (json/generate-string
                                 {:type      "rename_session"
                                  :requestId "r1"
                                  :sessionId id
                                  :title     "  Fix the build  "}))
          (is (= "session_renamed" (:type (first @sent))))
          (is (= "Fix the build" (get-in (first @sent) [:session :title])))
          (is (= "Fix the build" (:title (get @store id))))

          (reset! sent [])
          (websocket/handle-message! daemon-state conn
                                (json/generate-string
                                 {:type      "rename_session"
                                  :requestId "r2"
                                  :sessionId id
                                  :title     ""}))
          (is (nil? (get-in (first @sent) [:session :title])))

          (reset! sent [])
          (websocket/handle-message! daemon-state conn
                                (json/generate-string
                                 {:type      "rename_session"
                                  :requestId "r3"
                                  :sessionId "999999999"
                                  :title     "Nope"}))
          (is (= "error" (:type (first @sent))))
          (is (= "r3" (:requestId (first @sent)))))))))


(deftest agent-configurations-can-be-listed-and-loaded
  (let [configs [{:configId "1" :name "fast" :model "gemma3"}
                 {:configId "2" :name "careful"}]]
    (with-fake-agent (atom {})
      (fn []
        (with-redefs [configs/list-agent-configs!
                      (fn [_ _] {:configs configs})
                      configs/load-agent-config!
                      (fn [_ {:keys [configId name]}]
                        (cond
                          configId (first (filter #(= configId (:configId %))
                                                  configs))
                          name     (first (filter #(= name (:name %)) configs))
                          :else    nil))]
          (let [handler (http/handler (state (atom {})))]
            (is (= {:configs configs}
                   (response-body (handler (request :get "/api/agent-configs")))))
            (is (= (first configs)
                   (response-body (handler (request :get "/api/agent-configs/1")))))
            (is (= 404 (:status (handler (request :get "/api/agent-configs/999")))))))))))

(deftest installed-plugins-can-be-listed
  (let [store   (atom {})
        sent    (atom [])
        conn    {:send           #(swap! sent conj %)
                 :nrepl          (atom nil)
                 :prompt-running (atom false)}
        plugins [{:pluginId "1" :name "todays-date" :enabled true}
                 {:pluginId "2" :name "audit" :enabled false}]]
    (with-fake-agent store
      (fn []
        (with-redefs [plugins/list-plugins! (fn [_ _] {:plugins plugins})]
          (let [handler (http/handler (state store))]
            (is (= {:plugins plugins}
                   (response-body (handler (request :get "/api/plugins"))))))
          (websocket/handle-message! (state store) conn
                                (json/generate-string
                                 {:type "list_plugins" :requestId "r-plugins"}))
          (is (= {:type "plugins"
                  :requestId "r-plugins"
                  :plugins plugins}
                 (first @sent))))))))

(deftest the-tools-a-session-can-enable-can-be-listed
  (let [store (atom {})
        sent  (atom [])
        conn  {:send           #(swap! sent conj %)
               :nrepl          (atom nil)
               :prompt-running (atom false)}
        tools [{:id "read_file" :description "Read a file."}
               {:id "run_command" :description "Run a command."}]]
    (with-fake-agent store
      (fn []
        (with-redefs [agent/list-tools! (fn [_ _] {:tools tools})]
          (websocket/handle-message! (state store) conn
                                (json/generate-string
                                 {:type "list_tools" :requestId "r-tools"}))
          (is (= {:type "tools"
                  :requestId "r-tools"
                  :tools tools}
                 (first @sent))))))))

(deftest plugins-can-be-installed-edited-and-removed
  (with-fake-agent (atom {})
    (fn []
      (let [installed (atom {"1" {:pluginId       "1"
                                  :name           "todays-date"
                                  :jarPath        "/opt/clai/todays-date.jar"
                                  :entryNamespace "clai-plugin-todays-date.plugin"
                                  :config         {:date-format "yyyy"}
                                  :enabled        true
                                  :priority       100
                                  :loaded         true
                                  :hooks          [:system-prompt]}})
            reloads   (atom 0)
            status    (fn [plugin]
                        (assoc plugin
                               :loaded (boolean (seq (:hooks plugin)))
                               :hooks (vec (:hooks plugin))))
            save      (fn [plugin-id plugin]
                        (let [saved (status (assoc plugin
                                                   :pluginId plugin-id
                                                   :hooks []
                                                   :config (or (:config plugin) {})))]
                          (swap! installed assoc plugin-id saved)
                          saved))]
        (with-redefs [plugins/list-plugins!
                      (fn [_ _] {:plugins (vec (vals @installed))})

                      plugins/load-plugin!
                      (fn [_ {:keys [pluginId]}]
                        (get @installed (str pluginId)))

                      plugins/create-plugin!
                      (fn [_ plugin]
                        (if (str/blank? (str (:name plugin)))
                          (throw (ex-info "Invalid plugin configuration" {}))
                          (do
                            (swap! reloads inc)
                            (save "2" plugin))))

                      plugins/update-plugin!
                      (fn [_ {:keys [pluginId] :as plugin}]
                        (when (contains? @installed (str pluginId))
                          (swap! reloads inc)
                          (save (str pluginId) (dissoc plugin :pluginId))))

                      plugins/delete-plugin!
                      (fn [_ {:keys [pluginId]}]
                        (when (contains? @installed (str pluginId))
                          (swap! reloads inc)
                          (swap! installed dissoc (str pluginId))
                          true))]
          (let [handler (http/handler (state (atom {})))]
            (testing "the installed plugins are listed with their runtime state"
              (is (= [{:pluginId       "1"
                       :name           "todays-date"
                       :jarPath        "/opt/clai/todays-date.jar"
                       :entryNamespace "clai-plugin-todays-date.plugin"
                       :config         {:date-format "yyyy"}
                       :enabled        true
                       :priority       100
                       :loaded         true
                       :hooks          ["system-prompt"]}]
                     (:plugins (response-body
                                (handler (request :get "/api/plugins")))))))

            (is (= "todays-date"
                   (:name (response-body
                           (handler (request :get "/api/plugins/1"))))))
            (is (= 404 (:status (handler (request :get "/api/plugins/99")))))

            (testing "a new plugin is installed and the registry reloaded"
              (let [created (handler (request :post "/api/plugins"
                                              {:name           "audit"
                                               :jarPath        "/opt/clai/audit.jar"
                                               :entryNamespace "example.audit"
                                               :config         {:mode "strict"}
                                               :enabled        false
                                               :priority       5}))]
                (is (= 201 (:status created)))
                (is (= {:pluginId       "2"
                        :name           "audit"
                        :jarPath        "/opt/clai/audit.jar"
                        :entryNamespace "example.audit"
                        :config         {:mode "strict"}
                        :enabled        false
                        :priority       5
                        :loaded         false
                        :hooks          []}
                       (response-body created)))
                (is (= 1 @reloads))))

            (testing "an invalid plugin is a bad request"
              (is (= 400 (:status (handler (request :post "/api/plugins"
                                                    {:name "  "}))))))

            (testing "a plugin is edited in place"
              (let [updated (handler (request :put "/api/plugins/1"
                                              {:name           "todays-date"
                                               :jarPath        "/opt/clai/new.jar"
                                               :entryNamespace "clai-plugin-todays-date.plugin"
                                               :enabled        true
                                               :priority       20}))]
                (is (= 200 (:status updated)))
                (is (= "/opt/clai/new.jar" (:jarPath (response-body updated))))
                (is (= 20 (:priority (response-body updated))))
                (is (= 2 @reloads))))

            (is (= 404 (:status (handler (request :put "/api/plugins/99"
                                                  {:name           "missing"
                                                   :jarPath        "/tmp/x.jar"
                                                   :entryNamespace "x.y"})))))

            (testing "a plugin is removed"
              (let [deleted (handler (request :delete "/api/plugins/2"))]
                (is (= 200 (:status deleted)))
                (is (= "2" (:deleted (response-body deleted))))
                (is (= 3 @reloads))))
            (is (= 404 (:status (handler (request :delete "/api/plugins/2")))))))))))

(deftest agent-configurations-can-be-created-updated-and-deleted
  (with-fake-agent (atom {})
    (fn []
      (with-redefs [configs/create-agent-config!
                    (fn [_ config]
                      (assoc config :configId "10"))

                    configs/update-agent-config!
                    (fn [_ {:keys [configId] :as config}]
                      (when (= "10" configId)
                        (assoc config :configId configId)))

                    configs/delete-agent-config!
                    (fn [_ {:keys [configId]}]
                      (= "10" configId))]
        (let [handler (http/handler (state (atom {})))
              created (handler (request :post "/api/agent-configs"
                                        {:name "fast" :model "gemma3"}))]
          (is (= 201 (:status created)))
          (is (= {:configId "10" :name "fast" :model "gemma3"}
                 (response-body created)))

          (let [updated (handler (request :put "/api/agent-configs/10"
                                          {:name "fast" :model "tiny"}))]
            (is (= 200 (:status updated)))
            (is (= {:configId "10" :name "fast" :model "tiny"}
                   (response-body updated))))

          (is (= 404 (:status (handler (request :put "/api/agent-configs/99"
                                                {:name "missing"})))))

          (let [deleted (handler (request :delete "/api/agent-configs/10"))]
            (is (= 200 (:status deleted)))
            (is (= "10" (:deleted (response-body deleted)))))

          (is (= 404 (:status (handler (request :delete
                                                "/api/agent-configs/99"))))))))))

(deftest git-repositories-can-be-listed-created-updated-and-deleted
  (with-fake-agent (atom {})
    (fn []
      (let [repos (atom {"1" {:repoId "1"
                               :name   "clai"
                               :url    "https://example.com/clai.git"}})]
        (with-redefs [git/list-git-repos!
                      (fn [_ _] {:repos (vec (vals @repos))})

                      git/load-git-repo!
                      (fn [_ {:keys [repoId]}]
                        (get @repos (str repoId)))

                      git/create-git-repo!
                      (fn [_ repo]
                        (let [saved (assoc repo :repoId "2")]
                          (swap! repos assoc "2" saved)
                          saved))

                      git/update-git-repo!
                      (fn [_ {:keys [repoId] :as repo}]
                        (when (contains? @repos (str repoId))
                          (let [saved (assoc (dissoc repo :repoId)
                                             :repoId (str repoId))]
                            (swap! repos assoc (str repoId) saved)
                            saved)))

                      git/delete-git-repo!
                      (fn [_ {:keys [repoId]}]
                        (boolean
                         (when (contains? @repos (str repoId))
                           (swap! repos dissoc (str repoId))
                           true)))]
          (let [handler (http/handler (state (atom {})))]
            (is (= [{:repoId "1"
                     :name   "clai"
                     :url    "https://example.com/clai.git"}]
                   (:repos (response-body
                            (handler (request :get "/api/git-repos"))))))

            (let [created (handler (request :post "/api/git-repos"
                                            {:name "other"
                                             :url  "git@example.com:me/other.git"}))]
              (is (= 201 (:status created)))
              (is (= {:repoId "2"
                      :name   "other"
                      :url    "git@example.com:me/other.git"}
                     (response-body created))))

            (is (= 200 (:status (handler (request :get "/api/git-repos/1")))))
            (is (= 404 (:status (handler (request :get "/api/git-repos/99")))))

            (let [updated (handler (request :put "/api/git-repos/1"
                                            {:name "clai-main"
                                             :url  "git@example.com:me/clai.git"}))]
              (is (= 200 (:status updated)))
              (is (= {:repoId "1"
                      :name   "clai-main"
                      :url    "git@example.com:me/clai.git"}
                     (response-body updated))))

            (is (= 404 (:status (handler (request :put "/api/git-repos/99"
                                                  {:name "missing"
                                                   :url  "missing"})))))

            (let [deleted (handler (request :delete "/api/git-repos/2"))]
              (is (= 200 (:status deleted)))
              (is (= "2" (:deleted (response-body deleted)))))

            (is (= 404 (:status (handler (request :delete
                                                  "/api/git-repos/99")))))))))))

(deftest git-worktrees-can-be-listed-created-updated-and-deleted
  (with-fake-agent (atom {})
    (fn []
      (let [worktrees (atom {"3" {:worktreeId "3"
                                   :repoId     "1"
                                   :repoName   "clai"
                                   :repoUrl    "https://example.com/clai.git"
                                   :branch     "main"
                                   :directory  "/tmp/clai"}})]
        (with-redefs [git/list-git-worktrees!
                      (fn [_ {:keys [repoId]}]
                        {:worktrees (cond->> (vals @worktrees)
                                      (not (str/blank? (str repoId)))
                                      (filter #(= (str repoId) (:repoId %))))})

                      git/load-git-worktree!
                      (fn [_ {:keys [worktreeId]}]
                        (get @worktrees (str worktreeId)))

                      git/create-git-worktree!
                      (fn [_ worktree]
                        (let [saved (assoc worktree
                                           :worktreeId "4"
                                           :repoName "clai"
                                           :repoUrl "https://example.com/clai.git")]
                          (swap! worktrees assoc "4" saved)
                          saved))

                      git/update-git-worktree!
                      (fn [_ {:keys [worktreeId] :as worktree}]
                        (when (contains? @worktrees (str worktreeId))
                          (let [saved (assoc (dissoc worktree :worktreeId)
                                             :worktreeId (str worktreeId)
                                             :repoName "clai"
                                             :repoUrl "https://example.com/clai.git")]
                            (swap! worktrees assoc (str worktreeId) saved)
                            saved)))

                      git/delete-git-worktree!
                      (fn [_ {:keys [worktreeId]}]
                        (boolean
                         (when (contains? @worktrees (str worktreeId))
                           (swap! worktrees dissoc (str worktreeId))
                           true)))]
          (let [handler (http/handler (state (atom {})))]
            (is (= 1 (count (:worktrees (response-body
                                         (handler (request :get
                                                           "/api/git-worktrees")))))))
            (is (= ["3"]
                   (mapv :worktreeId
                         (:worktrees (response-body
                                      (handler (request :get
                                                        "/api/git-worktrees?repoId=1")))))))
            (is (empty? (:worktrees (response-body
                                     (handler (request :get
                                                       "/api/git-worktrees?repoId=2"))))))

            (let [created (handler (request :post "/api/git-worktrees"
                                            {:repoId    "1"
                                             :branch    "feature/git-ui"
                                             :directory "/tmp/clai-git-ui"}))]
              (is (= 201 (:status created)))
              (is (= "4" (:worktreeId (response-body created)))))

            (is (= 200 (:status (handler (request :get "/api/git-worktrees/3")))))
            (is (= 404 (:status (handler (request :get "/api/git-worktrees/99")))))

            (let [updated (handler (request :put "/api/git-worktrees/4"
                                            {:repoId    "1"
                                             :branch    "feature/renamed"
                                             :directory "/tmp/clai-renamed"}))]
              (is (= 200 (:status updated)))
              (is (= "feature/renamed" (:branch (response-body updated)))))

            (is (= 404 (:status (handler (request :put "/api/git-worktrees/99"
                                                  {:repoId    "1"
                                                   :branch    "x"
                                                   :directory "/tmp/x"})))))

            (let [deleted (handler (request :delete "/api/git-worktrees/4"))]
              (is (= 200 (:status deleted)))
              (is (= "4" (:deleted (response-body deleted)))))

            (is (= 404 (:status (handler (request :delete
                                                  "/api/git-worktrees/99")))))))))))

(deftest sessions-remember-their-agent-configuration
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (let [handler (http/handler (state store))
              created (handler (request :post "/api/sessions"
                                        {:cwd "/tmp/project" :configId "3"}))
              session (response-body created)]
          (is (= 201 (:status created)))
          (is (= "3" (:configId session)))
          (is (= [{:sessionId (:sessionId session)
                   :cwd       "/tmp/project"
                   :configId  "3"}]
                 (:sessions (response-body
                             (handler (request :get "/api/sessions")))))))))))

(deftest websocket-upgrades-only-from-loopback-browsers
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (let [handler (http/handler (state store))
              upgrade (fn [origin]
                        (cond-> (-> (request :get "/ws")
                                    (assoc-in [:headers "upgrade"] "websocket")
                                    (assoc-in [:headers "connection"] "Upgrade"))
                          origin (assoc-in [:headers "origin"] origin)))]
          (is (ws/websocket-response? (handler (upgrade nil))))
          (is (ws/websocket-response? (handler (upgrade "http://127.0.0.1:5173"))))
          (is (ws/websocket-response? (handler (upgrade "http://localhost:5173"))))
          (is (= 403 (:status (handler (upgrade "https://evil.example"))))))))))

(deftest the-api-and-websocket-require-a-session
  (with-fake-agent (atom {})
    (fn []
      (let [handler (http/handler (state (atom {})))
            upgrade (fn [request]
                      (-> request
                          (assoc-in [:headers "upgrade"] "websocket")
                          (assoc-in [:headers "connection"] "Upgrade")))]
        (testing "an authenticated request is served"
          (is (= 200 (:status (handler (request :get "/api/sessions"))))))

        (testing "without a session the API answers 401"
          (let [response (handler (anonymous (request :get "/api/sessions")))]
            (is (= 401 (:status response)))
            (is (= {:error "Authentication required"}
                   (response-body response)))
            (is (str/includes? (get-in response [:headers "www-authenticate"])
                               "Bearer"))))

        (testing "writes need a session too"
          (is (= 401 (:status (handler (anonymous
                                        (request :post "/api/sessions"
                                                 {:cwd "/tmp"}))))))
          (is (= 401 (:status (handler (anonymous
                                        (request :delete "/api/notes/1")))))))

        (testing "the WebSocket upgrade is refused without a session"
          (is (= 401 (:status (handler (upgrade (anonymous
                                                 (request :get "/ws"))))))))

        (testing "a bearer token authenticates as well as a cookie"
          (is (= 200 (:status (handler (-> (request :get "/api/sessions")
                                           (assoc-in [:headers "cookie"] nil)
                                           (assoc-in [:headers "authorization"]
                                                     "Bearer test-token")))))))

        (testing "the React build is served without a session"
          (let [root (io/file (System/getProperty "java.io.tmpdir")
                              (str "clai-login-" (UUID/randomUUID)))]
            (try
              (.mkdirs root)
              (spit (io/file root "index.html") "<html>login</html>")
              (let [handler (http/handler (state (atom {}) root))]
                (is (= "<html>login</html>"
                       (body-text (handler (anonymous (request :get "/")))))))
              (finally
                (doseq [file (reverse (file-seq root))]
                  (.delete file))))))))))

(deftest logging-in-issues-a-cookie-and-logging-out-revokes-it
  (with-fake-agent (atom {})
    (fn []
      (let [handler (http/handler (state (atom {})))
            cookie  (fn [response] (get-in response [:headers "set-cookie"]))
            with-cookie (fn [request token]
                          (assoc-in request [:headers "cookie"]
                                    (str "clai_session=" token)))]
        (testing "the login page's status probe is public"
          (let [response (handler (anonymous (request :get "/api/auth/me")))]
            (is (= 200 (:status response)))
            (is (= {:authenticated false :user nil} (response-body response)))))

        (testing "wrong credentials are a 401"
          (is (= 401 (:status (handler (anonymous
                                        (request :post "/api/auth/login"
                                                 {:username "admin"
                                                  :password "nope"})))))))

        (testing "a missing field is a 400"
          (is (= 400 (:status (handler (anonymous
                                        (request :post "/api/auth/login"
                                                 {:username "admin"})))))))

        (testing "signing in returns the user and an HttpOnly cookie"
          (let [response (handler (anonymous
                                   (request :post "/api/auth/login"
                                            {:username "admin"
                                             :password "admin"})))]
            (is (= 200 (:status response)))
            (is (= {:authenticated true :user {:userId "1" :username "admin"}}
                   (response-body response)))
            (is (str/starts-with? (cookie response)
                                  "clai_session=issued-token"))
            (is (str/includes? (cookie response) "HttpOnly"))))

        (testing "the cookie reports the session back"
          (is (= {:authenticated true :user {:userId "1" :username "admin"}}
                 (response-body
                  (handler (with-cookie (request :get "/api/auth/me")
                                        "issued-token"))))))

        (testing "logging out without a session still clears the cookie"
          (let [response (handler (anonymous (request :post "/api/auth/logout")))]
            (is (= 200 (:status response)))
            (is (= {:authenticated false :user nil} (response-body response)))
            (is (str/includes? (cookie response) "Max-Age=0"))))

        (testing "logging out revokes the token and clears the cookie"
          (let [response (handler (with-cookie (request :post "/api/auth/logout")
                                               "issued-token"))]
            (is (= 200 (:status response)))
            (is (str/includes? (cookie response) "Max-Age=0"))
            (is (= 401 (:status (handler (with-cookie (request :get "/api/sessions")
                                                      "issued-token")))))))))))

(deftest unknown-api-routes-are-404s
  (with-fake-agent (atom {})
    (fn []
      (let [handler (http/handler (state (atom {})))]
        (is (= 404 (:status (handler (request :get "/api/nope")))))))))

(deftest the-routing-table-prefers-literal-paths-and-decodes-captures
  (let [match  @#'routing/find-route
        routes (var-get #'routing/api-routes)
        route  (fn [request] (first (match routes request)))]
    (testing "a literal path wins over a capture template"
      (is (= "/api/notes/search"
             (:template (route {:request-method :get :uri "/api/notes/search"})))))

    (testing "a deeper template is not swallowed by a shallower one"
      (is (= "/api/sessions/:sessionId/files"
             (:template (route {:request-method :get
                                :uri            "/api/sessions/1/files"})))))

    (testing "captured segments are percent-decoded"
      (is (= {:noteId "a b"}
             (second (match routes {:request-method :get
                                    :uri            "/api/notes/a%20b"})))))

    (testing "a request only matches its own method"
      (is (nil? (route {:request-method :post :uri "/api/notes/1"})))
      (is (= "/api/git-repos/:repoId"
             (:template (route {:request-method :delete
                                :uri            "/api/git-repos/1"})))))))

(deftest serves-the-react-build-with-a-client-side-fallback
  (let [root (io/file (System/getProperty "java.io.tmpdir")
                      (str "clai-web-" (UUID/randomUUID)))]
    (try
      (.mkdirs (io/file root "assets"))
      (spit (io/file root "index.html") "<html>clai</html>")
      (spit (io/file root "assets" "app.js") "console.log('clai')")
      (with-fake-agent (atom {})
        (fn []
          (let [handler (http/handler (state (atom {}) root))]
            (is (= "<html>clai</html>"
                   (body-text (handler (request :get "/")))))
            (is (= "console.log('clai')"
                   (body-text (handler (request :get "/assets/app.js")))))
            (is (= "<html>clai</html>"
                   (body-text (handler (request :get "/sessions/1"))))))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (.delete file))))))

(deftest websocket-messages-drive-the-agent
  (let [store (atom {})
        sent  (atom [])
        conn  {:send           #(swap! sent conj %)
               :nrepl          (atom nil)
               :prompt-running (atom false)}]
    (with-fake-agent store
      (fn []
        (let [daemon-state (state store)]
          (websocket/handle-message! daemon-state conn
                                "{\"type\":\"list_sessions\",\"requestId\":\"r1\"}")
          (is (= {:type "sessions" :requestId "r1" :sessions []}
                 (first @sent)))

          (reset! sent [])
          (with-redefs [configs/list-agent-configs!
                        (fn [_ _] {:configs [{:configId "3" :name "fast"}]})]
            (websocket/handle-message! daemon-state conn
                                  "{\"type\":\"list_agent_configs\",\"requestId\":\"r-config\"}")
            (is (= {:type "agent_configs"
                    :requestId "r-config"
                    :configs [{:configId "3" :name "fast"}]}
                   (first @sent))))
          (reset! sent [])
          (websocket/handle-message! daemon-state conn
                                "{\"type\":\"new_session\",\"requestId\":\"r2\",\"cwd\":\"/tmp\"}")
          (let [id (get-in (first @sent) [:session :sessionId])]
            (is (string? id))
            (reset! sent [])
            (websocket/handle-message! daemon-state conn
                                  (json/generate-string
                                   {:type      "prompt"
                                    :requestId "r3"
                                    :sessionId id
                                    :prompt    "hi"}))
            (is (wait-until #(some (fn [message]
                                     (= "prompt_done" (:type message)))
                                   @sent)))
            (is (some #(= "user_prompt" (get-in % [:update :type])) @sent))
            (is (some #(= "agent_message" (get-in % [:update :type])) @sent))
            (is (some #(= "echo hi" (get-in % [:update :content 0 :content]))
                      @sent))))))))

(deftest an-auto-generated-title-reaches-the-browser
  (let [store (atom {})
        sent  (atom [])
        conn  {:send           #(swap! sent conj %)
               :nrepl          (atom nil)
               :prompt-running (atom false)}]
    (with-fake-agent store
      (fn []
        (with-redefs [agent/run-prompt!
                      (fn [_ {:keys [sessionId on-update on-title]}]
                        (on-title {:sessionId sessionId
                                   :title     "Fix the flaky build"
                                   :cwd       "/tmp/project"})
                        (on-update {:type    "agent_message"
                                    :content [{:type    "text"
                                               :content "done"}]})
                        {:stopReason "end_turn"})]
          (let [daemon-state (state store)
                id           (:sessionId (new-session store "/tmp/project"))]
            (#'websocket/run-prompt! daemon-state conn "r1" id "hi")
            (is (wait-until #(some (fn [message]
                                     (= "prompt_done" (:type message)))
                                   @sent)))
            (let [renamed (->> @sent
                               (filter #(= "session_renamed" (:type %)))
                               first)]
              (is (= {:type      "session_renamed"
                      :sessionId id
                      :session   {:sessionId id
                                  :title     "Fix the flaky build"
                                  :cwd       "/tmp/project"}}
                     renamed))
              (is (nil? (:requestId renamed))
                  "an automatic title answers no rename request"))))))))

(deftest prompts-are-serialized-per-session-across-connections
  (let [store   (atom {})
        started (promise)
        release (promise)
        sent-a  (atom [])
        sent-b  (atom [])
        conn-a  {:send           #(swap! sent-a conj %)
                 :nrepl          (atom nil)
                 :prompt-running (atom false)}
        conn-b  {:send           #(swap! sent-b conj %)
                 :nrepl          (atom nil)
                 :prompt-running (atom false)}]
    (with-fake-agent store
      (fn []
        (with-redefs [agent/run-prompt!
                      (fn [_ {:keys [on-update]}]
                        (deliver started true)
                        @release
                        (on-update {:type    "agent_message"
                                    :content [{:type    "text"
                                               :content "done"}]})
                        {:stopReason "end_turn"})]
          (let [daemon-state (state store)
                id           (:sessionId (new-session store "/tmp"))]
            (#'websocket/run-prompt! daemon-state conn-a "r1" id "first")
            (is (true? (deref started 2000 false)))

            (#'websocket/run-prompt! daemon-state conn-b "r2" id "second")
            (is (= "error" (:type (first @sent-b))))
            (is (re-find #"already running for this session"
                         (:message (first @sent-b))))
            (is (false? @(:prompt-running conn-b)))

            (deliver release true)
            (is (wait-until #(some (fn [message]
                                     (= "prompt_done" (:type message)))
                                   @sent-a)))
            (is (wait-until #(empty? @(:prompts daemon-state))))
            (is (false? @(:prompt-running conn-a)))))))))

(deftest json-encoding-handles-instants
  (is (= {"start_time" "1970-01-01T00:00:00Z"}
         (#'response/json-safe {:start_time (Instant/ofEpochMilli 0)}))))

(deftest session-completions-list-the-working-directory
  (let [store (atom {})
        root  (.toFile (Files/createTempDirectory
                        "clai-completions-" (make-array FileAttribute 0)))]
    (try
      (spit (io/file root "README.md") "")
      (.mkdirs (io/file root "src"))
      (with-fake-agent store
        (fn []
          (let [handler (http/handler (state store))
                session (new-session store (str root))
                id      (:sessionId session)
                response (handler (request :get
                                           (str "/api/sessions/" id
                                                "/completions?path=s")))
                body     (response-body response)]
            (is (= 200 (:status response)))
            (is (= {:directory ""
                    :prefix    "s"
                    :entries   [{:name "src" :path "src/" :type "directory"}]}
                   body))

            (is (= 404 (:status (handler (request :get
                                                  "/api/sessions/nope/completions"))))))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file true))))))

(deftest clojure-namespaces-can-be-browsed
  (let [store (atom {})]
    (with-fake-agent store
      (fn []
        (let [handler (http/handler (state store))]

          (testing "the root listing holds the loaded namespaces"
            (let [response (handler (request :get "/api/namespaces"))
                  body     (response-body response)]
              (is (= 200 (:status response)))
              (is (some #{"clojure.string"} (map :name (:namespaces body))))))

          (testing "one namespace's Vars are listed"
            (let [response (handler (request :get
                                             "/api/namespaces/clojure.string/vars"))
                  body     (response-body response)]
              (is (= 200 (:status response)))
              (is (= "clojure.string" (:namespace body)))
              (is (false? (:missing body)))
              (is (some #{"join"} (map :name (:vars body))))))

          (testing "one Var's docstring, argument lists, and source are returned"
            (let [response (handler (request :get
                                             "/api/namespaces/clojure.string/var?name=join"))
                  body     (response-body response)]
              (is (= 200 (:status response)))
              (is (= "join" (:name body)))
              (is (= "clojure.string" (:namespace body)))
              (is (= "[coll] [separator coll]" (:arglists body)))
              (is (re-find #"Returns a string" (:doc body)))
              (is (str/starts-with? (:source body) "(defn"))))

          (testing "an unloaded namespace answers with :missing"
            (let [response (handler (request :get
                                             "/api/namespaces/nope.nope/vars"))]
              (is (= 200 (:status response)))
              (is (true? (:missing (response-body response))))))

          (testing "a Var request needs a name, and unknown Vars are 404s"
            (is (= 400 (:status (handler (request :get
                                                  "/api/namespaces/clojure.string/var")))))
            (is (= 404 (:status (handler
                                 (request :get
                                          "/api/namespaces/clojure.string/var?name=nope")))))))))))

(deftest session-files-can-be-listed-and-previewed
  (let [store (atom {})]
    (with-temp-tree
      (fn [root]
        (with-fake-agent store
          (fn []
            (let [handler (http/handler (state store))
                  id      (:sessionId (new-session store (str root)))]

              (testing "a listing includes dotfiles, directories first"
                (let [response (handler (request :get
                                                 (str "/api/sessions/" id
                                                      "/files?path=")))]
                  (is (= 200 (:status response)))
                  (is (= {:directory ""
                          :prefix    ""
                          :entries   [{:name ".github"
                                       :path ".github/"
                                       :type "directory"}
                                      {:name "src"
                                       :path "src/"
                                       :type "directory"}
                                      {:name "README.md"
                                       :path "README.md"
                                       :type "file"}]}
                         (response-body response)))))

              (testing "a nested directory is listed by its relative path"
                (is (= [{:name "app.clj" :path "src/app.clj" :type "file"}]
                       (:entries (response-body
                                  (handler (request :get
                                                    (str "/api/sessions/" id
                                                         "/files?path=src/"))))))))

              (testing "a file's text is returned for the preview"
                (is (= {:path       "src/app.clj"
                        :name       "app.clj"
                        :content    "(ns app)"
                        :truncated false
                        :binary    false}
                       (response-body
                        (handler (request :get
                                          (str "/api/sessions/" id
                                               "/file?path=src/app.clj")))))))

              (testing "missing files and sessions are 404s"
                (is (= 404 (:status (handler (request :get
                                                       (str "/api/sessions/" id
                                                            "/file?path=nope.clj"))))))
                (is (= 404 (:status (handler (request :get
                                                       "/api/sessions/nope/files?path=")))))
                (is (= 404 (:status (handler
                                     (request :get
                                              "/api/sessions/nope/file?path=a.txt")))))))))))))

(deftest notes-can-be-listed-created-loaded-updated-deleted-and-searched
  (with-fake-agent (atom {})
    (fn []
      (let [notes    (atom {"1" {:noteId    "1"
                                 :title     "BM25"
                                 :content   "Notes are ranked by relevance."
                                 :links     []
                                 :backlinks []}})
            searches (atom [])]
        (with-redefs [notes/list-notes!
                      (fn [_ _]
                        {:notes (mapv #(dissoc % :links :backlinks)
                                      (vals @notes))})

                      notes/load-note!
                      (fn [_ {:keys [noteId]}]
                        (get @notes (str noteId)))

                      notes/create-note!
                      (fn [_ note]
                        (if (str/blank? (str (:title note)))
                          (throw (ex-info "Invalid note value" {}))
                          (let [saved (assoc note
                                             :noteId "2"
                                             :links []
                                             :backlinks [])]
                            (swap! notes assoc "2" saved)
                            saved)))

                      notes/update-note!
                      (fn [_ {:keys [noteId] :as note}]
                        (when (contains? @notes (str noteId))
                          (let [saved (assoc (dissoc note :noteId)
                                             :noteId (str noteId)
                                             :links []
                                             :backlinks [])]
                            (swap! notes assoc (str noteId) saved)
                            saved)))

                      notes/delete-note!
                      (fn [_ {:keys [noteId]}]
                        (boolean
                         (when (contains? @notes (str noteId))
                           (swap! notes dissoc (str noteId))
                           true)))

                      notes/search-notes!
                      (fn [_ opts]
                        (swap! searches conj opts)
                        {:notes (mapv #(dissoc % :links :backlinks)
                                      (filter (fn [note]
                                                (str/includes? (:content note)
                                                               (str (:q opts))))
                                              (vals @notes)))})]
          (let [handler (http/handler (state (atom {})))]
            (let [listed (handler (request :get "/api/notes"))]
              (is (= 200 (:status listed)))
              (is (= [{:noteId "1"
                       :title   "BM25"
                       :content "Notes are ranked by relevance."}]
                     (:notes (response-body listed)))))

            (let [created (handler (request :post "/api/notes"
                                            {:title   "Links"
                                             :content "Points at BM25."}))]
              (is (= 201 (:status created)))
              (is (= {:noteId    "2"
                      :title     "Links"
                      :content   "Points at BM25."
                      :links     []
                      :backlinks []}
                     (response-body created))))

            ;; A rejected note is a bad request, not a server error.
            (is (= 400 (:status (handler (request :post "/api/notes"
                                                  {:title "  " :content "x"})))))

            (is (= 200 (:status (handler (request :get "/api/notes/1")))))
            (is (= 404 (:status (handler (request :get "/api/notes/99")))))

            (let [updated (handler (request :put "/api/notes/1"
                                            {:title   "BM25 ranking"
                                             :content "Notes are ranked by relevance, see [[Links]]."}))]
              (is (= 200 (:status updated)))
              (is (= "BM25 ranking" (:title (response-body updated))))
              (is (= [] (:links (response-body updated)))))

            (is (= 404 (:status (handler (request :put "/api/notes/99"
                                                  {:title   "missing"
                                                   :content "missing"})))))

            ;; `search` is a route of its own, not a note id.
            (let [found (handler (request :get "/api/notes/search?q=ranked&limit=5"))]
              (is (= 200 (:status found)))
              (is (= ["1"] (mapv :noteId (:notes (response-body found))))))
            (is (= {:q "ranked" :limit 5} (last @searches)))
            (is (= 400 (:status (handler (request :get "/api/notes/search?q=")))))
            (is (= 400 (:status (handler (request :get "/api/notes/search")))))

            (let [deleted (handler (request :delete "/api/notes/2"))]
              (is (= 200 (:status deleted)))
              (is (= "2" (:deleted (response-body deleted)))))
            (is (= 404 (:status (handler (request :delete "/api/notes/2")))))))))))

(deftest usage-statistics-are-served-per-section
  (let [stats {:overview {:sessionCount 2
                          :toolCount     1
                          :toolCallCount 5
                          :avgToolCallsPerSession 2.5}
               :tools    [{:toolName "read_file" :callCount 5 :avgOutputChars 120}]
               :sessions [{:sessionId "1" :toolCallCount 3}
                          {:sessionId "2" :toolCallCount 2}]}]
    (with-fake-agent (atom {})
      (fn []
        (with-redefs [stats/usage-stats! (fn [_ _] stats)]
          (let [handler (http/handler (state (atom {})))]
            (testing "the overview carries the totals and averages"
              (let [response (handler (request :get "/api/stats/overview"))]
                (is (= 200 (:status response)))
                (is (= {:sessionCount 2
                        :toolCount 1
                        :toolCallCount 5
                        :avgToolCallsPerSession 2.5}
                       (response-body response)))))

            (testing "the tools endpoint wraps one row per tool"
              (is (= {:tools [{:toolName "read_file"
                               :callCount 5
                               :avgOutputChars 120}]}
                     (response-body (handler (request :get "/api/stats/tools"))))))

            (testing "the sessions endpoint wraps one row per session"
              (is (= {:sessions [{:sessionId "1" :toolCallCount 3}
                                 {:sessionId "2" :toolCallCount 2}]}
                     (response-body (handler (request :get "/api/stats/sessions"))))))

            (testing "statistics need a session like the rest of the API"
              (is (= 401 (:status (handler (anonymous
                                            (request :get
                                                     "/api/stats/overview")))))))))))))
