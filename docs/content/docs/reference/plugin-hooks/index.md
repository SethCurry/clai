---
title: "Plugin Hooks"
description: "Complete reference for clai plugin descriptors, hook priority, contexts, return values, and per-namespace tools."
summary: "The middleware contract behind plugin jars."
date: 2026-11-21T12:30:00-05:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
weight: 5
toc: true
---

A plugin jar contains one entry namespace with a `plugin` Var. The Var is
either a descriptor map or a function of the plugin's JSON configuration that
returns one.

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

```clojure
(ns example.plugin)

(defn plugin [{:keys [suffix]}]
  {:hooks
   {:system-prompt
    (fn [ctx next]
      (str (next ctx) "\n\n" suffix))}})
```

## Ordering

Hooks run in this order:

1. Lower `:priority` values first (a plugin row's `priority`).
2. Then by plugin name.
3. Then in the order they appear in the plugin's `:hooks` map.

Every hook receives a `:plugin` key containing `{:name ... :config ...}`.

## Hook contracts

| Hook                  | Context                                                        | Return                                                                                       |
| --------------------- | -------------------------------------------------------------- | -------------------------------------------------------------------------------------------- |
| `:namespace-builder`  | `{:opts ... :plugin ...}` plus `next`                           | A namespace. Call `(next ctx)` for the default builder.                                      |
| `:system-prompt`      | `{:sys-prompt ... :cwd ... :agents-md ... :plugin ...}` plus `next` | The final system-prompt string. Call `(next ctx)` for the default prompt.                 |
| `:user-prompt-pre`    | `{:session ... :messages [...] :plugin ...}`                    | Replacement message(s), or nil to keep the original.                                         |
| `:user-prompt-post`   | `{:session ... :messages [...] :plugin ...}`                    | Message(s) to append, or nil.                                                                |
| `:agent-message-pre`  | `{:session ... :message ... :plugin ...}`                       | A replacement message map, or nil.                                                           |
| `:agent-message-post` | `{:session ... :message ... :update ... :plugin ...}`           | A replacement update map, or nil.                                                            |

A message hook may return a single message map or a sequence of message maps.
A `:user-prompt-*` hook may also return a map with a `:messages` key. Hook
exceptions are logged and ignored, so a broken plugin does not take down a
session.

## Adding per-namespace tools

`:namespace-builder` is middleware around
`clai.repl/namespace-builder`. The context carries `:opts` &mdash; the options
map passed to the builder, with `:session`, `:cwd`, `:namespace`,
`:seed-from`, and optionally `:plugins` &mdash; plus `:plugin`. Call
`(next ctx)` to get the default namespace, then intern into it:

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

Every session has its own namespace, so a Var interned by this hook is a
per-session tool: it can read that namespace's `current-session` binding,
close over the plugin's configuration, and is visible only in `sessions.<id>`.
The model reaches it by naming the namespace in `eval_clojure`
(`namespace: "sessions.12"`), and a user reaches it from the REPL or the web
REPL panel. It is not automatically an entry in the model's JSON tool list;
for that, add a `{:id :handler :spec}` map to the agent's registry.

Namespace building runs on `new!`, `resume!`, and when the web UI loads a
session, so the hook may run more than once for the same namespace. `intern`
replaces the Var; other definitions made in an existing namespace stay in
place. Replacing the builder outright is allowed: return a different
namespace without calling `next`.

`:namespace-builder` hooks read their selection from `:opts`' `:plugins` key.
`clai.repl/new!` and `resume!` do not set one, so every registered plugin's
builder hook runs when they build a namespace. The other hooks use the
session's active-plugin selection described under [Selecting plugins](#selecting-plugins).

## System prompts

`:system-prompt` wraps the assembled prompt. The context carries the file's
`:sys-prompt`, the session `:cwd`, and the contents of an `AGENTS.md` in that
directory as `:agents-md`. Call `(next ctx)` to get the default result, then
return the string you want the model to see.

## Selecting plugins

The `plugin` table stores each plugin's name, jar path, entry namespace, JSON
configuration, priority, and enabled flag. Which plugins run for a session is
decided by:

1. The session's stored agent configuration `plugins` column.
2. The config file's `:plugins` key.
3. Every enabled plugin.

`NULL`/omitted means every registered plugin, `[]` means none, and a vector of
names or database ids means exactly those. Only hooks from active plugins are
called.

## Loading

`clai.plugins/load-configured!` loads the enabled rows at startup and on
reload. The loader caches one `URLClassLoader` per jar path and rebinds
Clojure's compiler loader while requiring the entry namespace, so the plugin
can require its own namespaces from the jar as well as clai namespaces from the
parent class path.

Configuration changes apply on reload. Replacing code inside a jar requires
restarting the JVM, because Clojure namespaces are not unloaded.

For manual experimentation:

```clojure
(plugins/register! {:name "manual" :priority 50 :config {}}
                   {:hooks {:system-prompt (fn [_ctx next] (next {}))}})
```

The guide with worked examples is [Writing plugins](/docs/guides/writing-plugins/).
