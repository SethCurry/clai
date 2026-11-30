(ns clai.agent.chat
  "The conversation loop: driving a session's history to a final reply.

  [[run-agent-loop]] sends the session's history to the provider that serves
  the agent's model (`clai.agent.providers.protocol/respond`), executes any
  tool calls the model requests against the agent's tool registry
  (`clai.agent.tools.invoke`), appends the results, and chats again -- until
  the model replies with a plain message or the configured tool-round cap is
  reached. Tool activity and model reasoning stream to the caller as
  event-shaped maps from `clai.events.schema`, through the `:on-update`
  callback (see [[emit!]]).

  The history each turn sends is [[chat-history]]: the session's recorded
  history, compacted first when it has grown past the agent's
  `:compact-after-tokens` budget (see `clai.agent.compaction`)."
  (:require [clai.agent.compaction :as compaction]
            [clai.agent.providers.messages :as messages]
            [clai.agent.providers.protocol :as protocol]
            [clai.agent.tools.invoke :as tool-invoke]
            [clai.agent.tools.registry :as tools-registry]
            [clai.daemon.postgres.sessions :as sessions]
            [clai.events.schema :as events]
            [clai.plugins :as plugins]
            [clai.util :as util]
            [clojure.string :as str]
            [taoensso.telemere :as tel])
  (:import [java.time Instant]))

;; ---------------------------------------------------------------------------
;; Streaming updates
;; ---------------------------------------------------------------------------

(defn emit!
  "Send `update` to the caller's `:on-update` callback when one is present."
  [on-update update]
  (when on-update
    (on-update update))
  update)

(defn- send-tool-call-started
  "Emit a running `tool_call` event announcing that `call` has started with
  parsed `args`. Returns the id used for the event."
  [on-update call args]
  (let [id (messages/tool-call-id call)]
    (emit! on-update
           {:type       "tool_call"
            :id         id
            :start_time (Instant/now)
            :input      args
            :name       (messages/tool-call-name call)
            :title      (messages/tool-call-title call)
            :status     "running"})
    id))

(defn- send-tool-call-output
  "Emit a running `tool_call` event carrying the output produced so far."
  [on-update id output]
  (emit! on-update {:type "tool_call" :id id :output (str output)}))

(defn- send-tool-call-finished
  "Emit the terminal `tool_call` event carrying the full result and a status
  of `completed` or `failed`."
  [on-update id result]
  (emit! on-update
         {:type   "tool_call"
          :id     id
          :output (str result)
          :status (messages/tool-result-status result)}))

(defn- send-thought
  "Relay the model's reasoning text in `msg` as an `agent_thought` event.
  Messages without non-blank thinking are ignored."
  [on-update msg]
  (let [thinking (:thinking msg)]
    (when-not (str/blank? (str thinking))
      (emit! on-update
             (events/text-event "agent_thought" (str thinking))))))

;; ---------------------------------------------------------------------------
;; Tool rounds
;; ---------------------------------------------------------------------------

(defn- session-tool-ctx
  "Build the context map handed to tool functions for `session-id`. Besides
  the `:cwd`, it carries the loop's live clients, provider, model, registry,
  storage client, and limits so tools like `spawn_agent` can run their own
  conversations -- possibly on another provider -- and `eval_clojure` can
  inspect the session it runs in."
  [session-id {:keys [postgres client clients provider default-provider model
                      tool-registry chat-opts max-rounds agent-depth
                      openproject]}]
  {:cwd              (:cwd (sessions/load-session postgres session-id))
   :session-id       session-id
   :postgres         postgres
   :client           client
   :clients          clients
   :provider         provider
   :default-provider default-provider
   :model            model
   :tool-registry    tool-registry
   :chat-opts        chat-opts
   :max-rounds       max-rounds
   :agent-depth      (long (or agent-depth 0))
   :openproject      openproject})

(defn- call-tool-ctx
  "Build the context for one tool call: the session context plus an
  `:on-output` callback that relays a tool's incremental output as running
  `tool_call` events.

  Tools that ignore `:on-output` -- every built-in but `run_command` -- are
  unaffected. The callback is omitted when there is nowhere to stream."
  [on-update call-id ctx]
  (if (and on-update call-id)
    (assoc ctx :on-output
           (fn [output]
             (send-tool-call-output on-update call-id output)))
    ctx))

(defn- execute-tool-call
  "Run one model tool call, streaming its activity to the caller, and return
  the `tool`-role history message recording its result."
  [on-update session-id ctx call]
  (let [tool-name (or (messages/tool-call-name call) "?")
        [id args] (tool-invoke/tool-call->id+args call)
        tool-id   (or id tool-name)
        call-id   (send-tool-call-started on-update call args)]
    (tel/log! {:level :info
               :id    ::tool-call
               :data  {:sessionId session-id
                       :tool      tool-name}}
              "Executing tool call")
    (let [result (tool-invoke/invoke (:tool-registry ctx)
                                     tool-id
                                     args
                                     (call-tool-ctx on-update call-id ctx))]
      (send-tool-call-finished on-update call-id result)
      (tool-invoke/tool-result-message call tool-id result))))

