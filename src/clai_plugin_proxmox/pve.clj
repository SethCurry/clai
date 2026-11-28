(ns clai-plugin-proxmox.pve
  "REPL-friendly shims for a Proxmox VE server, driven through `pvesh`.

  Every Proxmox node ships `pvesh`, a CLI for the server's whole REST API, so
  one shim is one non-interactive command: `ssh <host> pvesh <method> <path>`.
  The `clai-plugin-proxmox.plugin` namespace interns the server configuration
  into each session namespace and aliases this namespace as `pve`, which makes
  the server implicit at the REPL:

      (pve/nodes)                                  ; the cluster's nodes
      (pve/resources)                              ; VMs, containers, storage, nodes
      (->> (pve/guests)
           (filter #(= \"stopped\" (:status %)))
           (mapv :name))
      (pve/guest-status \"pve\" 100)               ; one VM on node \"pve\"
      (pve/guest-status \"pve\" 101 {:kind :ct})   ; a container
      (pve/start-guest \"pve\" 100)                ;=> \"UPID:pve:...\"
      (pve/wait-for-task \"UPID:pve:...\")

  The server comes from the calling namespace's `*pve-server*` Var (which the
  plugin interns) and then from [[*server*]]; every function that talks to a
  server also accepts `:server` for a one-off override:

      (pve/nodes {:server {:host \"pve2.example.com\"}})

  Responses are the JSON that `pvesh` prints, parsed into Clojure maps and
  vectors with keyword keys. A failed command throws an `ex-info` carrying the
  command, exit code, stdout, and stderr; [[call]] returns the result map
  instead, so a caller that wants to branch on a failure can.

  Nothing here hides the API from you: [[path]] and [[param-args]] build the
  path and the `--key value` options, so any endpoint the helpers do not cover
  is one [[call]] away:

      (pve/call! :get (pve/path :nodes \"pve\" :subscription))
      (pve/call! :set (pve/path :cluster :options)
                 {:params {:keyboard \"de\"}})"
  (:refer-clojure :exclude [get set])
  (:require [cheshire.core :as json]
            [clai-plugin-proxmox.ssh :as ssh]
            [clai.shell.cli :as cli]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Configuration
;; ---------------------------------------------------------------------------

(def default-pvesh
  "The `pvesh` binary used when a server does not name one. A full path is
  worth setting when the remote login shell's `PATH` does not include `/usr/bin`."
  "pvesh")

(def Server
  "How to reach a Proxmox server: the SSH connection from
  `clai-plugin-proxmox.ssh/Server`, plus the remote `pvesh` binary."
  [:merge
   ssh/Server
   [:map
    [:pvesh {:optional true} [:maybe ssh/NonBlankString]]]])

(def server-var-name
  "Name of the Var a session namespace interns for its Proxmox server: the
  plugin writes it, and [[configured-server]] and the plugin both read it by
  this name."
  '*pve-server*)

(def ^:dynamic *server*
  "Process-wide fallback Proxmox server for calls made outside a session
  namespace, which has its own `*pve-server*`. Bind it to work against a
  server from a plain REPL:

      (binding [pve/*server* {:host \"pve.example.com\"}]
        (pve/nodes))

  A session namespace's own server wins, and `:server` in a call's options
  wins over both."
  nil)

(defn- namespace-server-var
  "The `*pve-server*` Var interned in the calling namespace, or nil when the
  plugin did not seed it."
  []
  (let [v (clojure.core/get (ns-interns *ns*) server-var-name)]
    (when (var? v) v)))

(defn configured-server
  "The Proxmox server used by calls without an explicit `:server`: the calling
  namespace's `*pve-server*`, otherwise [[*server*]]. Throws an `ex-info` when
  neither is set."
  {:malli/schema [:-> #'Server]}
  []
  (or (some-> (namespace-server-var) var-get)
      *server*
      (throw (ex-info (str "No Proxmox server configured: the plugin interns "
                           "*pve-server* in session namespaces, and elsewhere "
                           "pve/*server* has to be bound")
                      {:var (str server-var-name)}))))

(defn server
  "The Proxmox server a call would use: `:server` from `opts` when given,
  otherwise [[configured-server]]. Call it to see which host the shims reach."
  {:malli/schema [:-> [:? [:maybe :map]] #'Server]}
  ([] (configured-server))
  ([opts] (or (:server opts) (configured-server))))

;; ---------------------------------------------------------------------------
;; Command construction
;; ---------------------------------------------------------------------------

(defn path
  "Build a `pvesh` API path from `segments`: `/nodes/pve/qemu/100/status`.

  Segments are rendered with `clai.shell.cli/arg->string`, blank segments are
  dropped, a leading `/` is not doubled, and a nested collection is flattened,
  so a path can be built from values read out of a resource map:

      (path :nodes (:node resource) :qemu (:vmid resource) :status)
      (path [\"/nodes\" \"pve\"])   ;=> \"/nodes/pve\""
  {:malli/schema [:-> [:* :any] :string]}
  [& segments]
  (let [parts (->> segments
                   (mapcat #(if (sequential? %) % [%]))
                   (map cli/arg->string)
                   (remove str/blank?))]
    (str "/" (str/replace (str/join "/" parts) #"^/+" ""))))

(defn param-args
  "Render API `params` as `pvesh` command-line options: `--key value` for each
  entry, one pair per element for a sequential value, `1`/`0` for a boolean,
  and nothing at all for nil.

  Keys are sorted by name, so the same call always produces the same command
  line, which makes a failure or a test easy to read.

      (param-args {:memory 2048 :onboot true})
      ;; => [\"--memory\" \"2048\" \"--onboot\" \"1\"]"
  {:malli/schema [:-> [:maybe [:map-of [:or :keyword :string] :any]]
                  [:sequential :string]]}
  [params]
  (->> (or params {})
       (sort-by (comp str key))
       (mapcat (fn [[k v]]
                 (let [flag (str "--" (cli/arg->string k))]
                   (cond
                     (nil? v)        []
                     (boolean? v)    [flag (if v "1" "0")]
                     (sequential? v) (into []
                                           (mapcat (fn [x]
                                                     [flag (cli/arg->string x)]))
                                           v)
                     :else           [flag (cli/arg->string v)]))))
       vec))

(defn kind-segment
  "The API path segment for guest `kind`: `\"qemu\"` for a VM (`:vm`, `:qemu`)
  and `\"lxc\"` for a container (`:ct`, `:lxc`)."
  {:malli/schema [:-> [:or :keyword :string] [:enum "qemu" "lxc"]]}
  [kind]
  (if (#{"ct" "lxc"} (cli/arg->string kind)) "lxc" "qemu"))

(defn guest-path
  "The API path of guest `vmid` on `node`, optionally followed by `segments`.

      (guest-path :vm \"pve\" 100)                        ;=> \"/nodes/pve/qemu/100\"
      (guest-path :ct \"pve\" 101 :status)               ;=> \"/nodes/pve/lxc/101/status\"
      (guest-path :vm \"pve\" 100 :snapshot \"before\")  ;=> \".../qemu/100/snapshot/before\"

  The kind comes first because the remaining segments vary in number."
  {:malli/schema [:-> [:or :keyword :string] :any :any [:* :any] :string]}
  [kind node vmid & segments]
  (apply path :nodes node (kind-segment kind) vmid segments))

(defn command
  "The remote argv of one API call: the server's `:pvesh` binary, `method`,
  the API `path`, and `params` rendered as `--key value` pairs.

  JSON output is requested unless `params` asks for another `:output-format`."
  {:malli/schema [:-> #'Server [:or :keyword :string] :any [:maybe :map]
                  [:sequential :string]]}
  [server method api-path params]
  (into [(or (:pvesh server) default-pvesh)
         (cli/arg->string method)
         (path api-path)]
        (param-args (merge {:output-format "json"} params))))

;; ---------------------------------------------------------------------------
;; Runner
;; ---------------------------------------------------------------------------

(defn- parse-json
  "Parse `pvesh`'s JSON output into maps and vectors with keyword keys,
  returning nil for blank output, which is how a call with no response arrives."
  [text]
  (when-not (str/blank? (str text))
    (json/parse-string (str text) true)))

(defn call
  "Run one `pvesh` call on the Proxmox server and return the result map from
  `clai-plugin-proxmox.ssh/run`, with `:value` added: the parsed JSON response,
  or nil for an empty one or a failed command.

  `method` is `:get`, `:create`, `:set`, `:delete`, or `:usage`; `api-path` is a
  path string or the segments [[path]] accepts. `opts` may contain:

    :params   API parameters, rendered as `--key value` (see [[param-args]])
    :server   the server map, overriding the configured one
    :timeout  milliseconds to wait for ssh, or nil to wait forever
    :in       stdin contents for the ssh process
    :env      extra environment variables for the ssh process
    :dir      working directory for the ssh process

  A non-zero exit is not an error; use [[call!]] for that."
  {:malli/schema [:-> [:or :keyword :string] :any [:? [:maybe :map]] :map]}
  ([method api-path] (call method api-path {}))
  ([method api-path opts]
   (let [srv    (server opts)
         result (ssh/run srv
                         (command srv method api-path (:params opts))
                         (dissoc opts :params :server))]
     (assoc result :value (when (:success? result)
                            (parse-json (:out result)))))))

(defn call!
  "Like [[call]], but throw when `pvesh` exits non-zero. Returns the result map
  with `:value`, so `(:value (call! ...))` is the parsed response."
  {:malli/schema [:-> [:or :keyword :string] :any [:? [:maybe :map]] :map]}
  ([method api-path] (call! method api-path {}))
  ([method api-path opts]
   (ssh/check! (call method api-path opts) {:label "pvesh" :data-prefix "pve"})))

(defn get
  "Run `pvesh get` on `api-path` and return the parsed response: a map for one
  object, a vector for a listing."
  {:malli/schema [:-> :any [:? [:maybe :map]] :any]}
  ([api-path] (get api-path {}))
  ([api-path opts] (:value (call! :get api-path opts))))

(defn create
  "Run `pvesh create` on `api-path` with `:params` and return the parsed
  response, which is a task UPID (a string) or nil."
  {:malli/schema [:-> :any [:? [:maybe :map]] :any]}
  ([api-path] (create api-path {}))
  ([api-path opts] (:value (call! :create api-path opts))))

(defn set
  "Run `pvesh set` on `api-path` with `:params` and return the parsed response."
  {:malli/schema [:-> :any [:? [:maybe :map]] :any]}
  ([api-path] (set api-path {}))
  ([api-path opts] (:value (call! :set api-path opts))))

(defn delete
  "Run `pvesh delete` on `api-path` with `:params` and return the parsed
  response, which is a task UPID (a string) or nil."
  {:malli/schema [:-> :any [:? [:maybe :map]] :any]}
  ([api-path] (delete api-path {}))
  ([api-path opts] (:value (call! :delete api-path opts))))

;; ---------------------------------------------------------------------------
;; Cluster queries
;; ---------------------------------------------------------------------------

(defn version
  "Return the Proxmox VE version the server runs: `:release`, `:version`,
  `:repoid`, and `:console`."
  {:malli/schema [:-> [:? [:maybe :map]] :map]}
  ([] (version {}))
  ([opts] (get :version opts)))

(defn nodes
  "Return the cluster's nodes as a vector of maps, with keys such as `:node`,
  `:status`, `:type`, `:level`, `:maxcpu`, `:cpu`, `:maxmem`, `:mem`, and
  `:uptime`."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (nodes {}))
  ([opts] (get :nodes opts)))

(defn node-status
  "Return the status of node `node`: `:uptime`, `:loadavg`, `:cpuinfo`,
  `:memory`, `:rootfs`, `:pveversion`, and `:kversion`."
  {:malli/schema [:-> :any [:? [:maybe :map]] :map]}
  ([node] (node-status node {}))
  ([node opts] (get (path :nodes node :status) opts)))

(defn cluster-status
  "Return the cluster's view of itself: one entry per node plus a quorum
  entry, each with keys such as `:type`, `:name`, `:nodeid`, `:online`, and
  `:quorate`."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (cluster-status {}))
  ([opts] (get (path :cluster :status) opts)))

(defn resources
  "Return the cluster's resources -- every VM, container, storage, and node --
  as a vector of maps.

  Each map carries `:id` (`\"/nodes/pve/qemu/100\"`), `:node`, `:type`
  (`\"qemu\"`, `\"lxc\"`, `\"storage\"`, or `\"node\"`), `:vmid`, `:name`,
  `:status`, and the resource use the cluster collects.

  `:type` lets the server filter the list with a Proxmox resource type such as
  `\"vm\"`, `\"qemu\"`, `\"lxc\"`, `\"storage\"`, or `\"node\"`."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (resources {}))
  ([{:keys [type] :as opts}]
   (get (path :cluster :resources)
        (assoc (dissoc opts :type)
               :params (cond-> (or (:params opts) {})
                         (some? type) (assoc :type (cli/arg->string type)))))))

(defn- of-type
  "The resource maps in `resources` whose `:type` is one of `types`."
  [resources types]
  (filterv #(contains? types (:type %)) resources))

(defn guests
  "Return the cluster's VMs and containers as a vector of [[resources]] maps.
  Options are passed to [[resources]]."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (guests {}))
  ([opts] (of-type (resources opts) #{"qemu" "lxc"})))

(defn vms
  "Return the cluster's QEMU virtual machines as a vector of [[resources]] maps."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (vms {}))
  ([opts] (of-type (resources opts) #{"qemu"})))

(defn containers
  "Return the cluster's LXC containers as a vector of [[resources]] maps."
  {:malli/schema [:-> [:? [:maybe :map]] [:sequential :map]]}
  ([] (containers {}))
  ([opts] (of-type (resources opts) #{"lxc"})))

(defn vms-on
  "Return the VMs configured on node `node` as a vector of maps, with keys such
  as `:vmid`, `:name`, `:status`, `:maxmem`, and `:cpus`."
  {:malli/schema [:-> :any [:? [:maybe :map]] [:sequential :map]]}
  ([node] (vms-on node {}))
  ([node opts] (get (path :nodes node :qemu) opts)))

(defn containers-on
  "Return the containers configured on node `node` as a vector of maps, with
  keys such as `:vmid`, `:name`, `:status`, `:maxmem`, and `:cpus`."
  {:malli/schema [:-> :any [:? [:maybe :map]] [:sequential :map]]}
  ([node] (containers-on node {}))
  ([node opts] (get (path :nodes node :lxc) opts)))

;; ---------------------------------------------------------------------------
;; Guests
;; ---------------------------------------------------------------------------

(defn guest-status
  "Return the status of guest `vmid` on `node`: `:status` (`\"running\"`,
  `\"stopped\"`, ...), `:name`, `:uptime`, the guest's resource use, and for a
  container its `:type`.

  `:kind` in `opts` selects a container (`:ct` or `:lxc`); it defaults to a VM."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :map]}
  ([node vmid] (guest-status node vmid {}))
  ([node vmid opts]
   (get (guest-path (:kind opts :vm) node vmid :status) opts)))

(defn guest-config
  "Return the configuration of guest `vmid` on `node`: `:name`, `:cores`,
  `:memory`, `:net[n]`, `:boot`, and the rest of what the Proxmox GUI shows.

  `:kind` in `opts` selects a container (`:ct` or `:lxc`); it defaults to a VM."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :map]}
  ([node vmid] (guest-config node vmid {}))
  ([node vmid opts]
   (get (guest-path (:kind opts :vm) node vmid :config) opts)))

(defn guest-action
  "Send `action` to guest `vmid` on `node` and return the parsed response.

  `action` is a Proxmox status action: `\"start\"`, `\"stop\"`, `\"shutdown\"`,
  `\"reboot\"`, `\"suspend\"`, or `\"resume\"`. The response is the UPID of the
  task that carries the action out, so follow it with [[wait-for-task]]:

      (pve/wait-for-task (pve/guest-action \"pve\" 100 \"start\"))

  `:kind` in `opts` selects a container (`:ct` or `:lxc`); it defaults to a VM."
  {:malli/schema [:-> :any :any [:or :keyword :string] [:? [:maybe :map]] :any]}
  ([node vmid action] (guest-action node vmid action {}))
  ([node vmid action opts]
   (create (guest-path (:kind opts :vm) node vmid :status action) opts)))

(defn start-guest
  "Start guest `vmid` on `node` and return the task UPID, or nil."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :any]}
  ([node vmid] (start-guest node vmid {}))
  ([node vmid opts] (guest-action node vmid "start" opts)))

(defn stop-guest
  "Stop guest `vmid` on `node` immediately, like pulling the plug, and return
  the task UPID, or nil. Use [[shutdown-guest]] to ask the guest to shut down."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :any]}
  ([node vmid] (stop-guest node vmid {}))
  ([node vmid opts] (guest-action node vmid "stop" opts)))

(defn shutdown-guest
  "Ask guest `vmid` on `node` to shut down and return the task UPID, or nil."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :any]}
  ([node vmid] (shutdown-guest node vmid {}))
  ([node vmid opts] (guest-action node vmid "shutdown" opts)))

(defn reboot-guest
  "Reboot guest `vmid` on `node` and return the task UPID, or nil."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :any]}
  ([node vmid] (reboot-guest node vmid {}))
  ([node vmid opts] (guest-action node vmid "reboot" opts)))

;; ---------------------------------------------------------------------------
;; Snapshots
;; ---------------------------------------------------------------------------

(defn snapshots
  "Return the snapshots of guest `vmid` on `node` as a vector of maps, with
  keys such as `:name`, `:description`, `:parent`, and `:snaptime`.

  `:kind` in `opts` selects a container (`:ct` or `:lxc`); it defaults to a VM."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] [:sequential :map]]}
  ([node vmid] (snapshots node vmid {}))
  ([node vmid opts]
   (get (guest-path (:kind opts :vm) node vmid :snapshot) opts)))

(defn create-snapshot
  "Snapshot guest `vmid` on `node` as `name`, with an optional `:description`
  in `opts`, and return the task UPID, or nil."
  {:malli/schema [:-> :any :any :any [:? [:maybe :map]] :any]}
  ([node vmid name] (create-snapshot node vmid name {}))
  ([node vmid name {:keys [description] :as opts}]
   (create (guest-path (:kind opts :vm) node vmid :snapshot)
           (assoc opts
                  :params (cond-> (assoc (or (:params opts) {})
                                         :snapname (cli/arg->string name))
                            (some? description) (assoc :description description))))))

(defn rollback-snapshot
  "Roll guest `vmid` on `node` back to snapshot `name` and return the task
  UPID, or nil."
  {:malli/schema [:-> :any :any :any [:? [:maybe :map]] :any]}
  ([node vmid name] (rollback-snapshot node vmid name {}))
  ([node vmid name opts]
   (create (guest-path (:kind opts :vm) node vmid :snapshot name :rollback)
           opts)))

(defn delete-snapshot
  "Delete snapshot `name` of guest `vmid` on `node` and return the task UPID,
  or nil."
  {:malli/schema [:-> :any :any :any [:? [:maybe :map]] :any]}
  ([node vmid name] (delete-snapshot node vmid name {}))
  ([node vmid name opts]
   (delete (guest-path (:kind opts :vm) node vmid :snapshot name) opts)))

;; ---------------------------------------------------------------------------
;; Tasks
;; ---------------------------------------------------------------------------

(defn tasks
  "Return the tasks Proxmox ran on node `node`, newest first, as a vector of
  maps with keys such as `:upid`, `:type`, `:id`, `:status`, `:exitstatus`,
  `:starttime`, `:endtime`, and `:user`.

  `:limit` caps how many tasks come back (the default is the server's own
  page size), and `:params` passes anything else the API accepts, such as
  `{:errors true}` or `{:source \"all\"}`."
  {:malli/schema [:-> :any [:? [:maybe :map]] [:sequential :map]]}
  ([node] (tasks node {}))
  ([node {:keys [limit] :as opts}]
   (get (path :nodes node :tasks)
        (assoc (dissoc opts :limit)
               :params (cond-> (or (:params opts) {})
                         (some? limit) (assoc :limit limit))))))

(defn parse-upid
  "Split the UPID of a Proxmox task into its parts:

      {:node \"pve\", :pid \"0001D2E4\", :pstart \"0001D2E4\",
       :starttime \"5F0B5E8A\", :type \"qmstart\", :id \"100\",
       :user \"root@pam\"}

  Returns nil when `upid` is not a UPID. The task id may itself contain
  colons, in which case it is truncated at the first of them."
  {:malli/schema [:-> :any [:maybe :map]]}
  [upid]
  (let [[prefix node pid pstart starttime type id user]
        (str/split (str upid) #":")]
    (when (and (= "UPID" prefix) node pid pstart starttime type id)
      (cond-> {:node      node
               :pid       pid
               :pstart    pstart
               :starttime starttime
               :type      type
               :id        id}
        (some? user) (assoc :user user)))))

(defn task-status
  "Return the status of task `upid` on `node`: `:status` (`\"running\"` or
  `\"stopped\"`), `:exitstatus`, `:type`, `:starttime`, `:endtime`, and `:log`
  when the task logged anything."
  {:malli/schema [:-> :any :any [:? [:maybe :map]] :map]}
  ([node upid] (task-status node upid {}))
  ([node upid opts]
   (get (path :nodes node :tasks upid :status) opts)))

(defn- wait-timeout!
  "Throw an `ex-info` saying `upid` never finished within `timeout-ms`."
  [upid status timeout-ms]
  (throw (ex-info (str "Task " upid " is still " (:status status) " after "
                       timeout-ms " ms")
                  {:upid upid, :status (:status status), :timeout timeout-ms})))

(defn wait-for-task
  "Poll the Proxmox task `upid` until it finishes and return its final
  [[task-status]] map, whose `:exitstatus` is `\"OK\"` when the task succeeded.

  The node is read out of the UPID with [[parse-upid]]; pass `:node` to
  override it. Options:

    :interval  milliseconds between polls, 1000 by default
    :timeout   milliseconds to wait in total, 300000 by default

  Everything else is passed to [[task-status]]. Throws when the task is still
  running after `:timeout`, so a stuck task cannot hang a REPL forever.

      (pve/wait-for-task (pve/start-guest \"pve\" 100))"
  {:malli/schema [:-> :any [:? [:maybe :map]] :map]}
  ([upid] (wait-for-task upid {}))
  ([upid {:keys [interval timeout] :or {interval 1000, timeout 300000} :as opts}]
   (let [node     (or (:node opts) (:node (parse-upid upid)))
         _        (when (str/blank? (str node))
                    (throw (ex-info (str "Not a Proxmox task UPID: " upid)
                                    {:upid upid})))
         deadline (+ (System/currentTimeMillis) (long timeout))
         opts     (dissoc opts :interval :timeout)]
     (loop []
       (let [status (task-status node upid opts)]
         (cond
           (= "stopped" (:status status)) status
           (>= (System/currentTimeMillis) deadline)
           (wait-timeout! upid status timeout)
           :else (do (Thread/sleep (long interval))
                     (recur))))))))
