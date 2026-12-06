---
title: "Namespaces"
description: "A map of the clai source tree, plus how sessions map to Clojure namespaces and how each namespace is bound to its session's tools."
summary: "Where things live in the source tree."
date: 2026-11-21T12:30:00-05:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
weight: 6
toc: true
---

## Sessions and namespaces

Every session has exactly one Clojure namespace, `sessions.<id>`.
`clai.repl/session-ns` derives the symbol from a session map or id, replacing
anything outside letters, digits, `.`, `_`, and `-` with `_`.
`clai.repl/namespace-builder` creates or refreshes it: a fresh namespace is
seeded from `user` and the `clai.repl` helpers, while an existing one keeps
the definitions made in it. The builder also interns the session's
`current-session` and `*cwd*` Vars, which is what keeps evaluations in that
namespace pointed at its session.

The web daemon calls the same builder when it loads a session, so the REPL
panel and `clai.repl` address the same namespace. Namespace construction is a
plugin hook: `:namespace-builder` can change the options, intern extra Vars,
or replace the resulting namespace entirely.

| Piece                                | Role                                                                                        |
| ------------------------------------ | ------------------------------------------------------------------------------------------- |
| `clai.repl/session-ns`               | Session map or id &rarr; `sessions.<id>` symbol.                                            |
| `clai.repl/namespace-builder`        | Builds or refreshes the namespace and runs the plugin hooks.                                |
| `current-session` (in the namespace) | The session map selected there.                                                             |
| `*cwd*` (in the namespace)           | The directory shell helpers resolve against.                                                |
| `clai.agent.tools.schema/tool-ctx`   | The session context passed to tool handlers (`:session-id`, `:cwd`, `:tool-registry`, ...). |