(defn- run-tool-round
  "Execute the tool calls in `msg` against the loop's tool registry, append the
  assistant message and each `tool`-role result to the session history, and
  return the updated history.

  Emits a running `tool_call` event as each call starts, incremental output
  events while it runs, and a terminal event when it completes. Does not
  contact the model; the caller chats again with the new history."
  [session-id msg {:keys [postgres on-update] :as opts}]
  (let [tool-calls (:tool_calls msg)
        ctx        (session-tool-ctx session-id opts)]
    ;; Record the assistant message (with its tool_calls) verbatim so the
    ;; model sees its own request in the next round.
    (sessions/append-history postgres session-id msg)
    (doseq [call tool-calls]
      (sessions/append-history postgres session-id
                               (execute-tool-call on-update session-id ctx call)))
    (tel/log! {:level :debug
               :id    ::tool-round-complete
               :data  {:sessionId session-id
                       :results   (count tool-calls)}}
              "Tool round complete")
    (sessions/session-history postgres session-id)))

;; ---------------------------------------------------------------------------
;; Agent loop
;; ---------------------------------------------------------------------------

(defn- chat-once
  "Send one non-streaming chat request for `history` through the session's
  provider client, logging the token usage the provider reported along with
  the turn.

  Returns `{:message <assistant message>}` on success or `{:error <text>}` on
  failure, so the loop can relay the failure to the caller instead of
  throwing."
  [session-id {:keys [client model tool-specs chat-opts]} history round]
  (tel/log! {:level :debug
             :id    ::chat-request
             :data  {:sessionId session-id
                     :round     round
                     :provider  (:provider client)
                     :model     model
                     :messages  (count history)
                     :tools     (count tool-specs)}}
            "Sending chat request")
  (try
    (let [{:keys [message usage]} (protocol/respond client
                                                    {:model     model
                                                     :history   history
                                                     :tools     tool-specs
                                                     :chat-opts chat-opts})]
      (when usage
        (tel/log! {:level :debug
                   :id    ::chat-usage
                   :data  {:sessionId    session-id
                           :round        round
                           :inputTokens  (:input-tokens usage)
                           :outputTokens (:output-tokens usage)
                           :cost         (:cost usage)}}
                  "Chat turn token usage"))
      {:message message})
    (catch Throwable e
      (tel/error! {:id   ::chat-request-failed
                   :data {:sessionId session-id
                          :round     round
                          :provider  (:provider client)
                          :model     model}}
                  e)
      {:error (str "Chat request failed: " (util/error-message e))})))

(defn- finish-reply
  "Record the assistant's final `msg` in the session history and return its
  text. The `:agent-message-pre` plugin hooks may replace the message before
  it is persisted."
  [postgres session msg round]
  (let [session-id (:sessionId session)
        message    (plugins/agent-message-pre
                    session
                    (cond-> {:role "assistant"
                             :content (or (:content msg) "")}
                      (not (str/blank? (str (:thinking msg))))
                      (assoc :thinking (str (:thinking msg)))))
        content    (str (or (:content message) ""))]
    (sessions/append-history postgres session-id message)
    (tel/log! {:level :debug
               :id    ::chat-response
               :data  {:sessionId session-id
                       :round     round
                       :chars     (count content)}}
              "Received chat response")
    content))

(defn- tool-round-cap-reply
  "Log that the loop hit its tool-round cap and return the text to relay."
  [session-id max-rounds]
  (tel/log! {:level :warn
             :id    ::tool-round-cap
             :data  {:sessionId session-id
                     :maxRounds max-rounds}}
            "Stopped after tool round cap without a final reply")
  (str "Stopped after " max-rounds
       " tool rounds without a final reply."))

(defn chat-history
  "The history to send for the next chat turn.

  Compacts the session first when its history has grown past the agent's token
  budget (see `clai.agent.compaction`): the summary is recorded as a compaction
  event -- the session's log is left intact, so reading it back ignores the
  messages the summary stands in for -- and a `session_compaction` update is
  relayed to the caller, so a client can show what they became."
  {:malli/schema [:-> :string [:map
                               [:postgres :any]
                               [:client :map]
                               [:model :string]
                               [:on-update {:optional true} [:maybe fn?]]]
                  [:vector :map]]}
  [session-id {:keys [postgres on-update] :as agent}]
  (let [history (sessions/session-history postgres session-id)]
    (if-let [{:keys [summary keep update]} (compaction/compact-history agent
                                                                      history)]
      (if-let [session (sessions/append-compaction postgres session-id
                                                   summary keep)]
        (do (emit! on-update update)
            (:history session))
        history)
      history)))

(defn run-agent-loop
  "Drive the chat conversation for `session-id` to completion.

  Starts from the current session history, sends it to the provider that
  serves `:model` with the agent's tool definitions, and loops: while the
  reply contains `tool_calls`, execute them against `:tool-registry`, append
  the results, and chat again. When the model replies with a plain message,
  record and return its content.

  `opts` is the agent map from `clai.agent.core/make-agent` (`:postgres`,
  `:client`, `:clients`, `:provider`, `:model`, `:tool-registry`,
  `:tool-specs`, `:chat-opts`, `:max-rounds`, `:compact-after-tokens`) plus
  the caller's `:on-update` callback and the loaded `:session` passed to the
  message plugin hooks.

  On error (HTTP failure or hitting the round cap) returns a descriptive
  string rather than throwing, so the caller can relay it to the user."
  [session-id {:keys [postgres tool-registry tool-specs max-rounds on-update]
               :as   opts}]
  (let [opts (assoc opts :tool-specs (or tool-specs
                                        (tools-registry/specs tool-registry)))]
    (loop [round 0]
      (if (>= round max-rounds)
        (tool-round-cap-reply session-id max-rounds)
        (let [history                 (chat-history session-id opts)
              {:keys [message error]} (chat-once session-id opts history round)]
          (if error
            error
            (do
              (send-thought on-update message)
              (if (messages/has-tool-calls? message)
                (do (run-tool-round session-id message opts)
                    (recur (inc round)))
                (finish-reply postgres (:session opts) message round)))))))))
