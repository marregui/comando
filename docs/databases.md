# Databases

![A result as a grid and as a plot, with the keys that act on it](images/wb-results.svg)

## In one paragraph

comando is a harness for working with agents; databases are a bonus it carries along. The editor that sends
prompts to a session also runs SQL, so a panel can hold a question for an agent and the query that checks its
answer, side by side. comando talks to PostgreSQL, QuestDB and its own time-series database,
[cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md), and shows what comes back as a grid, a plot or an
`EXPLAIN` tree. Agents reach the same connections through comando's tools: a read runs, anything that writes waits
for approval, and a production database refuses an agent's writes. This page is for you when a panel has a
connection: how a query runs, where its result lands, how to cancel it, and the one cdb every comando on the machine
shares. How a block becomes SQL or a prompt is in [Workbench §2](workbench.md#2-running-text).

| You want to | Read |
|---|---|
| connect to a database, or see where its password is kept | [§1](#1-how-comando-reaches-a-database) |
| run a query | [Workbench §2](workbench.md#2-running-text), then [§3](#3-results) for what comes back |
| read, sort, plot or export a result | [§3](#3-results) |
| cancel a run, or know what happens to your open transaction | [§2](#2-lanes) |
| browse tables and complete their names | [§4](#4-schema) |
| start, stop or find the machine's cdb | [§5](#5-the-machines-cdb) |
| let an agent run SQL | [§6](#6-agents-and-your-databases) |

## 1. How comando reaches a database

comando speaks the PostgreSQL wire protocol, through the PostgreSQL JDBC driver, to PostgreSQL, QuestDB and cdb. The
grid and the plot are comando's own ([why](adr/0010-own-table-and-plot-on-java2d.md)).

A connection is a resource, like a session: you set it once and comando stores it in `connections.json`
([Workbench §1.1](workbench.md#11-one-model-for-connections-sessions-and-folders)). Help ▸ **Manage connections…**
(⌘⇧O) lists, adds, clones and removes them. A panel binds at most one connection; the database icon in its header
connects and disconnects it, as the dialog's **Connect** or **Disconnect** does, and the name beside the icon binds
another. A production connection frames its panels in red.

The dialog's list shows each connection as a state icon and the name: blue connected, grey disconnected, faint in
between, red failed. The name is in the accent colour while the focused panel uses it, and a red "prod" marks a
production database. A save that changes the host, port, database or user drops the stored password unless you type it
again. On macOS with the standard data root, your login keychain keeps the password. On Linux, or with another data
root, it is plain text in `connections.json` ([where secrets live](claude-code.md#43-secrets)).

The first connection, **local cdb**, is there from the start (`localhost:8812`, database `qdb`).

A connection can also open a cdb database inside comando, with no server. Set its host to `cdb` for the default folder,
`cdb` in comando's data root (`~/.comando/cdb`), or to `cdb:<folder>` for another: absolute, `~/…`, or relative to the
default one.

## 2. Lanes

Each connection has a lane: one database connection and one thread. Opens, closes, statements and health checks run
on it in order. Your runs and an agent's `db_run_sql` queue on the same lane. When you edit a connection's server,
database, user or TLS mode, its lane closes the old database connection and logs in again before the next
statement; a statement already running ends where it began. A connection edited or closed with a transaction open
loses it: the server rolls it back, and a warning says so.

An agent's statement or a schema load can arrive while your transaction is open. It does not cost you your changes:

- **PostgreSQL**: it runs, and when it fails your changes stay and you go on. An agent cannot begin or end a transaction
  there, or change its savepoints: such a text is refused.
- **QuestDB**: an agent is refused, with the reason, until you commit or roll back. A schema load waits for that too.
- **cdb**: it runs.

A `COMMIT` after one of your own statements failed shows as failed on PostgreSQL, which kept none of the changes, and on
QuestDB, which kept only what you wrote after the failure. cdb keeps all of it and shows it completed. When the connection
is lost with a transaction open, comando says so, and your next `COMMIT` or `ROLLBACK` shows as failed, unless you began
another transaction first. What you ran in between ran outside a transaction. Quitting comando with a transaction open
loses it too, with no warning.

A transaction an agent began, and in which you ran nothing, takes an agent's statements on every server.

Outside a transaction you began, each run commits by itself. The TLS mode of a connection is `prefer` by default;
the others are `disable`, `allow`, `require`, `verify-ca` and `verify-full`.

**Cancel.** ⌘. cancels the panel's run, queued or running. One that has not started, queued or waiting for a login, is
cancelled at once. A login under way for it ends too, so the next run does not wait for a server that does not answer;
a connection that was still logging in is then closed, unless another panel's run waits for it.
A statement still running 2 s after its cancel has its connection aborted; the lane reconnects on the next run. How
a lane does all this is in [db](modules/db.md).

> **Learn: a serial queue.** Picture one cashier and a line of customers. Nobody is served twice, nobody is served
> at the same time, and the order is the order of arrival. A serial queue gives a program that same calm: tasks
> wait in line and one worker takes them one by one. Things that must not overlap then never do. A database
> connection is such a thing, since it can run one statement at a time. So comando gives each connection a lane,
> and your query and an agent's wait in the same line.

## 3. Results

SQL lands in the Results tab of the lower panel (⌃4), errors included
([Workbench §2.4](workbench.md#24-where-things-land)). The grid and the plot read the rows while the fetch continues.

A run keeps at most 5,000,000 rows or about 1 GB, and is then marked truncated. One query (`SELECT`, `WITH`, `VALUES`
or `TABLE`) shows its rows as they arrive. Any other text, several statements at once included, is read whole before
its first row shows. Only the row limit bounds that read, so it can take hundreds of megabytes of memory,
and more when the rows are wide. To see a large result early, run its query alone.

**The grid** fills the Results tab. A header click sorts (up to 5,000,000 rows; on a larger result it says why not)
off the event thread, so the window stays live while it runs; a second click before it ends wins, and new rows drop
the sort. A SQL NULL sorts after every value, and before them in the reverse order. Columns drag. ⌘F finds in the
cells and passes over a NULL.
A SQL NULL reads `null` in muted italics, told apart from the text `null`. A one-column `EXPLAIN` result shows as a
tree, with a toggle back to rows.

**The plot** is a view. A drag zooms; a double click resets.

| Key | Command | Does |
|---|---|---|
| ⌘J | Plot | Plots the last result. x is the first time column, else the first numeric one. Up to eight more numeric columns are series. At most 2,000,000 points. |
| ⌘⇧J | Plot, refreshing… | The same, re-running the query each period: 5 s by default, 1 to 86,400. Running another statement in the panel, a failure or closing the tab stops it. The corner's **Stop refreshing plots** stops them all. |
| ⌘⇧R | Keep in a tab | Keeps the result in a tab of its own, at most 100,000 rows. The next run spares it. |
| ⌘⇧I | Attach to the editor | Appends rows to the editor, to ask a session about them ([Workbench §2.4](workbench.md#24-where-things-land)). |
| ⌘⇧S | Export view… | The grid as CSV in the order shown; a plot as PNG. NULL is an empty field, empty text is `""`. |

> **Learn: drawing a million points on a thousand pixels.** A screen is perhaps a thousand pixels wide. A series of
> a million points puts a thousand points on each pixel column. Drawing them all is slow and changes nothing you
> can see. One trick: for each column, keep only the lowest and the highest point, and draw one vertical stroke
> between them. The picture is the same, peaks included, at a thousandth of the work. comando's plot does exactly
> this for the visible range, so zooming into two million points stays quick.

## 4. Schema

When a connection opens, its schema loads in the background. A `CREATE`, `ALTER`, `DROP`, `TRUNCATE` or `RENAME`
from the editor or from an agent reloads it. The schema feeds two things:

- **Completion** (⌃Space or ⌥Esc): keywords, then the tables and columns of the bound connection.
- **The explorer** (⌘⇧E, or **Explore the schema** in the palette): a tree in the side pane. A table's menu inserts
  `SELECT * FROM <table> LIMIT 100;` at the editor's caret; a column's inserts its name.

## 5. The machine's cdb

[cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md) is comando's own time-series database, and this machine
runs one server of it ([why](adr/0180-cdb-is-the-machine-server.md)). Every comando instance and every kit share it:
it is where the measures of agent work are kept. The database button in the corner starts and stops it; so do
**Start the machine's cdb** and **Stop the machine's cdb** in the palette. comando starts it
with a `bash` script.

| Fact | Value |
|---|---|
| Listeners | PG wire 8812 and HTTP 9000, both on `127.0.0.1` |
| Data and files | `~/.comando-cdb/` |
| Log | Help ▸ **Show cdb's log** |
| Starts | at the button, or when an instance or a kit first writes a metric |
| Stops | only from the comando that started it; the tooltip elsewhere says who that is |
| Holds | every instance's metrics and the kit's measurements |
| Restarts | when it dies; and, if this comando started it, when it hangs, when comando brings another version of cdb, or when a table needs a restart to go on. Not after you stop it here. One warning if it cannot |

It keeps running when the comando that started it quits. The **local cdb** connection reaches it. Its SQL, its
access secrets, backup and restore are in [cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md) and
[cdb SQL](https://github.com/marregui/cdb/blob/main/docs/cdb-sql.md).

## 6. Agents and your databases

An agent has every action you have ([why](adr/0121-an-agent-has-every-action-the-user-has.md)), the database's
included. Through comando's MCP tools a session can save, test, open and close a connection, open its schema
explorer, and run SQL with `db_run_sql`, or in a panel with `panel_run` and `panel_refresh`, on the connection's
lane. A read-only statement runs. One that writes raises an SQL write card in the Approvals tab, and runs only once the
card is allowed: by you with **Run**, or by a session unrelated to the one that asked
([the tools' rules](claude-code.md#32-the-tools)). On a production connection it is refused. Clearing a connection's
production mark, or lowering its TLS mode, raises a card that only you answer. What counts as read-only, and the
rest of the safety rules, are in [Claude Code §4.2](claude-code.md#42-sql-from-claude).

An agent never replaces a statement someone else has running in a panel. A run stays with the session that started it,
through a refresh and a rename of the session; once the session is removed, only you replace it.

## Where next

- [Workbench](workbench.md): the window the database lives in, and how a block becomes SQL or a prompt.
- [Claude Code in comando](claude-code.md): the tools an agent uses, and the approvals that guard them.
- [cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md): the database behind the **local cdb** connection.
- [cdb SQL](https://github.com/marregui/cdb/blob/main/docs/cdb-sql.md): the SQL cdb speaks.
