---
title: "Using the REPL"
description: "Drive a clai session from a Clojure REPL with new!, prompt!, and resume!, and learn how session namespaces and shell helpers keep work addressable."
summary: "The agent as a handful of composable Clojure functions."
date: 2026-11-21T12:30:00-05:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
weight: 2
toc: true
---

`lein repl` starts in the `user` namespace, which loads the harness, redirects
its logs to a file so they do not interleave with the conversation, and refers
the REPL helpers and the shell integration namespaces. The whole agent is then
a handful of functions.

## The core helpers

```clojure
(new!)                    ; start a session; the REPL moves into sessions.<id>
(new! "/path/to/project") ; …with an explicit working directory

(prompt! "Why does this test fail?")
;; clai> Reading the failure and the implementation...
;;   [tool] read_file completed
;;   [tool] eval_clojure completed
;;   [title] Failing test investigation

(history!)                ; reprint the current conversation
(resume!)                 ; resume the current or most recent session
(resume! "9")             ; resume a specific session
```

`new!` and `resume!` both move the REPL into the session's namespace. That
namespace is `sessions.<id>`, seeded from `user` with the same helpers and
aliases, plus its own `current-session` and `*cwd*` Vars. Creating or resuming
a session therefore changes where subsequent evaluations run.

`prompt!` streams events as they arrive: model text, thoughts, tool calls and
their output, generated session titles, and compaction summaries. The REPL
reads like a conversation rather than a blocking call.

## Session namespaces

Every session maps to exactly one Clojure namespace:

| Session | Namespace |
| ------- | --------- |
| `{:sessionId "12" :cwd "/repo"}` | `sessions.12` |

`clai.repl/session-ns` turns a session map (or a bare id) into that symbol.
Characters outside letters, digits, `.`, `_`, and `-` become `_`, so even a
database id that is not namespace-safe has a stable name. `new!` and
`resume!` build the namespace through `clai.repl/namespace-builder` and then
move the REPL into it with `in-ns`. The web daemon does the same when a
session loads, so the browser's REPL panel evaluates in the namespace the
session already owns. A session namespace is created on first use and reused
on later visits.

A fresh session namespace is seeded from `user`: it gets `user`'s aliases and
Vars, plus the `clai.repl` helpers. It also gets two Vars of its own:

| Var | Holds |
| --- | ----- |
| `current-session` | The session map selected in this namespace. |
| `*cwd*` | The directory shell helpers resolve against. |

Every session gets its own namespace for three reasons:

- Two sessions do not fight over `*cwd*` or over a helper Var one of them
  redefined.
- A session namespace survives for the life of the process, so returning to it
  restores its definitions along with its conversation.
- The web REPL panel defaults to the same namespace, so the panel and
  `clai.repl` address the same session, working directory, and definitions.

Namespace creation goes through `clai.repl/namespace-builder`, which is a
plugin hook. A plugin can seed session namespaces with extra Vars or replace
the builder entirely.

```clojure
(in-ns 'sessions.12)      ; or just stay where new!/resume! put you
current-session           ; the session map selected in this namespace
*cwd*                     ; the directory shell helpers resolve against
```

### The namespace is bound to its session

The two local Vars are the binding between a namespace and a session.
`clai.repl/current-session-id` resolves `current-session` in the calling
namespace first, so `sessions.12` keeps acting on session 12 even after
another `new!` selects a different session elsewhere. The global
`clai.repl/current-session` is only the fallback for code that runs outside a
session namespace.

Because the binding lives in the namespace, it travels with every evaluation.
`(prompt! ...)` from `sessions.12` prompts session 12, and
`(binding [*cwd* ...] ...)` changes the working directory for that namespace
without touching another session's.

## Tools follow the session

A session namespace is not a second tool registry. The tools available to a
session are resolved from the agent and the stored agent configuration that
drive that session:

| Layer | What it owns | Selected by |
| ----- | ------------ | ----------- |
| Agent base registry | Every tool the process can offer | `make-agent`'s `:tool-registry` / `:tools`, or the built-ins |
| Session registry | The tools actually offered on this session's prompt | The session's agent configuration `:tools` vector |
| Session namespace | The binding that points evaluations at this session | `sessions.<id>`, `current-session`, `*cwd*` |

An agent owns an immutable base registry of `{:id tool}` maps. A session's
agent configuration can narrow that registry with its `:tools` vector; the
resolved registry is what the model is offered for that session, and it can
differ from another session in the same process. Tool handlers receive a
context map with the session's `:cwd`, `:session-id`, `:tool-registry`, and
live clients, so a tool can act on the session rather than on global state.

