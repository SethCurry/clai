# Plugins

`clai` can load plugins from Clojure jars. A plugin can change how session
namespaces are created, how system prompts are assembled, and what happens
before and after prompts and agent messages.

Installed plugins are stored in the `plugin` table in PostgreSQL. The daemon
loads enabled plugins at startup, and `clai.repl/connect!` loads them when it
connects to an agent that has a PostgreSQL client.

## Writing a plugin

A plugin jar contains one entry namespace that defines a `plugin` Var. The Var
may be a descriptor map:

```clojure
(ns example.plugin)

(def plugin
  {:description "Adds a house style to every system prompt"
   :version "1.0.0"
   :hooks
   {:system-prompt
    (fn [ctx next]
      (str (next ctx) "\n\nAlways write tests before implementation."))}})
```

or a function that receives the plugin's JSON configuration and returns the
descriptor:

```clojure
(ns example.plugin)

(defn plugin [{:keys [suffix]}]
  {:hooks
   {:system-prompt
    (fn [ctx next]
      (str (next ctx) "\n\n" suffix))}})
```

The plugin's dependencies must either be on `clai`'s classpath already or be
shaded into the plugin jar; the plugin loader adds the jar itself to the class
path, not other jars nested inside it.

This repository includes a complete example in
`src/clai_plugin_todays_date/plugin.clj`. `lein plugin-jar` (or
`task plugin:build`) builds it into `target/plugin/todays-date/clai-plugin-todays-date.jar`;
install it with entry namespace `clai-plugin-todays-date.plugin`:

```clojure
(plugins-store/create-plugin
 client
 {:name           "todays-date"
  :jarPath        "/absolute/path/to/clai/target/plugin/todays-date/clai-plugin-todays-date.jar"
  :entryNamespace "clai-plugin-todays-date.plugin"
  :config         {:date-format "EEEE, MMMM d, yyyy"}})
```

## Hooks

Hooks run in priority order: lower `priority` values first, then by plugin
name, then in the order they appear in the plugin's `:hooks` map. Every hook
receives a `:plugin` key containing `{:name ... :config ...}`.

| Hook                  | Contract                                                                                                                                                                 |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `:namespace-builder`  | Middleware around `clai.repl/namespace-builder`. Receives `{:opts ... :plugin ...}` and `next`; returns a namespace. Call `(next ctx)` to continue.                      |
| `:system-prompt`      | Middleware around system-prompt assembly. `ctx` has `:sys-prompt`, `:cwd`, and `:agents-md`; call `(next ctx)` for the default prompt, then return the final string.     |
| `:user-prompt-pre`    | Runs before user messages are persisted. Receives `{:session ... :messages [...]}`. Return replacement message(s), or nil to keep them unchanged.                        |
| `:user-prompt-post`   | Runs after user messages are persisted and before the model call. Receives the same context. Return message(s) to append, or nil.                                        |
| `:agent-message-pre`  | Runs before the final assistant message is persisted. Receives `{:session ... :message ...}`. Return a replacement message map, or nil.                                  |
| `:agent-message-post` | Runs after the assistant message is persisted and before its event is sent. Receives `{:session ... :message ... :update ...}`. Return a replacement update map, or nil. |

A message hook may return a single message map or a sequence of message maps.
A `:user-prompt-*` hook may also return a map with a `:messages` key. Hook
exceptions are logged and ignored, so a broken plugin does not take down a
session.

`:namespace-builder` hooks are useful for adding functions to session
namespaces. For example:

```clojure
(defn plugin [_config]
  {:hooks
   {:namespace-builder
    (fn [ctx next]
      (let [ns (next ctx)]
        (intern ns 'deploy! (fn [] (println "deploying")))
        ns))}})
```

## Installing a plugin

Store an enabled row in PostgreSQL:

```clojure
(require '[clai.daemon.postgres :as pg]
         '[clai.daemon.postgres.plugins :as plugins-store])

(def client (pg/make-client))

(plugins-store/create-plugin
 client
 {:name           "example"
  :jarPath        "/opt/clai/plugins/example.jar"
  :entryNamespace "example.plugin"
  :config         {:suffix "Be concise."}
  :priority       100
  :enabled        true})
```

The `plugin` table is declared in `schema/schema.sql` and is created by
`clai.daemon.postgres/ensure-schema!`. `plugins-store/list-plugins`,
`plugins-store/list-enabled`, `plugins-store/select-plugin`,
`plugins-store/load-plugin`, `plugins-store/update-plugin`, and
`plugins-store/delete-plugin` provide the rest of the CRUD
API.

