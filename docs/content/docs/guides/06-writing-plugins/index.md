---
title: "Writing Plugins"
description: "Package Clojure code as a clai plugin jar, hook into session namespaces and system prompts, and add per-namespace tools."
summary: "Middleware-style hooks without forking the harness."
date: 2026-11-21T12:30:00-05:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
weight: 6
toc: true
---

clai can load plugins from Clojure jars. A plugin can change how session
namespaces are created and extended, how system prompts are assembled, and
what happens before and after prompts and agent messages.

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

The plugin's dependencies must either already be on clai's classpath or be
shaded into the plugin jar. The loader adds the jar itself to the class path,
not other jars nested inside it.

This repository includes a complete example in
`src/clai_plugin_todays_date/plugin.clj`. `lein plugin-jar` (or
`task plugin:build`) builds it into `target/plugin/todays-date/clai-plugin-todays-date.jar`;
install it with entry namespace `clai-plugin-todays-date.plugin`.

A second bundled plugin, `src/clai_plugin_proxmox/`, injects shims for a
Proxmox VE server: its `:namespace-builder` hook aliases `clai-plugin-proxmox.pve`
as `pve` in each session namespace and interns the plugin's server
configuration, and its `:system-prompt` hook tells the model that the shims
exist. Proxmox exposes its whole REST API through the `pvesh` CLI on every
node, so the plugin needs nothing but SSH access:

```clojure
(plugins-store/create-plugin
 client
 {:name           "proxmox"
  :jarPath        "/absolute/path/to/clai/target/plugin/proxmox/clai-plugin-proxmox.jar"
  :entryNamespace "clai-plugin-proxmox.plugin"
  :config         {:host "pve.example.com" :user "root"}})
```

```clojure
(pve/nodes)                               ; the cluster's nodes
(pve/guests)                              ; every VM and container
(pve/guest-status "pve" 101 {:kind :ct})  ; one container
(pve/start-guest "pve" 100)               ;=> "UPID:pve:..."
(pve/wait-for-task "UPID:pve:...")        ;=> {:status "stopped", :exitstatus "OK"}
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

### Adding per-namespace tools

`:namespace-builder` is the hook for adding tools to a session namespace. It
wraps `clai.repl/namespace-builder`: `ctx` has `:opts` and `:plugin`, and
calling `(next ctx)` returns the namespace the default builder created. That
namespace is `sessions.<id>` unless `:opts` supplied a `:namespace`.

Because the namespace belongs to one session, a Var interned here is a
per-session tool. It can read the namespace's `current-session` binding, use
the plugin's configuration, and is visible only in that session's namespace:

```clojure
(defn plugin [{:keys [deploy-command]}]
  {:hooks
   {:namespace-builder
    (fn [ctx next]
      (let [ns (next ctx)]
        (intern ns 'deploy!
                (fn []
                  (let [session (var-get (ns-resolve ns 'current-session))]
                    (println "deploying" (:sessionId session)
                             "from" (:cwd session))
                    (clojure.java.shell/sh "sh" "-c" deploy-command
                                           :dir (:cwd session)))))
        ns))}})
```

That tool is now available to code evaluated in `sessions.<id>`, including
the web REPL panel and an `eval_clojure` call that names that namespace. It is
a Clojure tool for evaluated code, not a new entry in the model's JSON tool
list; to give the model a first-class tool, add a `{:id :handler :spec}` map
to the agent's registry instead (see [Tools and sub-agents](/docs/guides/tools-and-subagents/)).

Namespace building runs on `new!`, `resume!`, and whenever the web UI loads a
session. A hook may therefore run more than once for the same namespace;
`intern` replaces the Var, while other definitions made in an existing
namespace stay in place.

`:namespace-builder` hooks see the selection in `:opts`' `:plugins` key.
`clai.repl/new!` and `resume!` do not set one, so every registered plugin's
builder hook runs when they create a namespace. The active-plugin selection
for the other hooks is described in [Choosing active plugins](#choosing-active-plugins).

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
`plugins-store/delete-plugin` provide the rest of the CRUD API.

The same rows can be managed from the web UI's **Plugins** page, which lists
the installed plugins with the hooks each one registered, and creates, edits,
and deletes them through `/api/plugins`. Every write made there reloads the
daemon's registry, so a plugin installed or disabled in the browser applies to
the next prompt without restarting anything.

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
the session map, so the same registry can serve sessions with different plugin
sets.

## Loading and reloading

Plugin rows are loaded by `clai.plugins/load-configured!`. To reload after
changing a row:

```clojure
(require '[clai.plugins :as plugins]
         '[clai.repl :as repl])

(plugins/load-configured! (:postgres (repl/connect!)))
```

The loader caches one `URLClassLoader` per jar path and rebinds Clojure's
compiler loader while requiring the entry namespace, so the plugin can require
its own namespaces from the jar as well as clai namespaces from the parent
class path. Configuration changes are applied on reload; replacing the code in
a jar requires restarting the JVM, because Clojure namespaces are not unloaded.

Plugins can also be registered directly for experimentation:

```clojure
(plugins/register! {:name "manual" :priority 50 :config {}}
                   {:hooks {:system-prompt (fn [_ctx next] (next {}))}})
```

The full hook contract is in the [plugin hooks reference](/docs/reference/plugin-hooks/).
