(ns clai.agent.git
  "Operations on the registered git repositories and worktrees.

  Each operation takes the agent map from `clai.agent.core/make-agent` first
  and an options map second -- the shape the daemon's HTTP layer and the REPL
  dispatch on. Repositories and worktrees are stored by
  `clai.daemon.postgres.git`; these operations are pure storage views, so
  the git work itself stays with the tools that operate on checked-out
  directories."
  (:require [clai.daemon.postgres.git :as store]
            [clai.util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Git repositories
;; ---------------------------------------------------------------------------

(defn list-git-repos!
  "List the registered git repositories. Returns `{:repos [repo ...]}`."
  {:malli/schema [:-> :map [:map] :map]}
  [agent _opts]
  (let [repos (store/list-repos (:postgres agent))]
    (tel/log! {:level :debug
               :id    ::git-repo-list
               :data  {:count (count repos)}}
              "Listed git repositories")
    {:repos repos}))

(defn load-git-repo!
  "Load one registered git repository by `:repoId` or `:name`, returning it
  or nil when no matching repository is stored."
  {:malli/schema [:-> :map [:map
                            [:repoId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name {:optional true} [:maybe :string]]]
                  [:maybe #'store/GitRepo]]}
  [agent {:keys [repoId name]}]
  (let [postgres (:postgres agent)]
    (cond
      (not (str/blank? (str repoId)))
      (store/load-repo postgres (str repoId))

      (not (str/blank? (str name)))
      (store/select-repo postgres (str name))

      :else nil)))

(defn create-git-repo!
  "Register a git repository and return it. `repo` holds a unique `:name` and
  the git `:url` to fetch from."
  {:malli/schema [:-> :map #'store/GitRepoInput #'store/GitRepo]}
  [agent repo]
  (let [saved (store/create-repo (:postgres agent) repo)]
    (tel/log! {:level :info
               :id    ::git-repo-created
               :data  {:repoId (:repoId saved)
                       :name   (:name saved)
                       :url    (:url saved)}}
              "Registered git repository")
    saved))

(defn update-git-repo!
  "Replace the name and URL of `opts`'s `:repoId` and return the updated
  repository, or nil when no such repository is stored."
  {:malli/schema [:-> :map [:map
                            [:repoId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:name :string]
                            [:url :string]]
                  [:maybe #'store/GitRepo]]}
  [agent {:keys [repoId] :as repo}]
  (when-not (str/blank? (str repoId))
    (when-let [updated (store/update-repo (:postgres agent)
                                          (str repoId)
                                          (dissoc repo :repoId))]
      (tel/log! {:level :info
                 :id    ::git-repo-updated
                 :data  {:repoId (:repoId updated)
                         :name   (:name updated)}}
                "Updated git repository")
      updated)))

(defn delete-git-repo!
  "Delete the repository named by `opts`'s `:repoId`, along with its
  worktrees. Returns true when a repository was deleted."
  {:malli/schema [:-> :map [:map
                            [:repoId {:optional true}
                             [:maybe [:or :string :int]]]]
                  boolean?]}
  [agent {:keys [repoId]}]
  (let [deleted? (and (not (str/blank? (str repoId)))
                      (store/delete-repo (:postgres agent) (str repoId)))]
    (tel/log! {:level (if deleted? :info :warn)
               :id    ::git-repo-deleted
               :data  {:repoId repoId :deleted? deleted?}}
              "Deleted git repository")
    (boolean deleted?)))

;; ---------------------------------------------------------------------------
;; Git worktrees
;; ---------------------------------------------------------------------------

(defn list-git-worktrees!
  "List recorded git worktrees, optionally limited to `:repoId`. Returns
  `{:worktrees [worktree ...]}`."
  {:malli/schema [:-> :map [:map
                            [:repoId {:optional true}
                             [:maybe [:or :string :int]]]]
                  :map]}
  [agent {:keys [repoId]}]
  (let [postgres  (:postgres agent)
        worktrees (if (str/blank? (str repoId))
                    (store/list-worktrees postgres)
                    (store/list-worktrees postgres (str repoId)))]
    (tel/log! {:level :debug
               :id    ::git-worktree-list
               :data  {:count  (count worktrees)
                       :repoId repoId}}
              "Listed git worktrees")
    {:worktrees worktrees}))

(defn load-git-worktree!
  "Load the git worktree named by `opts`'s `:worktreeId`, or nil when no such
  worktree is stored."
  {:malli/schema [:-> :map [:map
                            [:worktreeId {:optional true}
                             [:maybe [:or :string :int]]]]
                  [:maybe #'store/GitWorktree]]}
  [agent {:keys [worktreeId]}]
  (when-not (str/blank? (str worktreeId))
    (store/load-worktree (:postgres agent) (str worktreeId))))

(defn create-git-worktree!
  "Record a worktree checked out from a registered repository and return it.
  `worktree` holds the `:repoId`, `:branch`, and `:directory`."
  {:malli/schema [:-> :map #'store/GitWorktreeInput #'store/GitWorktree]}
  [agent worktree]
  (let [saved (store/create-worktree (:postgres agent) worktree)]
    (tel/log! {:level :info
               :id    ::git-worktree-created
               :data  {:worktreeId (:worktreeId saved)
                       :repoId     (:repoId saved)
                       :branch     (:branch saved)
                       :directory  (:directory saved)}}
              "Recorded git worktree")
    saved))

(defn update-git-worktree!
  "Replace the repository, branch, and directory of `opts`'s `:worktreeId`
  and return the updated worktree, or nil when no such worktree is stored."
  {:malli/schema [:-> :map [:map
                            [:worktreeId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:repoId [:or :string :int]]
                            [:branch :string]
                            [:directory :string]]
                  [:maybe #'store/GitWorktree]]}
  [agent {:keys [worktreeId] :as worktree}]
  (when-not (str/blank? (str worktreeId))
    (when-let [updated (store/update-worktree (:postgres agent)
                                              (str worktreeId)
                                              (dissoc worktree :worktreeId))]
      (tel/log! {:level :info
                 :id    ::git-worktree-updated
                 :data  {:worktreeId (:worktreeId updated)
                         :branch     (:branch updated)}}
                "Updated git worktree")
      updated)))

(defn delete-git-worktree!
  "Delete the worktree named by `opts`'s `:worktreeId`. Returns true when a
  worktree was deleted."
  {:malli/schema [:-> :map [:map
                            [:worktreeId {:optional true}
                             [:maybe [:or :string :int]]]]
                  boolean?]}
  [agent {:keys [worktreeId]}]
  (let [deleted? (and (not (str/blank? (str worktreeId)))
                      (store/delete-worktree (:postgres agent)
                                             (str worktreeId)))]
    (tel/log! {:level (if deleted? :info :warn)
               :id    ::git-worktree-deleted
               :data  {:worktreeId worktreeId :deleted? deleted?}}
              "Deleted git worktree")
    (boolean deleted?)))
