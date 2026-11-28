(ns clai-plugin-proxmox.plugin
  "A `clai` plugin that gives session namespaces shims for a Proxmox VE server.

  Proxmox's whole REST API is reachable from the `pvesh` CLI that every node
  ships, so the plugin needs nothing but SSH access to the server. For every
  session whose agent configuration selects the plugin, the
  `:namespace-builder` hook adds two things to the session namespace:

    pve           an alias of `clai-plugin-proxmox.pve`, so the REPL can call
                  (pve/nodes), (pve/guests), (pve/start-guest ...) and so on
    *pve-server*  the plugin's configuration, which those shims read as the
                  server to talk to

  The `:system-prompt` hook appends a short paragraph telling the model that
  the alias exists and which calls to start from.

  Load it as the entry namespace `clai-plugin-proxmox.plugin`. The configuration
  is the server the shims reach; only `:host` is required:

      {:host       \"pve.example.com\"       ; or \"root@pve.example.com\"
       :user       \"root\"                  ; optional, joins :host
       :port       22
       :identity   \"/home/me/.ssh/id_pve\"  ; ssh -i
       :ssh-options [\"-o\" \"StrictHostKeyChecking=accept-new\"]
       :pvesh      \"/usr/bin/pvesh\"        ; remote binary
       :ssh        \"ssh\"}                  ; local binary

  For example, from a REPL connected to the daemon:

      (plugins-store/create-plugin
       client
       {:name           \"proxmox\"
        :jarPath        \"/absolute/path/to/clai-plugin-proxmox.jar\"
        :entryNamespace \"clai-plugin-proxmox.plugin\"
        :config         {:host \"pve.example.com\" :user \"root\"}})"
  (:require [clai-plugin-proxmox.pve :as pve]
            [clai-plugin-proxmox.ssh :as ssh]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Configuration
;; ---------------------------------------------------------------------------

(defn server-config
  "Check the plugin `config` and return it as the [[pve/Server]] the shims use.

  Throws an `ex-info` when the configuration does not name a `:host`, which the
  plugin loader reports as a plugin that failed to load -- earlier than a
  session discovering it on the first call."
  {:malli/schema [:-> [:maybe :map] #'pve/Server]}
  [config]
  (let [server (or config {})]
    (when (str/blank? (str (:host server)))
      (throw (ex-info (str "The proxmox plugin needs a :host, for example "
                           "{:host \"pve.example.com\" :user \"root\"}")
                      {:config config})))
    server))

;; ---------------------------------------------------------------------------
;; Session namespaces
;; ---------------------------------------------------------------------------

(defn- intern-server!
  "Intern `server` in namespace `ns` as its `*pve-server*` Var and mark the Var
  dynamic, so a session can also `binding` it. Returns the Var.

  A refer of the same name inherited from `user` is dropped first; `intern`
  cannot replace a refer, only an interned Var."
  [ns server]
  (let [sym pve/server-var-name]
    (when-let [existing (get (ns-map ns) sym)]
      (when-not (and (var? existing)
                     (identical? ns (.ns ^clojure.lang.Var existing)))
        (ns-unmap ns sym)))
    (let [v (intern ns sym server)]
      (.setDynamic ^clojure.lang.Var v true)
      (alter-meta! v assoc
                   :dynamic true
                   :doc (str "The Proxmox VE server of this clai session "
                             "namespace, seeded by the proxmox plugin; the "
                             "pve shims use it unless a call passes :server."))
      v)))

(defn seed-namespace!
  "Make the Proxmox shims available in session namespace `ns`: alias `pve` to
  `clai-plugin-proxmox.pve` and intern `server` as the namespace's
  `*pve-server*`. Returns the namespace.

  This is what the `:namespace-builder` hook calls, so a session whose agent
  configuration does not select the plugin never sees the alias."
  {:malli/schema [:-> [:fn #(instance? clojure.lang.Namespace %)]
                  #'pve/Server
                  [:fn #(instance? clojure.lang.Namespace %)]]}
  [ns server]
  (.addAlias ^clojure.lang.Namespace ns 'pve (the-ns 'clai-plugin-proxmox.pve))
  (intern-server! ns server)
  ns)

;; ---------------------------------------------------------------------------
;; System prompt
;; ---------------------------------------------------------------------------

(defn prompt-note
  "The system-prompt paragraph that tells the model which Proxmox shims the
  session namespace has and how to call them. It names the server the shims
  reach, from `server`'s SSH target."
  {:malli/schema [:-> #'pve/Server :string]}
  [server]
  (str "## Proxmox VE\n\n"
       "This REPL reaches the Proxmox VE server at " (ssh/target server)
       " through the `pve` alias, which runs `pvesh` there over SSH. Start with "
       "(pve/nodes), (pve/cluster-status), (pve/resources) and (pve/guests): "
       "the last two list every VM, container, storage, and node with its "
       ":node, :vmid, :type and :status. Read one guest with "
       "(pve/guest-status node vmid) and (pve/guest-config node vmid), passing "
       "{:kind :ct} for a container, and change it with (pve/start-guest ...), "
       "(pve/stop-guest ...), (pve/shutdown-guest ...), (pve/reboot-guest ...), "
       "(pve/snapshots ...), (pve/create-snapshot ...) and "
       "(pve/rollback-snapshot ...). An action returns a task UPID, and "
       "(pve/wait-for-task upid) blocks until Proxmox finishes it and returns "
       "the task's :exitstatus. Calls return parsed data and throw on failure; "
       "any other endpoint is one (pve/call! :get (pve/path ...)) away."))

;; ---------------------------------------------------------------------------
;; Plugin descriptor
;; ---------------------------------------------------------------------------

(defn plugin
  "Build the plugin descriptor from the plugin's JSON `config`.

  The configuration is passed through [[server-config]]. The returned
  descriptor seeds `pve` and `*pve-server*` into each session namespace built
  for a session that selects the plugin, and appends [[prompt-note]] to the
  system prompt."
  {:malli/schema [:-> [:maybe :map] :map]}
  [config]
  (let [server (server-config config)]
    {:description "Injects Proxmox VE CLI shims (pvesh over SSH) into session namespaces."
     :version     "1.0.0"
     :hooks
     {:namespace-builder
      (fn [ctx next]
        (seed-namespace! (next ctx) server))
      :system-prompt
      (fn [ctx next]
        (let [prompt (next ctx)]
          (if (str/blank? prompt)
            (prompt-note server)
            (str prompt "\n\n" (prompt-note server)))))}}))