The same rows can be managed from the web UI's **Plugins** page, which lists
the installed plugins with the hooks each one registered, and creates, edits,
and deletes them through `/api/plugins`. Every write made there reloads the
daemon's registry, so a plugin installed or disabled in the browser applies to
the next prompt without restarting anything.

## The bundled Proxmox plugin

`src/clai_plugin_proxmox/` is a second complete plugin: it gives session
namespaces shims for a Proxmox VE server. Proxmox exposes its whole REST API
through the `pvesh` CLI on every node, so the plugin needs nothing but SSH
access to the server. Its `:namespace-builder` hook adds two things to each
session namespace built for a session that selects it -- an alias `pve` of
`clai-plugin-proxmox.pve`, and `*pve-server*` holding the plugin's
configuration -- and its `:system-prompt` hook appends a paragraph describing
the shims.

Build it with `lein plugin-jar` (or `task plugin:build`), which writes
`target/plugin/proxmox/clai-plugin-proxmox.jar` next to the today's-date jar, and
install it with entry namespace `clai-plugin-proxmox.plugin`:

```clojure
(plugins-store/create-plugin
 client
 {:name           "proxmox"
  :jarPath        "/absolute/path/to/clai/target/plugin/proxmox/clai-plugin-proxmox.jar"
  :entryNamespace "clai-plugin-proxmox.plugin"
  :config         {:host     "pve.example.com"
                   :user     "root"
                   :identity "/home/me/.ssh/id_pve"}})
```

Only `:host` is required; `:user`, `:port`, `:identity`, `:ssh`,
`:ssh-options`, and `:pvesh` are optional. The ssh defaults
(`BatchMode=yes`, a connect timeout) make a missing key fail instead of
waiting for a password prompt that a REPL cannot answer, and a server's
`:ssh-options` are appended, so they can override them. A session namespace
built for a session that selects the plugin can then do:

```clojure
(pve/nodes)                               ; the cluster's nodes
(pve/resources)                           ; VMs, containers, storage, nodes
(pve/guests)                              ; every VM and container
(pve/guest-status "pve" 100)              ; one VM
(pve/guest-status "pve" 101 {:kind :ct})  ; a container
(pve/start-guest "pve" 100)               ;=> "UPID:pve:..."
(pve/wait-for-task "UPID:pve:...")        ;=> {:status "stopped", :exitstatus "OK"}
```

Responses are the JSON that `pvesh` prints, parsed into maps and vectors with
keyword keys. A failed call throws an `ex-info` carrying the command, exit
code, stdout, and stderr; `pve/call` returns the result map instead when a
caller wants to branch on a failure. Anything the named helpers do not cover
is one `(pve/call! :get (pve/path ...))` away, and `pve/path` and
`pve/param-args` build the API path and the `--key value` options.

## Choosing active plugins

Every enabled plugin is registered at startup, but an agent can narrow which
plugins actually run. The `agent_config.plugins` column lists plugin names (or
database ids) that are active for sessions selecting that configuration:

| Value                      | Meaning                       |
| -------------------------- | ----------------------------- |
| `NULL`                     | Every registered plugin runs. |
| `[]`                       | No plugins run.               |
| `["todays-date", "audit"]` | Only the named plugins run.   |

The config file's `:plugins` key sets the agent-wide default in the same way.
A session's stored agent configuration overrides that default. The web UI's
**Agent configs** page exposes the same setting as radio buttons plus a
checkbox per installed plugin: all enabled plugins, none, or a chosen set.

Only the hook functions from active plugins are called. System-prompt hooks
receive the selection when a session starts, and message hooks receive it on
the session map, so the same registry can serve sessions with different
plugin sets.

Plugin rows are loaded by `clai.plugins/load-configured!`. To reload after
changing a row:

```clojure
(require '[clai.plugins :as plugins]
         '[clai.repl :as repl])

(plugins/load-configured! (:postgres (repl/connect!)))
```

The loader caches one `URLClassLoader` per jar path and rebinds Clojure's
compiler loader while requiring the entry namespace, so the plugin can require
its own namespaces from the jar as well as `clai` namespaces from the parent
class path. Configuration changes are applied on reload; replacing the code in
a jar requires restarting the JVM, because Clojure namespaces are not unloaded.

Plugins can also be registered directly for experimentation:

```clojure
(plugins/register! {:name "manual" :priority 50 :config {}}
                   {:hooks {:system-prompt (fn [_ctx next] (next {}))}})
```
