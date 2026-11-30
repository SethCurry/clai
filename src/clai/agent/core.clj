(ns clai.agent.core
  "The in-process `clai` agent: its configuration and the entry point for
  prompts.

  [[make-agent]] builds a plain configuration map that answers prompts with a
  chat model from one of the providers in `clai.agent.providers` (Ollama or
  OpenRouter), persists sessions in PostgreSQL via
  `clai.daemon.postgres.sessions`, and executes model tool calls through its
  own per-agent tool registry from `clai.agent.tools.registry`.

  A prompt runs through [[run-prompt!]], which appends it to the session and
  drives `clai.agent.chat/run-agent-loop`: the session history is sent to the
  provider that serves the agent's model, any tool calls the model requests
  are executed against the agent's registry and recorded, and the loop
  repeats until the model produces a final text reply (or the configured
  tool-round cap is reached). Tool activity and model reasoning stream to the
  caller as event-shaped maps from `clai.events.schema`.

  The storage-facing operations are functions of the agent map too, each in
  its own namespace under `clai.agent.*`:

    * `clai.agent.sessions`   -- create, load, list, rename, resume, and
                                 delete sessions.
    * `clai.agent.titles`     -- automatic titles for new sessions, from
                                 their first message.
    * `clai.agent.configs`    -- stored per-session agent configurations.
    * `clai.agent.plugins`    -- the plugins installed in PostgreSQL.
    * `clai.agent.git`        -- registered git repositories and worktrees.
    * `clai.agent.notes`      -- stored notes and their BM25 search.
    * `clai.agent.stats`     -- usage statistics about sessions and tools.

  Supporting pieces the loop leans on:

    * `clai.agent.chat`                    -- the conversation loop itself.
    * `clai.agent.system-prompt`           -- the system prompt a session
                                              opens with.
    * `clai.agent.providers`              -- provider selection and the
                                              provider-neutral chat turn.
    * `clai.agent.providers.ollama`       -- the Ollama HTTP client.
    * `clai.agent.providers.openrouter`   -- the OpenRouter HTTP client.
    * `clai.agent.providers.messages`     -- normalized assistant messages
                                              and tool-call helpers.
    * `clai.agent.providers.ollama.prompt` -- prompt/history conversion.
    * `clai.agent.compaction`             -- summarizing a session's
                                              conversation once its history
                                              outgrows a token budget.
    * `clai.agent.resources`              -- resource blocks rendered as text
                                              for the model.
    * `clai.agent.tools.registry`          -- immutable tool registries.
    * `clai.agent.tools.builtin`           -- the default built-in tools.
    * `clai.agent.tools.invoke`            -- running one model tool call.
    * `clai.config`                        -- config/env resolution for the
                                              agent's model, clients, tools, and
                                              chat options."
  (:require [clai.agent.chat :as chat]
            [clai.agent.providers :as providers]
            [clai.agent.providers.ollama.prompt :as ollama-prompt]
            [clai.agent.titles :as titles]
            [clai.agent.tools.builtin :as tools-builtin]
            [clai.agent.tools.registry :as tools-registry]
            [clai.config :as config]
            [clai.daemon.postgres.configs :as agent-configs]
            [clai.daemon.postgres.sessions :as sessions]
            [clai.events.schema :as events]
            [clai.plugins :as plugins]
            [clai.util :as util]
            [clojure.string :as str]
            [taoensso.telemere :as tel]))

;; ---------------------------------------------------------------------------
;; Agent tools
;; ---------------------------------------------------------------------------

(defn- base-registry
  "Build the tool registry described by `opts`, before config-driven
  narrowing.

  `:tool-registry` (or its `:tools` alias) may be a registry map, a
  collection of tool maps, or a collection of built-in ids. Absent, the
  built-ins are used."
  [opts]
  (if-some [provided (or (:tool-registry opts) (:tools opts))]
    (if (and (sequential? provided) (not-every? map? provided))
      (tools-registry/select-tools (tools-builtin/built-in-registry) provided)
      (tools-registry/make-registry provided))
    (tools-builtin/built-in-registry)))

