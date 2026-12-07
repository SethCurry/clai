# clai web

The browser UI for clai. It is a Vite + React app that talks to
`clai.daemon.http` over `/ws`, with a few JSON endpoints under `/api` for
health checks, non-streaming session access, filesystem reads, and Clojure
namespace introspection.

The pages are client-side routes (`react-router-dom`): the sessions console at
`/`, the git repository registry at `/git-repos`, the notes at `/notes`, the
usage statistics dashboard at `/stats`, and the sign-in form at `/login`.

## Scripts

```sh
npm install
npm run dev     # Vite on :5173, proxying /api and /ws to :8080
npm run build   # writes dist/, which `lein run web` serves by default
npm run preview # serve dist/ with Vite
npm test        # unit tests for the pure helpers (node:test)
```

Start the daemon separately while developing:

```sh
lein run web
```

Set `CLAI_DAEMON_URL` to point the Vite proxy at another daemon
(`http://127.0.0.1:8080` by default).

## WebSocket protocol

Every client message may include a `requestId`; responses echo it. The daemon
also pushes unsolicited messages for streaming updates.

Client messages:

```json
{"type":"list_sessions"}
{"type":"new_session","cwd":"/optional/working/directory","configId":"3"}
{"type":"load_session","sessionId":"..."}
{"type":"delete_session","sessionId":"..."}
{"type":"list_agent_configs"}
{"type":"load_agent_config","configId":"3"}
{"type":"load_agent_config","name":"fast"}
{"type":"list_plugins"}
{"type":"prompt","sessionId":"...","prompt":"..."}
{"type":"eval","code":"(+ 1 2)","ns":"sessions.123"}
```

An `eval` without `ns` defaults to the namespace attached to the active
session (`sessions.<session-id>`), or `user` when no session is selected.

Agent configurations can also be managed over HTTP; the sidebar's
**Manage** button uses these endpoints:

```text
GET    /api/agent-configs
GET    /api/agent-configs/:id
POST   /api/agent-configs
PUT    /api/agent-configs/:id
DELETE /api/agent-configs/:id
GET    /api/plugins
GET    /api/sessions/:id/completions?path=src/cl&limit=50
GET    /api/sessions/:id/files?path=src/&limit=500
GET    /api/sessions/:id/file?path=src/clai/core.clj
GET    /api/namespaces
GET    /api/namespaces/:namespace/vars
GET    /api/namespaces/:namespace/var?name=join
GET    /api/notes
GET    /api/notes/search?q=ranked&limit=50
GET    /api/notes/:id
POST   /api/notes
PUT    /api/notes/:id
DELETE /api/notes/:id
GET    /api/stats/overview
GET    /api/stats/tools
GET    /api/stats/sessions
```

The stats endpoints read the whole session event log stored in PostgreSQL and
return usage aggregates; they take no parameters. `/overview` holds the totals
and averages (session, prompt, and tool-call counts, average characters per
call, average tool calls per session):

```json
{"sessionCount":12,"toolCount":7,"promptCount":340,"agentMessageCount":330,
 "thoughtCount":41,"toolCallCount":1210,"completedToolCallCount":1204,
 "avgPromptsPerSession":28.33,"avgToolCallsPerSession":100.83,
 "totalPromptChars":412000,"avgPromptChars":1212,"totalReplyChars":512000,
 "avgReplyChars":1551,"totalToolOutputChars":9123456,"avgToolOutputChars":7580,
 "maxToolOutputChars":64000,"avgToolOutputCharsPerSession":760288}
```

`/tools` wraps one row per tool, most-called first, and `/sessions` wraps one
row per session, oldest first:

```json
{"tools":[{"toolName":"read_file","callCount":420,"completedCount":418,
           "sessionCount":11,"totalInputChars":21000,"avgInputChars":50,
           "totalOutputChars":4210000,"avgOutputChars":10072,
           "maxOutputChars":64000}]}
```

```json
{"sessions":[{"sessionId":"1","title":"Fix the build","cwd":"/tmp/project",
              "createdAt":"2024-01-02T03:04:05Z","promptCount":28,
              "promptChars":12000,"avgPromptChars":429,"agentMessageCount":27,
              "replyChars":30000,"avgReplyChars":1111,"thoughtCount":4,
              "toolCallCount":120,"toolOutputChars":900000,
              "avgToolOutputChars":7500,"distinctToolCount":6}]}
```

