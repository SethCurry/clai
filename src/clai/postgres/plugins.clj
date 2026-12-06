(ns clai.postgres.plugins
  "Installed `clai` plugins: their PostgreSQL storage and the operations that
  load, install, and remove them.

  Each row in the `plugin` table (declared in `schema/schema.sql`) names:

    * a plugin's unique name,
    * the path of the Clojure jar that contains it,
    * the namespace in that jar that defines the `plugin` Var,
    * an optional JSON configuration map passed to the plugin, and
    * whether the plugin is enabled and its hook priority.

  The storage functions -- [[list-plugins]], [[list-enabled]],
  [[load-plugin]], [[select-plugin]], [[create-plugin]], [[update-plugin]], and
  [[delete-plugin]] -- take a `clai.postgres.core/Client` as their first
  argument and ensure the storage schema exists on first use, like
  `clai.postgres.configs` and `clai.postgres.sessions`.

  The installed-plugin operations the daemon's HTTP layer and the REPL dispatch
  on -- [[list-plugins!]], [[load-plugin!]], [[create-plugin!]],
  [[update-plugin!]], and [[delete-plugin!]] -- take the agent map from
  `clai.agent.core/make-agent` first and an options map second. Writes reload
  the running registry with [[load-configured!]], so a stored change takes
  effect without restarting the daemon, and return the stored row described by
  `clai.plugins/describe-plugin` with each hook's runtime status.

  ## Example

      (require '[clai.postgres.core :as pg]
               '[clai.postgres.plugins :as plugins-store])

      (def client (pg/make-client))
      (plugins-store/create-plugin client
                                   {:name           \"example\"
                                    :jarPath        \"/opt/clai/example.jar\"
                                    :entryNamespace \"example.plugin\"})
      (plugins-store/load-configured! client)
      (plugins-store/list-enabled client)"
  (:require [clai.postgres.core :as postgres]
            [clai.plugins :as plugins]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Schemas
;; ---------------------------------------------------------------------------

(def non-empty-string
  "A string of at least one character."
  postgres/non-empty-string)

(def PluginInput
  "A plugin configuration accepted by [[create-plugin]] and [[update-plugin]].

  The keys are the same ones [[Plugin]] returns, so a stored plugin can be
  edited and written back unchanged. `:config` is passed to the plugin's
  constructor. `:enabled` defaults to true and `:priority` defaults to 100;
  lower priorities run first."
  [:map
   [:name non-empty-string]
   [:jarPath non-empty-string]
   [:entryNamespace non-empty-string]
   [:config {:optional true} [:maybe [:map]]]
   [:enabled {:optional true} [:maybe boolean?]]
   [:priority {:optional true} [:maybe int?]]])

(def Plugin
  "A plugin row, as returned by the functions in this namespace."
  [:map
   [:pluginId non-empty-string]
   [:name non-empty-string]
   [:jarPath non-empty-string]
   [:entryNamespace non-empty-string]
   [:config [:map]]
   [:enabled boolean?]
   [:priority int?]
   [:createdAt {:optional true} [:maybe :string]]
   [:updatedAt {:optional true} [:maybe :string]]])

(def LoadResult
  "The result of [[load-configured!]]: the names of the plugins it registered
  and of those that could not be loaded, plus an `:error` when the plugin table
  itself could not be read."
  [:map
   [:loaded [:vector :string]]
   [:failed [:vector :string]]
   [:error {:optional true} [:maybe :string]]])

;; ---------------------------------------------------------------------------
;; Schema readiness
;; ---------------------------------------------------------------------------

(defonce ^:private schema-ready
  ;; Clients whose storage tables have already been ensured. Keeping this here
  ;; lets callers build a client without touching the database; the schema is
  ;; created on the first plugin operation.
  (atom #{}))

(defn- ready
  "Ensure the storage tables exist for `client` (once per client) and return
  it."
  [client]
  (when-not (contains? @schema-ready client)
    (locking schema-ready
      (when-not (contains? @schema-ready client)
        (postgres/ensure-schema! client)
        (swap! schema-ready conj client))))
  client)

;; ---------------------------------------------------------------------------
;; Input normalization
;; ---------------------------------------------------------------------------

(defn ^:no-doc prepare-plugin
  "Validate and normalize a plugin input for storage.

  Names, paths, and namespaces are trimmed; `:config` defaults to `{}`,
  `:enabled` to true, and `:priority` to 100."
  {:malli/schema [:-> :map #'PluginInput]}
  [plugin]
  (let [blank->nil (fn [value]
                     (let [text (some-> value str str/trim)]
                       (when-not (str/blank? text) text)))
        plugin     (cond-> plugin
                     (contains? plugin :name)
                     (update :name blank->nil)

                     (contains? plugin :jarPath)
                     (update :jarPath blank->nil)

                     (contains? plugin :entryNamespace)
                     (update :entryNamespace blank->nil)

                     true
                     (update :config #(or % {}))

                     true
                     (update :enabled #(if (nil? %) true %))

                     true
                     (update :priority #(if (nil? %) 100 %)))]
    (postgres/validate! PluginInput plugin "plugin configuration")))

(defn- plugin-params
  "The SQL parameters shared by [[create-plugin]] and [[update-plugin]]."
  [plugin]
  [(:name plugin)
   (:jarPath plugin)
   (:entryNamespace plugin)
   (postgres/->json (or (:config plugin) {}) "Plugin config")
   (:enabled plugin)
   (:priority plugin)])

;; ---------------------------------------------------------------------------
;; Row conversion
;; ---------------------------------------------------------------------------

(defn ^:no-doc plugin-key
  "`id` as the `plugin.id` key it names, or nil when it does not name a row."
  {:malli/schema [:-> [:maybe [:or :string :int]] [:maybe pos-int?]]}
  [id]
  (when (some? id)
    (when-let [n (if (number? id) id (parse-long (str id)))]
      (when (pos? n) n))))

(defn ^:no-doc row->plugin
  "Convert a `plugin` row to the public plugin shape."
  {:malli/schema [:-> :map #'Plugin]}
  [row]
  (cond-> {:pluginId       (str (:id row))
           :name           (:name row)
           :jarPath        (:jar-path row)
           :entryNamespace (:entry-namespace row)
           :config         (or (postgres/parse-json (:config row) {}) {})
           :enabled        (boolean (:enabled row))
           :priority       (int (or (:priority row) 100))}
    (some? (:created-at row))
    (assoc :createdAt (postgres/timestamp->iso (:created-at row)))

    (some? (:updated-at row))
    (assoc :updatedAt (postgres/timestamp->iso (:updated-at row)))))

;; ---------------------------------------------------------------------------
;; Plugin SQL
;; ---------------------------------------------------------------------------

(def ^:private plugin-columns
  "The column list shared by every plugin query."
  "id,
   name,
   jar_path,
   entry_namespace,
   config::text AS config,
   enabled,
   priority,
   created_at,
   updated_at")

(def ^:private select-plugin-columns
  "A SELECT of the plugin columns, before any WHERE clause."
  (str "SELECT " plugin-columns " FROM plugin"))

(def ^:private list-plugins-sql
  "SELECT every plugin in load order."
  (str select-plugin-columns " ORDER BY priority, name, id"))

(def ^:private list-enabled-plugins-sql
  "SELECT enabled plugins in load order."
  (str select-plugin-columns
       " WHERE enabled ORDER BY priority, name, id"))

(def ^:private load-plugin-sql
  "SELECT one plugin by its database id."
  (str select-plugin-columns " WHERE id = ?"))

(def ^:private select-plugin-sql
  "SELECT one plugin by its unique name."
  (str select-plugin-columns " WHERE name = ?"))

(def ^:private insert-plugin-sql
  "INSERT a new plugin and return the stored row."
  (str "INSERT INTO plugin
          (name, jar_path, entry_namespace, config, enabled, priority)
        VALUES (?, ?, ?, CAST(? AS jsonb), ?, ?)
        RETURNING " plugin-columns))

(def ^:private update-plugin-sql
  "UPDATE a plugin by id and return the stored row."
  (str "UPDATE plugin
           SET name = ?,
               jar_path = ?,
               entry_namespace = ?,
               config = CAST(? AS jsonb),
               enabled = ?,
               priority = ?,
               updated_at = now()
         WHERE id = ?
         RETURNING " plugin-columns))

(defn- query-plugins
  "Run `sql` with `params` and convert the rows to plugins."
  [connectable sql params]
  (mapv row->plugin
        (postgres/exec! connectable ::list-plugins sql params)))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn list-plugins
  "Return every installed plugin, ordered by priority and name."
  {:malli/schema [:-> #'postgres/client-schema [:vector #'Plugin]]}
  [client]
  (query-plugins (:datasource (ready client)) list-plugins-sql []))

(defn list-enabled
  "Return enabled plugins in load order (priority, then name)."
  {:malli/schema [:-> #'postgres/client-schema [:vector #'Plugin]]}
  [client]
  (query-plugins (:datasource (ready client)) list-enabled-plugins-sql []))

(defn load-plugin
  "Return the plugin named by `plugin-id`, or nil when no such row exists."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe #'Plugin]]}
  [client plugin-id]
  (when-let [id (plugin-key plugin-id)]
    (some-> (postgres/exec-one! (:datasource (ready client)) ::load-plugin
                                load-plugin-sql [id])
            row->plugin)))

(defn select-plugin
  "Return the plugin named by `name`, or nil when no such row exists."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  [:maybe #'Plugin]]}
  [client name]
  (some-> (postgres/exec-one! (:datasource (ready client)) ::select-plugin
                              select-plugin-sql [name])
          row->plugin))

(defn create-plugin
  "Store a new plugin and return it. Names are unique, so a duplicate name
  makes the database reject the insert."
  {:malli/schema [:-> #'postgres/client-schema #'PluginInput #'Plugin]}
  [client plugin]
  (let [plugin (prepare-plugin plugin)]
    (row->plugin
     (postgres/exec-one! (:datasource (ready client)) ::create-plugin
                         insert-plugin-sql (plugin-params plugin)))))

(defn update-plugin
  "Replace the plugin named by `plugin-id` and return the updated row, or nil
  when no such plugin exists."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string
                  #'PluginInput [:maybe #'Plugin]]}
  [client plugin-id plugin]
  (let [plugin (prepare-plugin plugin)]
    (when-let [id (plugin-key plugin-id)]
      (some-> (postgres/exec-one! (:datasource (ready client)) ::update-plugin
                                  update-plugin-sql
                                  (conj (plugin-params plugin) id))
              row->plugin))))

(defn delete-plugin
  "Delete the plugin named by `plugin-id`. Returns true when a row was
  deleted."
  {:malli/schema [:-> #'postgres/client-schema #'non-empty-string boolean?]}
  [client plugin-id]
  (let [deleted? (boolean
                  (when-let [id (plugin-key plugin-id)]
                    (pos? (postgres/updated-count
                           (postgres/exec-one! (:datasource (ready client))
                                               ::delete-plugin
                                               "DELETE FROM plugin WHERE id = ?"
                                               [id])))))]
    (tel/log! {:level (if deleted? :info :warn)
               :id    ::plugin-deleted
               :data  {:pluginId plugin-id :deleted? deleted?}}
              "Deleted plugin")
    deleted?))

;; ---------------------------------------------------------------------------
;; Loading stored plugins into the registry
;; ---------------------------------------------------------------------------

(defn- require-with-loader!
  "Require namespace `ns-sym` with `loader` installed as Clojure's compiler
  loader and the thread's context class loader."
  [loader ns-sym]
  (let [thread   (Thread/currentThread)
        previous (.getContextClassLoader thread)]
    (try
      (.setContextClassLoader thread loader)
      ;; `clojure.lang.Compiler/LOADER` is a dynamic Var without a name, so
      ;; `binding` cannot address it; push the thread binding directly.
      (clojure.lang.Var/pushThreadBindings {clojure.lang.Compiler/LOADER loader})
      (try
        (require ns-sym)
        (finally
          (clojure.lang.Var/popThreadBindings)))
      (finally
        (.setContextClassLoader thread previous)))))

(defn- plugin-descriptor
  "Read and validate the `plugin` Var in namespace `ns-sym`, calling it with
  `config` when it is a function."
  [ns-sym config]
  (let [entry-ns (or (find-ns ns-sym)
                     (throw (ex-info (str "Plugin entry namespace not loaded: "
                                          ns-sym)
                                     {:namespace ns-sym})))
        plugin-var (ns-resolve entry-ns 'plugin)]
    (when-not plugin-var
      (throw (ex-info (str "Plugin entry namespace " ns-sym
                           " does not define a `plugin` Var")
                      {:namespace ns-sym})))
    (let [value      (var-get plugin-var)
          descriptor (cond
                       (map? value) value
                       (ifn? value) (value config)
                       :else
                       (throw (ex-info (str "The `plugin` Var in " ns-sym
                                            " must be a map or a function")
                                       {:namespace ns-sym
                                        :value     value})))]
      (postgres/validate! plugins/PluginDescriptor descriptor "load-plugin"))))

(defn- load-row!
  "Load one stored plugin: add its jar to the class path, require its entry
  namespace, read its `plugin` descriptor, and register its hooks. Returns the
  registered plugin's name."
  {:malli/schema [:-> #'Plugin :string]}
  [plugin]
  (let [loader     (plugins/load-jar! (:jarPath plugin))
        ns-sym     (symbol (:entryNamespace plugin))
        _          (require-with-loader! loader ns-sym)
        descriptor (plugin-descriptor ns-sym (:config plugin))]
    (plugins/register! plugin descriptor)
    (tel/log! {:level :info
               :id    ::plugin-loaded
               :data  {:name      (:name plugin)
                       :jar       (:jarPath plugin)
                       :namespace (:entryNamespace plugin)}}
              "Loaded plugin")
    (:name plugin)))

(defn load-configured!
  "Replace the registered plugins with the enabled plugins stored in
  PostgreSQL and return a [[LoadResult]].

  A plugin that cannot be loaded (a missing jar, a bad namespace, an invalid
  descriptor, ...) is logged and reported in `:failed`; the remaining plugins
  still load. If the database itself cannot be read, the current registry is
  left untouched and `:error` describes the failure."
  {:malli/schema [:-> [:maybe #'postgres/client-schema] #'LoadResult]}
  [client]
  (if-not client
    {:loaded [] :failed []}
    (try
      (let [installed (list-enabled client)]
        (plugins/clear!)
        (reduce (fn [result plugin]
                  (try
                    (load-row! plugin)
                    (update result :loaded conj (:name plugin))
                    (catch Throwable e
                      (tel/log! {:level :warn
                                 :id    ::plugin-load-failed
                                 :data  {:name  (:name plugin)
                                         :jar   (:jarPath plugin)
                                         :error (or (ex-message e)
                                                    (str (class e)))}}
                                "Failed to load plugin")
                      (update result :failed conj (:name plugin)))))
                {:loaded [] :failed []}
                installed))
      (catch Throwable e
        (tel/log! {:level :warn
                   :id    ::plugins-unavailable
                   :data  {:error (or (ex-message e) (str (class e)))}}
                  "Could not load plugins from PostgreSQL")
        {:loaded [] :failed [] :error (or (ex-message e) (str (class e)))}))))

(defn- reload-plugins!
  "Re-register the enabled plugins stored in PostgreSQL, so a write to the
  plugin table takes effect without restarting the daemon.

  [[load-configured!]] logs load failures instead of throwing them, so a
  plugin that cannot load never fails the write that installed it."
  [agent]
  (load-configured! (:postgres agent)))

;; ---------------------------------------------------------------------------
;; Installed-plugin operations
;; ---------------------------------------------------------------------------

(defn list-plugins!
  "List the plugins installed in PostgreSQL, each with whether the running
  daemon loaded it and which hooks it registered. Returns
  `{:plugins [plugin ...]}`."
  {:malli/schema [:-> :map [:map] :map]}
  [agent _opts]
  (let [installed (if-let [client (:postgres agent)]
                    (list-plugins client)
                    [])]
    (tel/log! {:level :debug
               :id    ::plugin-list
               :data  {:count (count installed)}}
              "Listed installed plugins")
    {:plugins (mapv plugins/describe-plugin installed)}))

(defn load-plugin!
  "Load the installed plugin named by `opts`'s `:pluginId` or `:name` with the
  runtime status of its hooks, or nil when no such plugin is stored."
  {:malli/schema [:-> :map [:map
                            [:pluginId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name {:optional true} [:maybe :string]]]
                  [:maybe #'plugins/PluginDetail]]}
  [agent {:keys [pluginId name]}]
  (let [client (:postgres agent)
        stored (cond
                 (nil? client)
                 nil

                 (not (str/blank? (str pluginId)))
                 (load-plugin client (str pluginId))

                 (not (str/blank? (str name)))
                 (select-plugin client (str name)))]
    (some-> stored plugins/describe-plugin)))

(defn create-plugin!
  "Install a plugin and return it with its runtime status, reloading the
  daemon's plugin registry so its hooks take effect immediately.

  `plugin` holds a unique `:name`, the `:jarPath` of the jar that contains it,
  and its `:entryNamespace`; `:config`, `:enabled`, and the hook `:priority`
  are optional."
  {:malli/schema [:-> :map #'PluginInput #'plugins/PluginDetail]}
  [agent plugin]
  (let [installed (create-plugin (:postgres agent) plugin)]
    (tel/log! {:level :info
               :id    ::plugin-created
               :data  {:pluginId (:pluginId installed)
                       :name     (:name installed)}}
              "Installed plugin")
    (reload-plugins! agent)
    (plugins/describe-plugin installed)))

(defn update-plugin!
  "Replace the installed plugin named by `opts`'s `:pluginId` and return it
  with its runtime status, or nil when no such plugin is stored. The daemon's
  registry is reloaded so the change takes effect immediately."
  {:malli/schema [:-> :map [:map
                            [:pluginId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name :string]
                            [:jarPath :string]
                            [:entryNamespace :string]]
                  [:maybe #'plugins/PluginDetail]]}
  [agent {:keys [pluginId] :as plugin}]
  (when-not (str/blank? (str pluginId))
    (when-let [updated (update-plugin (:postgres agent)
                                     (str pluginId)
                                     (dissoc plugin :pluginId))]
      (tel/log! {:level :info
                 :id    ::plugin-updated
                 :data  {:pluginId (:pluginId updated)
                         :name     (:name updated)}}
                "Updated plugin")
      (reload-plugins! agent)
      (plugins/describe-plugin updated))))

(defn delete-plugin!
  "Delete the plugin named by `opts`'s `:pluginId` and reload the daemon's
  registry so its hooks stop running. Returns true when a plugin was deleted."
  {:malli/schema [:-> :map [:map
                            [:pluginId {:optional true}
                             [:maybe [:or :string :int]]]]
                  boolean?]}
  [agent {:keys [pluginId]}]
  (let [deleted? (and (not (str/blank? (str pluginId)))
                      (delete-plugin (:postgres agent) (str pluginId)))]
    (when deleted? (reload-plugins! agent))
    (boolean deleted?)))
