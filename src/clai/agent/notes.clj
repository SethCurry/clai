(ns clai.agent.notes
  "Operations on the stored notes.

  Each operation takes the agent map from `clai.agent.core/make-agent` first
  and an options map second -- the shape the daemon's HTTP layer and the REPL
  dispatch on. Notes, their links, and their BM25 search are stored and
  resolved by `clai.daemon.postgres.notes`."
  (:require [clai.daemon.postgres.notes :as store]
            [clai.util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Note operations
;; ---------------------------------------------------------------------------

(defn list-notes!
  "List the stored notes, most recently updated first. Returns
  `{:notes [note ...]}`."
  {:malli/schema [:-> :map [:map] :map]}
  [agent _opts]
  (let [stored (store/list-notes (:postgres agent))]
    (tel/log! {:level :debug
               :id    ::note-list
               :data  {:count (count stored)}}
              "Listed notes")
    {:notes stored}))

(defn load-note!
  "Load the note named by `opts`'s `:noteId` with its links and backlinks, or
  nil when no such note is stored."
  {:malli/schema [:-> :map [:map
                            [:noteId {:optional true}
                             [:maybe [:or :string :int]]]]
                  [:maybe #'store/NoteDetail]]}
  [agent {:keys [noteId]}]
  (when-not (str/blank? (str noteId))
    (store/load-note (:postgres agent) (str noteId))))

(defn create-note!
  "Store a new note and return it with its links. `note` holds a mandatory
  `:title` and `:content`; the content references other notes by title, as in
  `[[BM25 ranking]]`, and the returned note resolves those references."
  {:malli/schema [:-> :map #'store/NoteInput #'store/NoteDetail]}
  [agent note]
  (let [saved (store/create-note (:postgres agent) note)]
    (tel/log! {:level :info
               :id    ::note-created
               :data  {:noteId (:noteId saved)
                       :title  (:title saved)}}
              "Created note")
    saved))

(defn update-note!
  "Replace the title and content of `opts`'s `:noteId` and return the updated
  note with its re-resolved links, or nil when no such note is stored."
  {:malli/schema [:-> :map [:map
                            [:noteId {:optional true}
                             [:maybe [:or :string :int]]]
                            [:title :string]
                            [:content :string]]
                  [:maybe #'store/NoteDetail]]}
  [agent {:keys [noteId] :as note}]
  (when-not (str/blank? (str noteId))
    (when-let [updated (store/update-note (:postgres agent)
                                          (str noteId)
                                          (dissoc note :noteId))]
      (tel/log! {:level :info
                 :id    ::note-updated
                 :data  {:noteId (:noteId updated)
                         :title  (:title updated)}}
                "Updated note")
      updated)))

(defn delete-note!
  "Delete the note named by `opts`'s `:noteId`. Returns true when a note was
  deleted."
  {:malli/schema [:-> :map [:map
                            [:noteId {:optional true}
                             [:maybe [:or :string :int]]]]
                  boolean?]}
  [agent {:keys [noteId]}]
  (let [deleted? (and (not (str/blank? (str noteId)))
                      (store/delete-note (:postgres agent) (str noteId)))]
    (tel/log! {:level (if deleted? :info :warn)
               :id    ::note-deleted
               :data  {:noteId noteId :deleted? deleted?}}
              "Deleted note")
    (boolean deleted?)))

(defn search-notes!
  "Search the stored notes and return `{:notes [note ...]}`, most relevant
  first. `opts` holds the query `:q` and an optional `:limit`."
  {:malli/schema [:-> :map [:map
                            [:q {:optional true} [:maybe :string]]
                            [:limit {:optional true}
                             [:maybe [:or :string :int]]]]
                  :map]}
  [agent {:keys [q limit]}]
  (let [found (store/search-notes (:postgres agent)
                                  {:q     (str q)
                                   :limit (when (some? limit) (parse-long (str limit)))})]
    (tel/log! {:level :debug
               :id    ::note-search
               :data  {:q (str q) :count (count found)}}
              "Searched notes")
    {:notes found}))