Averages that have no data to average are `null`. The character counts are
measured on the JSON stored in the event log: a tool call's arguments and the
result it returned.

The notes endpoints are what the Notes page uses: list and search responses
wrap their results in a `notes` key, single-note responses are the note itself
(with its `links` and `backlinks`), and `POST`/`PUT` bodies carry `title`,
`content`, and an optional `links` array of note ids. See
[`agent-wiki/notes.md`](../agent-wiki/notes.md) for the storage rules.

Request and response bodies use the same shape as the `agent-config` rows,
with kebab-case keys such as `system-prompt` and `max-tool-rounds`. A `null`
`tools` value means the agent's default registry, while an empty array
disables tools for sessions that select the configuration. A `null` `plugins`
value means every enabled plugin, while an empty array disables plugins.

The completions endpoint powers the composer's `./` path completion. `path`
is the text typed after the `./`: everything before the last `/` picks the
directory to list (relative to the session's `cwd`) and the final segment is
a case-insensitive name prefix. Directories are listed first and their `path`
ends in `/` so the UI can keep descending. Paths that escape the session's
`cwd` return no entries.

```json
{"directory":"src/clai","prefix":"da","entries":[{"name":"daemon","path":"src/clai/daemon/","type":"directory"}]}
```

The file explorer uses two more endpoints, both scoped to the session's `cwd`
and both refusing paths that escape it:

`/files` lists one directory -- a `path` ending in `/` lists all of it -- and
includes dotfiles, which completions hides until you type a `.`:

```json
{"directory":"src","prefix":"","entries":[{"name":"app.clj","path":"src/app.clj","type":"file"}]}
```

`/file` reads one file for the preview. `content` holds at most 128 KiB, and a
file that looks binary comes back with `binary` true and an empty `content`:

```json
{"path":"src/app.clj","name":"app.clj","content":"(ns app)","truncated":false,"binary":false}
```

The namespace explorer browses the Clojure runtime of the daemon's own JVM,
which is the one the REPL panel evaluates in:

`/api/namespaces` lists every loaded namespace, sorted by name, with its
docstring and how many public Vars it holds:

```json
{"namespaces":[{"name":"clojure.string","doc":"Clojure String utilities","varCount":37}]}
```

`/vars` lists one namespace's public Vars -- fetched when the namespace is
opened in the tree -- and reports an unloaded namespace with `missing` true
instead of failing:

```json
{"namespace":"clojure.string","doc":"Clojure String utilities","missing":false,
 "vars":[{"name":"join","doc":"Returns a string of all elements in coll...","arglists":"[coll] [separator coll]","macro":false}]}
```

`/var?name=...` returns everything about one Var -- fetched when it is clicked.
`source` and `value` are null when they cannot be read (a REPL definition has
no file, a macro or an unbound Var has no interesting value):

```json
{"namespace":"clojure.string","name":"join","doc":"Returns a string...",
 "arglists":"[coll] [separator coll]","malliSchema":null,"macro":false,
 "private":false,"dynamic":false,"deprecated":null,"file":"clojure/string.clj",
 "line":180,"source":"(defn ^String join ...)","value":null}
```

Server messages:

```json
{"type":"hello","model":"gemma3","nreplPort":12345}
{"type":"sessions","sessions":[...]}
{"type":"session","session":{"sessionId":"...","cwd":"...","updates":[...]}}
{"type":"plugins","plugins":[{"pluginId":"1","name":"todays-date","enabled":true}]}
{"type":"update","sessionId":"...","update":{"type":"agent_message", "...":"..."}}
{"type":"prompt_done","sessionId":"...","result":{"stopReason":"end_turn"}}
{"type":"deleted","sessionId":"..."}
{"type":"eval","requestId":"...","response":{"ns":"user","value":"3","status":["done"]}}
{"type":"eval_done","requestId":"..."}
{"type":"error","message":"..."}
```

`update` messages are event-shaped values from `clai.session.events`. Tool
calls arrive in fragments with the same `id`, so the UI merges them into one
card until the status becomes `completed` or `failed`.

## Layout

- `src/useClaiSocket.js` owns the WebSocket, reconnects, and reduces server
  messages into app state. Agent-configuration writes go through the HTTP API
  and update the same state. `src/ClaiContext.jsx` mounts it once for the whole
  signed-in app (`ClaiProvider`) and hands it to the pages (`useClai`), so
  visiting another page does not drop the connection or the loaded
  conversation.
- `src/main.jsx` mounts `App` inside a `BrowserRouter`. The daemon serves
  `index.html` for any path that is not a file, so client-side routes work on a
  reload or a bookmark.
- `src/App.jsx` owns the routes: `/login` for the sign-in form, then
  `RequireAuth`, which redirects anonymous browsers to `/login` and otherwise
  mounts `ClaiProvider` and the console shell.
- `src/components/AppLayout.jsx` is that shell: the top bar with the page tabs
  (`/`, `/git-repos`, `/notes`), the connection, model, and nREPL pills, the
  signed-in user, sign-out, the routed page, and the daemon's error toasts.
- `src/components/SessionsPage.jsx` is the console page at `/`: the session
  sidebar, the chat timeline, the optional REPL and explorer panels (toggled
  from the sidebar), and the agent-configuration dialog.
- `src/components/NotFoundPage.jsx` catches any other signed-in path.
- `src/components/AgentConfigManager.jsx` creates, edits, and deletes stored
  agent configurations, including their active-plugin list.
- `src/components/UpdateView.jsx` renders messages, thoughts, and tool calls.
- `src/components/Chat.jsx` is the prompt timeline and composer. Starting a
  word with `./` opens the file/folder completion popup.
- `src/usePathAutocomplete.js` owns that popup's state: debounced requests to
  the completions endpoint, keyboard navigation, and inserting the picked
  path into the draft. `src/paths.js` holds the pure caret/token helpers
  it builds on, and `src/components/PathAutocomplete.jsx` renders the list.
- `src/components/ReplPanel.jsx` evaluates Clojure through the daemon's nREPL
  connection, defaulting to the selected session's `sessions.<id>` namespace.
- `src/components/ExplorerPanel.jsx` is the panel beside the REPL, with one
  tab for files and one for Clojure namespaces. Only the selected tab is
  mounted, and each explorer is keyed by the session id, so switching sessions
  starts both trees fresh.
- `src/components/FileExplorer.jsx` is the Files tab. It lists the selected
  session's `cwd` lazily -- a folder is fetched when it is first opened -- and
  previews one file's text at a time. `src/fileExplorer.js` holds the pure
  helpers it renders with, including `visibleRows`, which flattens the caching
  tree into rows.
- `src/components/ClojureExplorer.jsx` is the Namespaces tab. It lists the
  namespaces loaded in the daemon's JVM, the Vars of each namespace when it is
  opened, and the docstring, argument lists, malli schema, source, and value of
  a Var when it is clicked. The session's own namespace (`sessions.<id>`, or
  `user` without a session) starts open. `src/cljExplorer.js` holds its pure
  helpers, including `visibleRows` and `sortNamespaces`.
- `src/components/NotesPage.jsx` is the Notes page: a searchable note list,
  the open note rendered as Markdown with its links and backlinks, and an
  editor for the title, content, and outgoing links. `src/useNotes.js` owns its
  data -- the full list, the debounced search results, and the selected note --
  and `src/notes.js` holds the pure form and link helpers.
- `src/components/StatsPage.jsx` is the usage dashboard at `/stats`: KPI
  cards for the overview, four Chart.js charts (calls per tool, average output
  per tool, tool calls per session, and the share of calls each tool takes),
  and a per-tool table. `src/useStats.js` fetches the three stats endpoints
  together, and `src/stats.js` holds the pure formatting and chart-series
  helpers.
- `src/api.js` holds the shared `fetch` body reader, and `src/format.js` the
  shared timestamp formatting both list pages use.
- `src/sessionNamespace.js` derives that namespace from a session id, matching
  `clai.repl/session-ns`.
