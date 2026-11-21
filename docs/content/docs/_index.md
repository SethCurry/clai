---
title: "Docs"
description: "Install clai, drive an agent from the REPL or browser, configure models and providers, and read the reference for tools, hooks, and the HTTP API."
summary: ""
date: 2023-09-07T16:12:03+02:00
lastmod: 2026-11-21T12:30:00-05:00
draft: false
weight: 999
toc: true
params:
  seo:
    title: "" # custom title (optional)
    description: "" # custom description (recommended)
    canonical: "" # custom canonical URL (optional)
    robots: "" # custom robot tags (optional)
  section:
    title: "Documentation"
    iconName: "book"
    startUrl: "/docs/guides/getting-started/"
---

clai is an AI agent harness written in Clojure. The agent and the developer
share one live JVM: the same process serves the web UI, holds your REPL, and
evaluates the code the agent writes.

Every session maps to a Clojure namespace, `sessions.<id>`. That namespace
carries the session binding (`current-session` and `*cwd*`), and the tools the
session can use are resolved from its agent configuration. Namespace creation
goes through the `:namespace-builder` plugin hook, so a plugin can add
per-namespace tools and helpers for one session at a time.

Start with [Getting Started](/docs/guides/getting-started/), then read
[Using the REPL](/docs/guides/using-the-repl/) for the part that makes clai
different. [Writing Plugins](/docs/guides/writing-plugins/) covers extending a
session namespace without forking the harness.