(defn- resolve-tool-registry
  "Narrow the full `base-registry` to the ids in `cfg`'s `:tools` vector,
  when it has one. The full registry is kept so a session's agent
  configuration can select a different subset."
  [base-registry cfg]
  (cond-> base-registry
    (contains? cfg :tools) (tools-registry/select-tools (:tools cfg))))

(defn- available-registry
  "The full tool registry an agent's sessions pick from: the registry the agent
  was built with, before `cfg`'s `:tools` narrowed it, falling back to the
  built-ins."
  [agent]
  (or (:base-tool-registry agent)
      (:tool-registry agent)
      (tools-builtin/built-in-registry)))

(defn list-tools!
  "List the tools a session can enable, each with a one-line description.
  Returns `{:tools [{:id \"read_file\" :description \"...\"} ...]}`,
  sorted by id."
  {:malli/schema [:-> :map [:map] [:map [:tools [:vector #'tools-registry/ToolSummary]]]]}
  [agent _opts]
  {:tools (tools-registry/summaries (available-registry agent))})

;; ---------------------------------------------------------------------------
;; Session configuration
;; ---------------------------------------------------------------------------

(defn- session-agent-config
  "The stored configuration selected by `session`, or nil."
  [agent session]
  (when-let [config-id (:configId session)]
    (agent-configs/load-config (:postgres agent) (str config-id))))

(defn- apply-agent-config
  "Return `agent` with the settings in `config` applied over its defaults.

  A nil configuration is a no-op. Tool selection starts from the agent's full
  registry so a session configuration can choose any tool the daemon allows.
  A `:plugins` list in `config` replaces the agent's active plugins; nil means
  every enabled plugin and an empty list disables plugins.

  A configuration that names a `:model` also re-resolves the provider (and so
  the client) from that model, using [[make-agent]]'s `:default-provider` for
  model names that do not name one. A `:compact-after-tokens` budget replaces
  the agent's, so one session can compact eagerly while another uses a model
  with a larger context window."
  [agent config]
  (if (nil? config)
    agent
    (let [tool-registry (if (contains? config :tools)
                          (tools-registry/select-tools (available-registry agent)
                                                       (:tools config))
                          (:tool-registry agent))
          agent         (assoc agent
                               :max-rounds           (or (:max-tool-rounds config)
                                                         (:max-rounds agent))
                               :compact-after-tokens
                               (or (:compact-after-tokens config)
                                   (:compact-after-tokens agent))
                               :chat-opts            (merge
                                                      (:chat-opts agent)
                                                      (util/select-present
                                                       config
                                                       [:options :think :format]))
                               :tool-registry        tool-registry
                               :tool-specs           (tools-registry/specs tool-registry)
                               :plugins              (if (contains? config :plugins)
                                                       (:plugins config)
                                                       (:plugins agent)))]
      (if-let [model (:model config)]
        (merge agent
               (-> (providers/model-client (:clients agent)
                                           model
                                           (:default-provider agent))
                   (select-keys [:provider :model :client])))
        agent))))

;; ---------------------------------------------------------------------------
;; Prompt execution
;; ---------------------------------------------------------------------------

(defn- prompt-char-count
  "Total number of characters in the `:content` of `messages`."
  [messages]
  (transduce (map (comp count str :content)) + 0 messages))

(defn- send-reply!
  "Relay `text` as the prompt's final agent message and return the caller's
  stop reason. The `:agent-message-post` plugin hooks may replace the event
  update before it is sent."
  [on-update session text]
  (let [message {:role "assistant" :content (str text)}
        update  (plugins/agent-message-post
                 session
                 message
                 (events/text-event "agent_message" (str text)))]
    (chat/emit! on-update update)
    {:stopReason "end_turn"}))

(defn run-prompt!
  "Append `opts`'s `:prompt` to a session, drive the conversation to
  completion -- executing any tool calls the model makes along the way -- and
  relay the final reply through `:on-update`.

  The session's stored agent configuration (when it names a model) also
  selects the provider, so a session started on Ollama can be switched to an
  OpenRouter model and back just by changing its configuration.

  An untitled session's first prompt also names the session: the model is
  asked directly for a 1 to 5 word title (see `clai.agent.titles`), the title
  is stored on the session row, and the renamed summary is relayed through
  `:on-title`. That request is not part of the conversation, so the session
  history is exactly what the prompt and the reply put there.

  `opts` keys:

    :sessionId  the session to prompt.
    :prompt     a string or content blocks (see
                `clai.agent.providers.ollama.prompt/prompt->messages`).
    :on-update  optional callback receiving event-shaped updates while the
                prompt runs, including the final `agent_message`.
    :on-title   optional callback receiving the session summary once an
                untitled session has been named from its first prompt.

  Returns `{:stopReason \"end_turn\"}` so callers that mirror a chat protocol
  can use the result directly. An unknown session yields an explanatory
  agent message instead of throwing."
  {:malli/schema [:-> :map [:map
                            [:sessionId {:optional true} [:maybe :string]]
                            [:prompt {:optional true} :any]
                            [:on-update {:optional true} [:maybe fn?]]
                            [:on-title {:optional true} [:maybe fn?]]]
                  :map]}
  [agent {:keys [sessionId prompt on-update on-title]}]
  (let [postgres (:postgres agent)]
    (if-let [session (sessions/load-session postgres sessionId)]
      (let [agent         (apply-agent-config agent
                                              (session-agent-config agent session))
            session       (assoc session :plugins (:plugins agent))
            first-prompt? (titles/untitled-first-turn? session)
            incoming      (plugins/user-prompt-pre
                           session
                           (ollama-prompt/prompt->messages
                            prompt {:cwd (:cwd session)}))]
        (run! #(sessions/append-history postgres sessionId %) incoming)
        (run! #(sessions/append-history postgres sessionId %)
              (plugins/user-prompt-post session incoming))
        (tel/log! {:level :info
                   :id    ::prompt-received
                   :data  {:sessionId sessionId
                           :messages  (count incoming)
                           :chars     (prompt-char-count incoming)}}
                  "Received prompt")
        (when first-prompt?
          (titles/name-session! agent session on-title
                                (titles/prompt-text incoming)))
        (let [reply (chat/run-agent-loop sessionId
                                         (assoc agent
                                                :session   session
                                                :on-update on-update))]
          (tel/log! {:level :info
                     :id    ::prompt-complete
                     :data  {:sessionId sessionId
                             :chars     (count (str reply))}}
                    "Prompt complete")
          (send-reply! on-update session reply)))
      ;; Unknown session: tell the caller and bail.
      (do
        (tel/log! {:level :warn
                   :id    ::unknown-session-prompt
                   :data  {:sessionId sessionId}}
                  "Received prompt for unknown session")
        (send-reply! on-update nil (str "No session " sessionId))))))

;; ---------------------------------------------------------------------------
;; Agent configuration
;; ---------------------------------------------------------------------------

(defn- agent-clients
  "Build the agent's `{provider client}` map from `opts` and `cfg`.

  `cfg`'s `:ollama` and `:openrouter` sub-maps configure the two providers;
  all providers are always built, so a session whose stored agent
  configuration names a model from another provider can switch to it without
  rebuilding the agent. An explicit `:client` (or `:clients` entry) in `opts`
  replaces that provider's client, which is how tests and embedders pin a
  client."
  [opts cfg]
  (let [clients (or (:clients opts) (config/make-clients cfg))]
    (if-let [client (:client opts)]
      (assoc clients (:provider client) client)
      clients)))

(defn- build-agent
  "Resolve `opts` and the loaded config into the agent's configuration map.

  The map holds everything the prompt loop needs: the provider clients, the
  provider and model selected for this agent, the tool registry and its specs,
  the tool-round cap, the system prompt, the active plugin names, and extra
  chat options. It is plain data, so the operations in the sibling
  `clai.agent.*` namespaces are ordinary functions of it."
  [opts]
  (let [cfg                  (or (:cfg opts) (config/load-config))
        clients              (agent-clients opts cfg)
        default-provider     (config/resolve-provider cfg)
        model-spec           (providers/model-client
                              clients
                              (or (:model opts) (config/resolve-model cfg))
                              default-provider)
        provider             (:provider model-spec)
        model                (:model model-spec)
        client               (:client model-spec)
        postgres             (or (:postgres opts)
                                 (config/make-postgres-client cfg))
        base-tool-registry   (base-registry opts)
        tool-registry        (resolve-tool-registry base-tool-registry cfg)
        tool-specs           (tools-registry/specs tool-registry)
        max-rounds           (config/resolve-max-tool-rounds cfg)
        compact-after-tokens (config/resolve-compact-after-tokens cfg)
        sys-prompt           (:system-prompt cfg)
        chat-opts            (config/chat-options cfg)
        plugins              (or (:plugins opts) (:plugins cfg))]
    (tel/log! {:level :info
               :id    ::agent-configured
               :data  {:provider       provider
                       :model          model
                       :tools          (count tool-specs)
                       :max-rounds     max-rounds
                       :compact-after-tokens compact-after-tokens
                       :system-prompt? (some? sys-prompt)
                       :plugins        (if (nil? plugins) :all (count plugins))
                       :endpoint       (or (:host client) (:base-url client))}}
              "Configured clai agent")
    {:cfg                  cfg
     :clients              clients
     :client               client
     :provider             provider
     :default-provider     default-provider
     :postgres             postgres
     :model                model
     :base-tool-registry   base-tool-registry
     :tool-registry        tool-registry
     :tool-specs           tool-specs
     :max-rounds           max-rounds
     :compact-after-tokens compact-after-tokens
     :sys-prompt           sys-prompt
     :chat-opts            chat-opts
     :plugins              plugins
     :openproject          (:openproject cfg)}))

(defn make-agent
  "Build an in-process agent that answers prompts with a chat model.

  The model selects the provider: `openrouter:anthropic/claude-sonnet-4` and
  other namespaced ids go to OpenRouter, plain names to the default provider
  (see `clai.agent.providers/model-spec`). Both providers are configured from
  `cfg`, so one agent can serve sessions on either.

  Options (all optional; defaults come from `cfg` then the environment):

    :cfg            the loaded config map (`clai.config/load-config`).
                    Defaults to `(config/load-config)`.
    :clients        a `{provider client}` map to use instead of the one built
                    from `cfg` (`clai.agent.providers/make-clients`).
    :client         a single provider client that replaces its provider's entry
                    in `:clients`; useful for tests and embedding.
    :model          the model to chat with. Defaults to `cfg`'s `:model`, then
                    `CLAI_MODEL`, then `gemma3`. A `<provider>:` prefix pins the
                    provider.
    :tool-registry  the agent's tool registry (`{id tool}`), or a collection of
                    tool maps. A collection of built-in ids (e.g.
                    `[\"read_file\"]`) selects from the built-ins. Defaults to a
                    fresh built-in registry, so each agent owns its tools. The
                    `:tools` key is accepted as an alias. `cfg`'s `:tools`
                    vector further selects ids.
    :postgres       the `clai.daemon.postgres/Client` used for session storage.
                    Defaults to one built from `cfg`'s `:postgres` sub-map and
                    the environment. The storage schema is created lazily on
                    the first session operation (`clai.daemon.postgres.sessions`
                    ensures it).
    :plugins        plugin names (or ids) active for the agent's sessions, or
                    nil for every enabled plugin. Defaults to `cfg`'s
                    `:plugins`; an empty vector disables plugins.

  Sessions are compacted when their history is estimated to be over the
  token budget `cfg`'s `:compact-after-tokens` names (250000 by default, 0 to
  disable); see `clai.agent.compaction`. A stored agent configuration can
  override that budget per session.

  A new session can select a stored `agent_config` with `:configId`. That
  configuration's model (and therefore provider), system prompt, tool-round
  cap, chat options, response format, tool list, and active plugin list
  override the agent's defaults for as long as the session lives. A new session's system prompt is the selected
  configuration's `:system-prompt`, or the agent's configured prompt, followed
  by the contents of an `AGENTS.md` in the session's `cwd`, if one exists.
  System-prompt and message hooks run only for the active plugins; when the
  agent and its configuration both leave `:plugins` nil, every enabled plugin
  runs."
  ([] (make-agent nil))
  ([opts]
   (build-agent opts)))
