---
title: "clai"
description: "clai is a Clojure AI agent harness that shares one live JVM with you. Sessions are namespaces, tools follow the session, and plugins extend a namespace."
date: 2023-09-07T16:33:54+02:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
params:
  seo:
    title: "" # custom title (optional)
    description: "" # custom description (recommended)
    canonical: "" # custom canonical URL (optional)
    robots: "" # custom robot tags (optional)
---

clai is a Clojure AI agent harness where the agent and you share one live
JVM. Three ideas make that shared runtime addressable:

- **A session is a namespace.** Every session gets `sessions.<id>`, seeded
  from `user` with its own `current-session` and `*cwd*`. The REPL, the web
  REPL panel, and the agent's next evaluation all point at the same session.
- **Tools belong to the session.** A session's agent configuration selects
  its tool registry. `eval_clojure` binds that live registry into the session
  context, so the agent and the helpers in `clai.home.core` see exactly the
  tools that session can call.
- **Plugins can extend a namespace.** The `:namespace-builder` hook can intern
  extra Vars into a session namespace, giving one session its own Clojure
  helpers and per-namespace tools without global state.

Start with [Getting Started](/docs/guides/getting-started/), then read
[Using the REPL](/docs/guides/using-the-repl/) for session namespaces and
[Writing Plugins](/docs/guides/writing-plugins/) for per-namespace extension.
