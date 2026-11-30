(ns clai.agent.configs
  "Operations on the stored agent configurations.

  An agent configuration is a stored set of per-session overrides: model (and
  so provider), system prompt, tool-round cap, chat options, response format,
  tool list, and active plugins. See `clai.daemon.postgres.configs` for the
  rows and `clai.agent.core/make-agent` for how a session's selected
  configuration is applied.

  Each operation takes the agent map from `clai.agent.core/make-agent` first
  and an options map second -- the shape the daemon's HTTP layer and the REPL
  dispatch on."
  (:require [clai.daemon.postgres.configs :as store]
            [clai.util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Agent configuration operations
;; ---------------------------------------------------------------------------

(defn list-agent-configs!
  "List the stored agent configurations. Returns `{:configs [config ...]}`."
  {:malli/schema [:-> :map [:map] :map]}
  [agent _opts]
  (let [configs (store/list-configs (:postgres agent))]
    (tel/log! {:level :debug
               :id    ::agent-config-list
               :data  {:count (count configs)}}
              "Listed agent configurations")
    {:configs configs}))

(defn load-agent-config!
  "Load one stored agent configuration by `:configId` or `:name`, returning
  it or nil when no matching configuration exists."
  {:malli/schema [:-> :map [:map
                            [:configId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name {:optional true} [:maybe :string]]]
                  [:maybe :map]]}
  [agent {:keys [configId name]}]
  (let [postgres (:postgres agent)]
    (cond
      (not (str/blank? (str configId)))
      (store/load-config postgres (str configId))

      (not (str/blank? (str name)))
      (store/select-config postgres (str name))

      :else nil)))

(defn create-agent-config!
  "Create a stored agent configuration and return it."
  {:malli/schema [:-> :map #'store/AgentConfigInput :map]}
  [agent config]
  (let [config (store/create-config (:postgres agent) config)]
    (tel/log! {:level :info
               :id    ::agent-config-created
               :data  {:configId (:configId config)
                       :name     (:name config)}}
              "Created agent configuration")
    config))

(defn update-agent-config!
  "Replace the stored agent configuration named by `opts`'s `:configId`.

  Returns the updated configuration, or nil when no such configuration
  exists."
  {:malli/schema [:-> :map [:map
                            [:configId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name {:optional true} :string]]
                  [:maybe :map]]}
  [agent {:keys [configId] :as config}]
  (when-not (str/blank? (str configId))
    (when-let [updated (store/update-config (:postgres agent)
                                            (str configId)
                                            (dissoc config :configId))]
      (tel/log! {:level :info
                 :id    ::agent-config-updated
                 :data  {:configId (:configId updated)
                         :name     (:name updated)}}
                "Updated agent configuration")
      updated)))

(defn delete-agent-config!
  "Delete the stored agent configuration named by `opts`'s `:configId`.

  Returns true when a configuration was deleted, false when none matched."
  {:malli/schema [:-> :map [:map
                            [:configId {:optional true}
                             [:maybe [:or :string :int]]]]
                  boolean?]}
  [agent {:keys [configId]}]
  (let [deleted? (and (not (str/blank? (str configId)))
                      (store/delete-config (:postgres agent)
                                           (str configId)))]
    (tel/log! {:level (if deleted? :info :warn)
               :id    ::agent-config-deleted
               :data  {:configId configId
                       :deleted? deleted?}}
              "Deleted agent configuration")
    (boolean deleted?)))