When the agent runs `eval_clojure`, it binds that same context to
`clai.agent.tools.builtin.eval/*context*`. The helpers in `clai.home.core`
read it, which is why they report the live session rather than a remembered
list:

```clojure
;; inside an eval_clojure call
(tools)                  ; every tool this session can call, from its live registry
(tool "read_file")       ; that tool's full JSON schema
(context)                ; :session-id, :cwd, :model, :tool-registry ...
(session)                ; the stored session row, without its history
```

Outside a tool call there is no bound context, so `(tools)` in a plain REPL
has nothing to read. To inspect the agent's registry directly, use
`(:tool-registry (repl/connect!))` or the full base registry under
`:base-tool-registry`.

### Per-namespace tools from plugins

The `:namespace-builder` hook is where a plugin can add tools to one session
namespace. It wraps `clai.repl/namespace-builder`, receives the namespace
being built, and can `intern` its own Vars into it. Because the namespace
belongs to a single session, those Vars are per-session tools: they are
visible only in `sessions.<id>` and can close over the plugin's configuration
or read the namespace's `current-session`.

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

After the hook runs, `deploy!` is an ordinary Var in that session's
namespace. The model can reach it through `eval_clojure` by naming the
session namespace (`namespace: "sessions.12"`), and you can call it from the
REPL panel or your terminal REPL. These are namespace tools, not new LLM tool
specs; to add a tool to the model's actual tool list, add a
`{:id :handler :spec}` map to the agent's registry as described in
[Tools and sub-agents](/docs/guides/tools-and-subagents/#tools-are-values).

Namespace building runs again when a session is resumed or loaded in the web
UI. `intern` replaces the Var, while other definitions made in an existing
namespace stay in place.

## Shell helpers

The `clai.shell.modules.*` namespaces are ordinary, composable Clojure
functions for `git`, `docker`, `task`, and the browser. They are what the
agent's `run_command` and `eval_clojure` reach for, and they are what you type
in the REPL.

```clojure
(->> (git/status {:dir "/repo"}) :untracked (map :path))
(-> (docker/inspect "my-container") first :state)
(binding [*cwd* "/repo"] (git/status) (task/list)) ; in a session ns
($ "lein test")           ; anything, via sh -c
(help! git/commit)        ; the docstring of a Var, without quoting it
```

Each helper returns a result map (`{:command :exit :out :err :success? ...}`)
instead of throwing, so it composes in a pipeline. The `!` variants throw when
you want that instead. Because a session namespace carries its own `*cwd*` and
`current-session`, the same helper called from the agent and from your REPL in
that session resolves to the same directory.

## The agent's REPL and yours

`eval_clojure` does not shell out to a Clojure. It evaluates the form in this
JVM, in `clai.home.core` by default. That namespace is seeded with helpers for
exactly this situation:

```clojure
;; what the agent runs inside an eval_clojure call
(help)                     ; a cheat sheet of what this namespace offers
(tools)                    ; every tool the session can call, from its live registry
(context)                  ; this session's id, model, cwd, and tool registry
(history)                  ; the stored messages of this session
(vars 'clai.util)          ; the Vars of a namespace in this process
(var-detail "clai.util" "error-message")
```

During the call, the session context is bound to `*context*`, so evaluated
code can ask what session it is running in and which tools that session has.
Everything it defines stays: a `def` made by one tool call is there in the next
one. And `clai.home.core` is an ordinary namespace in your JVM. You can
`in-ns` into it, or name a Var fully qualified, and inspect exactly what the
agent left behind.

The agent is encouraged to `def` values worth keeping rather than hiding them
in a `let`, so a `(def ...)` appears in transcripts where you would not expect
it. A `def` is a shared scratchpad that both of you can see.

## A worked example

```clojure
(new! "/home/me/code/clai")

(prompt! "Find the function that renders tool calls in the REPL, then make
          the completed status print in green.")

;; The agent reads src/clai/repl.clj, edits it, reloads the namespace, and
;; evaluates a small call to check the change. You can load and inspect the
;; same code while it is live:

(require 'clai.repl :reload)
(clojure.repl/source clai.repl/prompt!)
```

Nothing about that is special-cased. A file write and `require ... :reload`
both land in the running system, which is why extending the harness is a
conversation rather than a release.