The tools a session can call are resolved from its agent configuration, not
from the namespace itself. `eval_clojure` binds the session's tool context to
`clai.agent.tools.builtin.eval/*context*`, so the `clai.home.core` helpers
report that session's live registry. The
[Using the REPL guide](/docs/guides/using-the-repl/#tools-follow-the-session)
explains the layers, and the
[plugin hooks reference](/docs/reference/plugin-hooks/#adding-per-namespace-tools)
shows how a plugin adds per-namespace tools.

## Landmarks

| Namespace                           | Role                                                                          |
| ----------------------------------- | ----------------------------------------------------------------------------- |
| `clai.core`                         | CLI: `nrepl`, `shell`, `web`.                                                 |
| `clai.repl`                         | The in-process REPL client: `new!`, `prompt!`, `resume!`, session namespaces. |
| `clai.agent.core`                   | The agent: configuration, tool registries, prompt execution.                  |
| `clai.agent.chat`                   | The chat loop: provider turns, tool rounds, streamed updates.                 |
| `clai.agent.titles` / `.stats`      | Agent-level operations: session titles and usage statistics.                  |
| `clai.providers.core` / `.protocol` | Provider resolution and the provider interface.                               |
| `clai.agent.tools.*`                | Tool schemas, immutable registries, invocation, and the built-ins.            |
| `clai.events.schema`                | The event vocabulary shared by the loop, the log, the REPL and the UI.        |
| `clai.events.compaction`            | Compaction summaries and how a client replays them.                           |
| `clai.postgres.*`                   | Session, note, plugin, config, git and stats storage.                         |
| `clai.daemon.http` / `.nrepl`       | The web daemon, the JSON API and the nREPL bridge.                            |
| `clai.home.core`                    | The namespace `eval_clojure` runs in &mdash; the agent's REPL.                |
| `clai.shell.*`                      | REPL-friendly `git`, `docker`, `task`, browser and process helpers.           |
| `clai.plugins`                      | Jar plugin loading and the middleware hooks.                                  |
| `clai.config`                       | Config discovery, resolution, and provider/storage client construction.       |
| `clai.lsp`                          | `clojure-lsp` process management behind the LSP tools.                        |

Four files carry most of the design: `src/clai/repl.clj` (driving a session),
`src/clai/agent/chat.clj` (the loop), `src/clai/agent/tools/registry.clj`
(tools as values), and `src/clai/providers/protocol.clj` (the provider
seam).

## `clai.repl`

| Var / function             | Purpose                                                                  |
| -------------------------- | ------------------------------------------------------------------------ |
| `current-session`          | The session selected in the calling namespace.                           |
| `current-agent`            | The agent the REPL is connected to.                                      |
| `current-session-id`       | The id of the selected session, or nil.                                  |
| `connected?`               | Whether an agent connection exists.                                      |
| `connect!` / `disconnect!` | Open or close the in-process connection.                                 |
| `new!`                     | Start a session and move the REPL into `sessions.<id>`.                  |
| `resume!`                  | Resume a session by id (or the current/most recent one) and replay it.   |
| `history!`                 | Reprint a session's history.                                             |
| `prompt!`                  | Send a prompt and stream the reply, tools, title, and compaction output. |
| `session-ns`               | The namespace symbol for a session id.                                   |
| `namespace-builder`        | Create a session namespace through the plugin hooks.                     |
| `$`                        | Run a shell command through `sh -c`.                                     |

## `clai.home.core`

This is the agent's REPL. It is an ordinary namespace, preloaded with:

| Function         | Reply                                                               |
| ---------------- | ------------------------------------------------------------------- |
| `help`           | A cheat sheet of what the namespace offers.                         |
| `tools`          | Every tool the calling agent can use, sorted by id.                 |
| `tool`           | One tool's full JSON schema, or nil.                                |
| `context`        | The live `eval_clojure` context (cwd, session id, provider, model). |
| `session`        | The stored session without its conversation.                        |
| `history`        | The stored conversation, oldest first.                              |
| `active-plugins` | The plugins loaded in this process.                                 |
| `vars`           | A namespace's public Vars.                                          |
| `var-detail`     | One Var's metadata, schema, source, and value.                      |

Also referred: `doc`, `source`, `apropos`, `dir`, `find-doc`, and `pprint`.
Aliases cover `eval`, `registry`, `sessions`, `clj`, `plugins`, `json`,
`shell`, `io`, and `str`.

## `clai.shell.*`

| Namespace            | Examples                                                                    |
| -------------------- | --------------------------------------------------------------------------- |
| `clai.shell.git`     | `status`, `diff`, `log`, `commit`, `checkout`, `branches`, `blame`          |
| `clai.shell.docker`  | `ps`, `containers`, `inspect`, `logs`, `exec`, `compose-up`, `compose-down` |
| `clai.shell.task`    | `list`, `tasks`, `run`, `status`, `dry-run`                                 |
| `clai.shell.cli`     | `run`, `run!`, `check!`, `pwd`, `cd`, `out`, `echo-result!`                 |
| `clai.shell.browser` | `browse`, `browse!`, `command`                                              |
| `clai.shell.help`    | `help`, `help!`, `help-text`                                                |

Each returns a result map (`{:command :exit :out :err :success? ...}`) rather
than throwing; the `!` variants throw.

## Providers

| Namespace                   | Role                                                      |
| --------------------------- | --------------------------------------------------------- |
| `clai.providers.core`       | Model name &rarr; provider client; config &rarr; clients. |
| `clai.providers.protocol`   | The `Provider` protocol and the neutral pipeline.         |
| `clai.providers.ollama`     | Ollama client (local and `ollama.com` cloud).             |
| `clai.providers.openrouter` | OpenRouter client.                                        |
| `clai.providers.messages`   | Normalized assistant messages and tool calls.             |
| `clai.providers.http`       | clj-http/JSON plumbing and NDJSON streaming.              |

`protocol/respond` returns `{:message :usage :response}`; `protocol/complete`
returns just the assistant message. Both are what the agent loop, titles, and
compaction use.

## Storage

| Namespace                | Tables / role                             |
| ------------------------ | ----------------------------------------- |
| `clai.postgres.core`     | Connection handling and `ensure-schema!`. |
| `clai.postgres.sessions` | `agent_session`, `agent_session_event`.   |
| `clai.postgres.configs`  | `agent_config`.                           |
| `clai.postgres.plugins`  | `plugin`.                                 |
| `clai.postgres.git`      | `git_repo`, `git_worktree`.               |
| `clai.postgres.notes`    | `note`, links, and search.                |
| `clai.postgres.stats`    | Usage aggregates over the event log.      |
| `clai.postgres.users`    | `app_user`, `auth_token`.                 |

`schema/schema.sql` is the canonical DDL. `ensure-schema!` creates what is
missing and never touches what exists.

## Reading order

If you are skimming rather than reading:

1. `src/clai/repl.clj` &mdash; how a session is driven.
2. `src/clai/agent/chat.clj` &mdash; the loop and its boundaries.
3. `src/clai/agent/tools/registry.clj` &mdash; why tools are just maps.
4. `src/clai/providers/protocol.clj` &mdash; the provider seam.
5. `doc/plugins.md` and `web/README.md` &mdash; the plugin contract and the
   full web protocol.
