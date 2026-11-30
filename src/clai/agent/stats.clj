(ns clai.agent.stats
  "The agent's usage-statistics operation.

  Takes the agent map from `clai.agent.core/make-agent` first and an options
  map second -- the shape the daemon's HTTP layer and the REPL dispatch on.
  The statistics themselves are computed by `clai.daemon.postgres.stats`."
  (:require [clai.daemon.postgres.stats :as store]
            [clai.util]))

;; ---------------------------------------------------------------------------
;; Usage statistics
;; ---------------------------------------------------------------------------

(defn usage-stats!
  "Return usage statistics about the daemon's sessions and its tools.

  `opts` is unused; the statistics cover the whole database, not one session.
  The result holds `:overview` totals and averages, one `:tools` row per tool
  (call count, average characters returned, sessions that used it), and one
  `:sessions` row per session; see `clai.daemon.postgres.stats`."
  {:malli/schema [:-> :map [:map] #'store/Stats]}
  [agent _opts]
  (store/usage-stats (:postgres agent)))
