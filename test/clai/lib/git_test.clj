(ns clai.lib.git-test
  "Tests for the registered git repository and worktree wrappers in
  `clai.lib.git`: each operation must pass its arguments to the PostgreSQL
  storage layer and return what the store returns."
  (:require [clai.daemon.postgres.git :as store]
            [clai.lib.git :as git]
            [clai.test-support :refer [quiet-logs]]
            [clojure.test :refer :all]))

(use-fixtures :once quiet-logs)

(deftest git-registry-wrappers-delegate-to-storage
  (let [agent {:postgres :fake-postgres}
        repo  {:repoId "1" :name "clai" :url "https://example.com/clai.git"}
        worktree {:worktreeId "3"
                  :repoId     "1"
                  :repoName   "clai"
                  :repoUrl    "https://example.com/clai.git"
                  :branch     "main"
                  :directory  "/tmp/clai"}]
    (with-redefs [store/list-repos      (fn [client]
                                          (is (= :fake-postgres client))
                                          [repo])
                  store/load-repo       (fn [_ repo-id]
                                          (when (= "1" repo-id) repo))
                  store/select-repo     (fn [_ name]
                                          (when (= "clai" name) repo))
                  store/create-repo     (fn [_ input]
                                          (is (= {:name "clai" :url "u"} input))
                                          (assoc repo :name "clai" :url "u"))
                  store/update-repo     (fn [_ repo-id input]
                                          (when (= "1" repo-id)
                                            (merge repo input)))
                  store/delete-repo     (fn [_ repo-id]
                                          (= "1" repo-id))
                  store/list-worktrees  (fn ([_]
                                           [worktree])
                                          ([_ repo-id]
                                           (if (= "1" repo-id)
                                             [worktree]
                                             [])))
                  store/load-worktree   (fn [_ worktree-id]
                                          (when (= "3" worktree-id) worktree))
                  store/create-worktree (fn [_ input]
                                          (is (= {:repoId    "1"
                                                  :branch    "main"
                                                  :directory "/tmp/clai"}
                                                 input))
                                          worktree)
                  store/update-worktree (fn [_ worktree-id input]
                                          (when (= "3" worktree-id)
                                            (merge worktree input)))
                  store/delete-worktree (fn [_ worktree-id]
                                          (= "3" worktree-id))]
      (is (= {:repos [repo]} (git/list-git-repos! agent {})))
      (is (= repo (git/load-git-repo! agent {:repoId "1"})))
      (is (= repo (git/load-git-repo! agent {:name "clai"})))
      (is (nil? (git/load-git-repo! agent {})))
      (is (= "u" (:url (git/create-git-repo! agent {:name "clai" :url "u"}))))
      (is (= "renamed" (:name (git/update-git-repo!
                               agent {:repoId "1" :name "renamed" :url "u"}))))
      (is (nil? (git/update-git-repo! agent {:repoId "9" :name "x" :url "u"})))
      (is (true? (git/delete-git-repo! agent {:repoId "1"})))
      (is (false? (git/delete-git-repo! agent {:repoId "9"})))

      (is (= {:worktrees [worktree]} (git/list-git-worktrees! agent {})))
      (is (= {:worktrees [worktree]}
             (git/list-git-worktrees! agent {:repoId "1"})))
      (is (= [] (:worktrees (git/list-git-worktrees! agent {:repoId "2"}))))
      (is (= worktree (git/load-git-worktree! agent {:worktreeId "3"})))
      (is (= worktree
             (git/create-git-worktree! agent {:repoId    "1"
                                             :branch    "main"
                                             :directory "/tmp/clai"})))
      (is (= "dev" (:branch (git/update-git-worktree!
                             agent {:worktreeId "3"
                                    :repoId      "1"
                                    :branch      "dev"
                                    :directory   "/tmp/clai"}))))
      (is (nil? (git/update-git-worktree!
                 agent {:worktreeId "9"
                        :repoId      "1"
                        :branch      "dev"
                        :directory   "/tmp/clai"})))
      (is (true? (git/delete-git-worktree! agent {:worktreeId "3"})))
      (is (false? (git/delete-git-worktree! agent {:worktreeId "9"}))))))
