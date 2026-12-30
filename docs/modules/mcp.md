# mcp: the tools a session's agent calls

![The mcp module: a session's agent calls comando's tools over HTTP on localhost; the tools reach the event loop, the database, the terminals and the pages through core's ports, and AuditLog records each call](../images/mod-mcp-map.svg)

## In one paragraph

`mcp` is a small server inside comando that gives the agent sessions tools; with the sessions and the approvals it
is the core of comando's harness. Through it a session shows you a table or a plot, queries a database, asks your
permission, talks to another local session, and drives the workbench. The server listens on this machine only. Every
call names its session, passes the same checks and leaves a line in an audit log. This page is for engineers who add
or change a tool. For what the tools do for you, or if agents, tools and tokens are new to you, read
[Claude Code in comando](../claude-code.md).

## 1. The idea: tools with a guard at the door

A model cannot click a button. It can only ask for a tool by name, with arguments. MCP, the Model Context
Protocol, is the agreed way for a program to offer such tools. comando is that program. The model reads a tool's
name, description and argument schema before it chooses, so the description is part of the interface: write it for
the model to act on.

> **Learn: JSON-RPC.** A remote call needs four things: which method, which arguments, which reply belongs to
> which call, and how an error looks. JSON-RPC fixes those in one small JSON object with `method`, `params` and
> `id`. MCP is built on it. comando answers four methods: `initialize`, `tools/list`, `tools/call` and `ping`.

## 2. What it offers

`app` constructs one `McpServer` and hands it to the Claude Code and Codex adapters as `core`'s `McpGateway`.
`register(session)` returns a URL and a fresh token for that session's process; `unregister` revokes the token.
`McpServer` is also the `ApprovalPort`: your answer to a card reaches the waiting call through it.

The module is one package, `dev.marregui.comando.mcp`:

| Class | Role |
|---|---|
| `McpServer` | The HTTP endpoint, its checks and its bounds. |
| `McpTools` | Dispatches each tool call to its family, audits it, and holds the result bounds. |
| `ApprovalTools`, `ApprovalCards` | The approval tool and Claude Code's permission prompt; the cards that wait for your answer. |
| `UiTools` | The view tools: tables, plots, views, the editor, the layout and the window's state. |
| `SqlTools` | `db_run_sql` and `db_describe`, and the policy an agent's SQL passes, in a panel too. |
| `ResultTools`, `CopyText` | The held results; rows as PostgreSQL COPY text within the bounds. |
| `SessionTools` | `session_send`, `session_read` and `slack_read_thread`. |
| `ActionTools` | The workbench's own actions as tools, from `core`'s `Actions.ALL`. |
| `TerminalTools` | Read and type in a panel's terminal. |
| `PageTools` | List, read and snapshot the HTML pages the panels show. |
| `SlackThreadRead` | One `slack_read_thread` request: its arguments, and the wait for the answer. |
| `ViewSpecs` | Checks a view's data before it becomes a `ViewSpec`. |
| `SqlPolicy` | Decides whether a statement only reads. |
| `TranscriptText`, `Turns`, `Summaries` | A transcript as text; waiting for a turn's end; a card's one line. |
| `AuditLog` | One JSON line per tool call except `approve`, and one per decision on a permission or an SQL card. |

The tools, by family:

| Family | Tools | Reach |
|---|---|---|
| Ask you | `approve`, `ask_user` | A card; the call waits for your answer. `approve` serves Claude Code's permission prompt; `ask_user` puts a question to you. |
| Show you | `ui_show_table`, `ui_plot`, `ui_show_view`, `ui_notify`, `ui_open_file`, `ui_set_editor`, `ui_insert`, `ui_set_layout`, `ui_close_view`, `ui_get_state` | Intents to the event loop. |
| Query | `db_run_sql`, `db_describe` | `QueryPort`. |
| Held results | `result_list`, `result_read`, `result_stats` | The results a panel holds. |
| Sessions | `session_send`, `session_read` | Another session's prompt and transcript. |
| Slack | `slack_read_thread` | A running Claude session with the Slack connector, given the thread to read as a prompt; the call waits for its answer. |
| Actions | `panel_*`, `session_*`, `server_start`, `server_stop` and more | The same actions you run by hand. |
| Terminals | `terminal_list`, `terminal_read`, `terminal_send`, `terminal_start`, `terminal_stop`, `terminal_interrupt` | `TerminalPort`. |
| Pages | `page_list`, `page_snapshot`, `page_read` | `PageTools`, over `PagePort`: the HTML pages the panels render ([record 190](../adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md)). |

What each tool takes, and its limits, are in [Claude Code §3.2](../claude-code.md#32-the-tools); the rules for an
agent's SQL are in [§4.2](../claude-code.md#42-sql-from-claude).

## 3. How a request runs

![The life of one MCP request, on one virtual thread: the checks at the door, then the tool, which may wait for you](../images/mod-mcp-request.svg)

The server binds to `127.0.0.1`, on a port the system picks, and answers `POST /mcp`. It is the JDK's `HttpServer`
with comando's own JSON, no MCP library, and holds at most 1,024 connections. Each request runs on a virtual thread of
its own and gets one JSON response; the server opens no stream of its own. `McpServer` makes the checks in this order:

| Check | Refusal | Why |
|---|---|---|
| A free place | 503 with `Retry-After: 1` | At most 256 requests run at once, and 16 for one session. |
| A known token | 401 | A 256-bit random bearer token names the calling session. Each process gets its own, revoked when it ends. An unknown caller's body is never read. |
| An `Origin` of `localhost`, `127.0.0.1` or `::1`, or none | 403 | A web page in your browser must not reach the server. |
| The method is `POST` | `DELETE` is answered 200; any other method 405 | The server opens no stream, so there is nothing else to ask for. |
| The bodies of the running requests fit 128 MB together | 503 with `Retry-After: 1` | Many large bodies at once must not fill the memory. |
| The whole request arrives within 5 s | The connection is closed | A stalled body holds no place for long. |
| The body fits 64 MB | 413 | |
| The body is one JSON-RPC object | 400 | |

The same virtual thread then reads the JSON-RPC object, finds the tool, runs it, writes the audit line and answers. A
client that has not taken its answer after 2 minutes loses its connection.

The server speaks the protocol versions `2025-03-26`, `2025-06-18` and `2025-11-25`. `initialize` answers the client's
version when it is one of them, else `2025-06-18`. A notification gets 202 and no body; an unknown JSON-RPC method gets
the error method-not-found.

Each request is plain, blocking code, so a call that waits a day for your answer disturbs nobody:
[Architecture §6](../architecture.md#6-threads) explains virtual threads.

## 4. Approval

`ApprovalTools` dispatches `ApprovalRequested` and waits on a future; `ApprovalPort` completes it with your answer. A
card nobody can answer any more is withdrawn with `ApprovalWithdrawn`. Which calls raise a card, and what each answer
does, is in [Claude Code §4](../claude-code.md#4-approvals-and-safety).

## 5. Rules every tool obeys

The rules are in [Claude Code §3.2](../claude-code.md#32-the-tools) and
[§4](../claude-code.md#4-approvals-and-safety). This is where the code applies them:

| Class | Applies |
|---|---|
| `ActionTools` | The grants for destructive actions, and who may answer a card. |
| `TerminalTools` | The card before typing into a terminal, and the bound on a terminal read's wait. |
| `SqlPolicy`, `SqlTools` | Whether a statement only reads; the card, or the refusal, for one that does not. |
| `McpTools`, `ResultTools`, `CopyText` | The bounds on a result's rows and text, and on a session read's wait. |

## 6. The audit log

`AuditLog` appends the lines [Claude Code §3.3](../claude-code.md#33-the-audit-log) describes: one JSON line for
every tool call except `approve`, and one for every decision on a permission, yours or comando's own, or on an SQL card.
A message sent to a session and `slack_read_thread` add a line of their own.

> **Learn: an audit log.** A ship's log records every order as it happens, and nobody edits yesterday's page.
> When something goes wrong, you read the log and see what was done, by whom and in which order. An append-only
> file gives a program the same memory. With agents acting for you, "what did it do?" needs an answer you can check.

## 7. Threads and dependencies

| Thread | Work |
|---|---|
| One virtual thread per request | The whole call, including a wait for your answer. |
| `mcp-deadlines` | The two time limits of [§3](#3-how-a-request-runs). |

- `mcp` depends on `core` and the JDK. It reaches databases, terminals and the window through `core`'s ports.
- Only `app` depends on `mcp`. [claude](claude.md) knows it only as `McpGateway`.
- No tool touches the state: a tool reads a snapshot and dispatches intents.

## 8. Tests

Run them with `./gradlew :mcp:test`.

| Tests | Prove |
|---|---|
| `McpServerTest` | The protocol, every check at the door, the bounds, approvals and their withdrawal. |
| `ActionToolsTest`, `ActionParityTest` | The grants for destructive actions, and who may answer a card; every action you have in the window is offered as a tool. |
| `TerminalToolsTest` | The card on a send, the grants, a read cut at its budget. |
| `PageToolsTest` | The page tools over a fake port: the list, a snapshot's path or the port's refusal, a page read. |
| `McpToolsFormatTest` | Query rows as bounded tab-separated text. |
| `SqlPolicyTest` | What counts as read-only. |
| `ViewSpecsPlotTest`, `ViewSpecsDeliverablesTest` | Valid and invalid view data. |
| `McpToolsAuditTest`, `AuditLogTest` | Credentials written as `***`; the folder and files are your user's alone. |
| `SelfAllowTest`, `PermissionRulesTest` | What a bypass session allows itself; the rule an approval saves. |

## Where next

- [Claude Code in comando](../claude-code.md): the tools and the cards as you meet them.
- [claude](claude.md): the adapter that starts the sessions and registers them here.
- [core](core.md): intents, ports and `Actions.ALL`.
- [db](db.md): what stands behind `QueryPort`.
- [The workbench](../workbench.md): the panels, views and terminals the tools drive.
