(ns clai.session.titles
  "Automatic titles for new sessions.

  A session is named from its first message: [[generate-title]] asks the model
  the session chats with for a 1 to 5 word title, in one direct provider call.
  [[name-session!]] stores the generated title on the session row and relays
  the renamed summary; `clai.agent.core/run-prompt!` calls it for an
  untitled session's first prompt.

  Models do not always obey a request for a bare title, so [[clean-title]]
  normalizes the reply: the first non-blank line, without quoting, list
  markers, or trailing punctuation, truncated to five words.

      (require '[clai.session.titles :as titles])

      (titles/clean-title \"\\\"Fix the flaky CI build.\\\"\")
      ;; => \"Fix the flaky CI build\""
  (:require [clai.providers.protocol :as protocol]
            [clai.session.events :as events]
            [clai.session.operations :as session]
            [clai.util :as util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Title shape
;; ---------------------------------------------------------------------------

(def max-title-words
  5)

(def max-prompt-chars
  2000)

(def instruction
  "The instruction that turns a session's first message into a title."
  (str "Write a title for this chat session in 1 to 5 words. "
       "Use the language of the message and name what the session is about. "
       "Reply with the title only: no quotes, no trailing punctuation, "
       "no explanation."))

;; ---------------------------------------------------------------------------
;; Request
;; ---------------------------------------------------------------------------

(defn- clip
  "`text` limited to [[max-prompt-chars]] characters, marked as truncated."
  {:malli/schema [:-> :string :string]}
  [text]
  (if (<= (count text) max-prompt-chars)
    text
    (str (subs text 0 max-prompt-chars) "…")))

(defn- title-history
  "The one-message history asking the model to name a session whose first
  message is `text`."
  {:malli/schema [:-> :string [:vector :map]]}
  [text]
  [{:role "user" :content (str instruction "\n\n" (clip text))}])

;; ---------------------------------------------------------------------------
;; Reply parsing
;; ---------------------------------------------------------------------------

(defn- strip-markup
  "Remove the list markers, quoting, and trailing punctuation a model wraps a
  title in."
  {:malli/schema [:-> :string :string]}
  [text]
  (-> text
      ;; List markers first, so a numbered title keeps its own digits.
      (str/replace #"^(?:[#>*-]+\s+|\d+[.)]\s+)+" "")
      (str/replace #"^[\s\"'`*_#\[]+" "")
      (str/replace #"[\s\"'`*_#\]]+$" "")
      (str/replace #"[\s.,:;]+$" "")
      str/trim))

(defn clean-title
  "The usable title inside a model's `reply` to a title request."
  {:malli/schema [:-> :any [:maybe :string]]}
  [reply]
  (when-let [line (->> (events/content->text reply)
                       str/split-lines
                       (map str/trim)
                       (remove str/blank?)
                       first)]
    (->> (str/split (strip-markup (str/replace line #"\s+" " ")) #"\s+")
         (take max-title-words)
         (str/join " ")
         not-empty)))

;; ---------------------------------------------------------------------------
;; Title generation
;; ---------------------------------------------------------------------------

(defn generate-title
  "Ask the model behind `agent` for a 1 to 5 word title describing `prompt`.

  `agent` is the agent map from `clai.agent.core/make-agent`, after any
  session configuration is applied, so the title uses the same provider and
  model the session chats with. The request goes straight to the provider:
  no tools are offered and nothing is read from or written to the session's
  history.

  `prompt` is the session's first message, as a string or as event content
  blocks. Returns the cleaned title, or nil when the prompt is blank or the
  model's reply holds nothing usable."
  {:malli/schema [:-> [:map [:client :map] [:model :string]] :any [:maybe :string]]}
  [agent prompt]
  (let [text (str/trim (events/content->text prompt))]
    (when-not (str/blank? text)
      (->> (protocol/complete (:client agent)
                              {:model   (:model agent)
                               :history (title-history text)})
           :content
           clean-title))))

;; ---------------------------------------------------------------------------
;; Naming a session from its first prompt
;; ---------------------------------------------------------------------------

(defn untitled-first-turn?
  "True when `session` has no title and its history holds nothing but the
  opening system prompt, so the prompt about to run is its first message."
  {:malli/schema [:-> :map boolean?]}
  [session]
  (and (str/blank? (str (:title session)))
       (not-any? (fn [message]
                   (contains? #{"user" "assistant"} (:role message)))
                 (:history session))))

(defn prompt-text
  "The text carried by a prompt's `messages`, joined for titling. Resource
  links and other non-text blocks contribute whatever text they hold."
  {:malli/schema [:-> [:sequential :map] :string]}
  [messages]
  (->> messages
       (map (comp events/content->text :content))
       (remove str/blank?)
       (str/join "\n\n")))

(defn name-session!
  "Generate and store a title for `session` from the `text` of its first
  prompt, then relay the renamed summary to `on-title`.

  Only ever called for an untitled session's first prompt. The title request
  is a direct provider call made by [[generate-title]]: it reads nothing from
  the session and records nothing, so naming a session adds no events to its
  history. A failure -- no usable reply, a provider error -- is logged and
  ignored: a missing title is not worth failing a prompt over.

  Returns the renamed session summary, or nil when the session stayed
  untitled."
  {:malli/schema [:-> :map :map [:maybe fn?] :string [:maybe :map]]}
  [agent session on-title text]
  (try
    (when-let [title (generate-title agent text)]
      (when-let [summary (session/rename-session!
                          agent
                          {:sessionId (:sessionId session)
                           :title     title})]
        (tel/log! {:level :info
                   :id    ::session-titled
                   :data  {:sessionId (:sessionId session)
                           :title     (:title summary)}}
                  "Named session from its first prompt")
        (when on-title (on-title summary))
        summary))
    (catch Throwable e
      (tel/log! {:level :warn
                 :id    ::session-title-failed
                 :data  {:sessionId (:sessionId session)
                         :error     (util/error-message e)}}
                "Could not name the session")
      nil)))
