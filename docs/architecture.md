# Architecture

![What runs on your machine: comando is one JVM holding the window, the reducer, the adapters, the MCP server, and a cdb in this JVM only for a connection whose host is cdb; each running session is a claude -p process, or a codex app-server process for a Codex session; beside them run the machine's cdb server, and your own database servers](images/arch-processes.svg)

## In one paragraph

comando is a harness: a place where you work with agents in a way that is organised, predictable, improvable and
measurable, with every view in one client. It is one Java process with a window, written in Java 25 with Swing. The
core is the agent sessions it runs (Claude Code, and Codex), the MCP server those sessions call back into, the
approvals you answer, and the measures it keeps of every run. Connecting to databases is a bonus on top: the `db`
module serves it, and [Databases](databases.md) shows it from your side. This page is for you if you want to change
comando, or to learn how a program of this size stays understandable. It shows the pieces, how one command travels
through them, which threads do the work, and what lands on disk. Each module has a page of its own under `modules/`;
this page shows how they fit.

## 1. What runs on your machine

Look at the picture above. It holds four kinds of process.

| Thing | What it is | How comando talks to it |
|---|---|---|
| comando | one JVM: the window, the state, the adapters, an MCP server; a connection whose host is `cdb` opens a cdb inside it ([db](modules/db.md#5-cdb-without-a-network)) | — |
| A session | one `claude -p` process per running Claude session (Claude Code without its own screen), or one `codex app-server` process per Codex session | two pipes, and HTTP back to comando |
| The machine's cdb | comando's own database as a server process of its own; one per machine, it outlives comando, and holds the metrics and the **local cdb** connection's tables | the PG wire protocol, on `127.0.0.1` |
| Your databases | PostgreSQL or QuestDB servers you connect to | the PG wire protocol (JDBC) |

Nothing here listens on the network: every server comando starts binds `127.0.0.1`.

> **Learn: a process.** A process is a running program with its own memory. Two processes cannot read each other's
> memory, so a crash in one does not corrupt the other. They talk through channels the operating system gives them:
> pipes, sockets, files. comando runs each Claude Code session as its own process. A session that hangs or dies leaves
> the window, and every other session, working.

## 2. Modules

![comando's eight modules and their dependencies: app on top depends on ui, claude, mcp, tools and db; each of those depends on core; db also depends on the cdb library's jar; core depends on the JDK alone; testkit holds the fakes the tests share](images/arch-modules.svg)

The code is eight Gradle modules. An arrow in the picture means "depends on". Arrows only point down, so there are no
cycles.

| Module | What it holds | Depends on | Page |
|---|---|---|---|
| `core` | the state, the intents, the reducer, the effects, the ports, the thread kit, JSON | the JDK | [core](modules/core.md) |
| `testkit` | fakes for the ports, fixtures; used by tests only | `core` | [testkit](modules/testkit.md) |
| `db` | the bonus database feature: one lane per connection, results, schema reads | `core`, cdb (the released `dev.marregui:cdb` jar, [marregui/cdb](https://github.com/marregui/cdb)), the PostgreSQL JDBC driver | [db](modules/db.md) |
| `claude` | one `claude -p` or `codex app-server` process per session, its stream turned into transcript blocks | `core` | [claude](modules/claude.md) |
| `mcp` | the MCP server: the tools Claude calls and approvals | `core` | [mcp](modules/mcp.md) |
| `tools` | Gradle runs, folder reads, git | `core` | [tools](modules/tools.md) |
| `ui` | the Swing window: panels, widgets, themes, the terminal | `core`, and the UI libraries | [ui](modules/ui.md) |
| `app` | the wiring, the store files, the servers comando starts, `main` | every module above except `testkit`, which only its tests use | [app](modules/app.md) |

Three rules shape this picture.

- **`core` knows nobody.** It has no dependency but the JDK. It has no UI, no JDBC and no network: it never opens a
  window, a database connection or a socket. It does read and write files and start processes, through small helpers
  of its own (`AtomicFiles`, `Mapped`, `Processes`).
- **The adapters do not know each other.** `ui` cannot call `db`; `claude` cannot call `mcp`. They meet only in `core`'s
  types.
- **Only `app` sees everything.** It builds each part and hands it to the others. So the whole program is wired in one
  place.

> **Learn: a dependency graph.** Draw each module as a dot and each "needs" as an arrow. If you can follow arrows and
> come back to where you started, you have a cycle. Two pieces in a cycle cannot be understood, built or tested apart.
> A graph without cycles has layers. You can read it bottom-up, and a change at the top never breaks the bottom.
> comando's build enforces its layers: a module can only import what its build file names.

## 3. One command, start to end

![One command's path: a key on the EDT becomes an intent in the queue; the reducer applies it on its own thread and returns the next AppState and a list of effects; the effect router hands each effect to its port; the adapters do the work on their own threads and report back with intents; the window renders the state; Claude Code's calls to the MCP server become intents too](images/command-flow.svg)

You type a block and press a key. Here is what happens.

1. **The key becomes an intent.** The window runs on Swing's thread, the EDT. It does no work itself. It describes what
   you asked as a small immutable value, an *intent*, and puts it on a queue.
2. **The reducer applies it.** One thread, `comando-reducer`, takes intents one at a time. For each it calls
   `Reducer.apply(state, intent)`, which returns the next state and a list of *effects*.
3. **Effects go out.** `EffectRouter` hands each effect to its port. An effect says "run this SQL" or "send this
   prompt"; it does not do it.
4. **An adapter does the work.** The adapter behind the port queues the work on its own thread and returns at once.
5. **Results come back as intents.** Rows, events and failures enter the same queue as your key did.
6. **The window follows the state.** After each intent the window is told. It draws the latest state, on the EDT.

### Where a block goes

A *block* is the run of lines around the caret, up to a blank line. Three keys send it.

| Key (Ctrl for ⌘ on Linux) | Sends the block |
|---|---|
| ⌘⏎ | where `Classifier` says: SQL to the database, a prompt or a command to Claude |
| ⌘⇧⏎ | to the panel's Claude session |
| ⌥⏎ | to the panel's database, as SQL |

`Classifier` in `core.dispatch` decides, by the first of five rules that fits:
[Workbench §2.2](workbench.md#22-sql-or-prompt).

The tutorial shows this from the user's side: [Tutorial](tutorial.md).

> **Learn: an event loop.** An event loop is one thread that takes messages from a queue and handles them one by one.
> Nothing else touches the data it owns, so that data needs no locks, and two things can never happen "at the same
> time". The price is one rule: a handler must be quick, because everyone behind it waits. Slow work goes elsewhere and
> reports back with a new message. comando has two event loops: the EDT owns the window, the reducer owns the state.

## 4. State, intents, effects

The whole program state is one immutable record, `AppState`. Nothing changes it in place. The reducer builds the next
one, and publishes it for every thread to read.

| In `AppState` | Meaning |
|---|---|
| `panels`, `closed`, `focused` | the open panels, the closed ones you can reopen, the one with the caret |
| `connections`, `sessions`, `folders` | the three things a panel works with: a database, a Claude session, folders of files |
| `runs` | the SQL statements now running, at most one per panel |
| `approvals` | the cards waiting for your answer |
| `views`, `lowerTab`, `panelTabs` | what the lower half of each panel shows |
| `notice`, `notices` | the status bar's message, and the recent ones |
| `nextId` | a counter: every run and request gets a fresh id |

The names are what you read from a state. Three smaller records hold some of them together: `PanelSet` the panels,
`PanelTabs` the lower half's tabs, `Noticeboard` the messages.

The state holds names and ids only. Big data stays out of it: result rows, transcripts, console output, schemas. They
live in *stores*, each written by one owner and referenced from the state by id. A copy of the state stays cheap.

- **An intent** is something that happened: a key, a row batch, a session event. `Intent` is a sealed interface of 95
  records.
- **An effect** is something to do: open a connection, send a prompt, save a file. `Effect` is a sealed interface of 42
  records.
- **The reducer** is a pure function between them. The same state, intent, clock time, home folder and checkpoint
  setting always give the same result.
  It lives in `core.reduce`, split by domain: `PanelRules`, `SessionRules`, `TurnRules`, `QueryRules`, `ApprovalRules`,
  `FolderRules`, `ViewRules`, `EffectRules`.

Two things follow from "pure". A test feeds intents and compares states, with no database, no Claude and no window.
And a recorded run replays: start comando with `-Dcomando.recordIntents=true` and it writes every intent to
`logs/intents-<millis>.jsonl`.

Late answers are dropped by id. Every SQL run gets an id from `nextId`, and a panel holds one run. An event that
carries any other id changes nothing.

The detail of every intent, effect and rule: [core](modules/core.md).

> **Learn: immutable state and a reducer.** Imagine a game where every move produces a new photo of the board. Nobody
> may draw on an old photo. Any player can look at any photo without fear that it changes under their eyes.
> That is immutable state. A *reducer* is the rule book: given a photo and a move, it returns the next photo. Bugs get
> easier to find, because every change has one cause you can name: the intent that produced it.

## 5. Ports and adapters

![Ports and adapters: core declares six ports its effects go to; in the app each port is implemented by an adapter of another module; in a test one fake from testkit, RecordingPorts, implements all six and records each call](images/arch-ports.svg)

A *port* is a Java interface in `core.port`. It says what `core` needs from the world, in `core`'s own words. An
*adapter* is a class in another module that implements it. Effects leave through six ports.

| Port | An effect asks it to | Adapter | Module |
|---|---|---|---|
| `DatabasePort` | open, run, cancel, close | `DbRouter`, over `DbAdapter` and `CdbAdapter` | [db](modules/db.md) |
| `ClaudePort` | start a session, send a prompt, interrupt, stop | `EnginePort`, over `ClaudeAdapter` and `CodexAdapter`: each call goes to the adapter of the session's engine | [claude](modules/claude.md) |
| `ApprovalPort` | hand your answer to a waiting card | `McpServer` | [mcp](modules/mcp.md) |
| `UiPort` | do what only the window can | `ComandoUi` | [ui](modules/ui.md) |
| `PersistencePort` | save specs and panels | `Store` | [app](modules/app.md) |
| `ToolPort` | run Gradle, read folders, run git | `ToolsAdapter` | [tools](modules/tools.md) |

Other ports carry calls between adapters without letting them import each other. Each is declared in `core` and handed
over by `app`.

| Port | Lets | Implemented by |
|---|---|---|
| `IntentSink` | any adapter send an intent | `StateLoop` |
| `QueryPort` | the MCP tools run SQL for Claude | `DbRouter` |
| `McpGateway` | a session's process get its MCP address and token | `McpServer` |
| `TerminalPort` | the MCP tools reach a panel's terminal | `TerminalAccess` in `ui` |
| `PagePort` | the MCP tools read the HTML pages panels show | `PageAccess` in `ui` |
| `SearchPort` | the window search files and conversations | `Searcher` in `app` |
| `TopicPort` | the window ask for a panel's topic line | `ClaudeTopics` in `claude` |
| `ServerSwitch` | the MCP tools start or stop a local server, as your button does | `MachineCdb` in `app` |
| `Clock`, `WaitLog` | code read the time, and record how long a wait took | the system clock, `MetricsLog` in `claude` |

In a test, `testkit` brings the plugs instead: `RecordingPorts` implements all six effect ports and keeps each call
with every argument. See [testkit](modules/testkit.md).

> **Learn: ports and adapters.** A wall socket does not care whether you plug in a lamp or a phone charger. It only
> fixes the shape of the plug. A port is that socket, written as an interface. The core of the program talks to
> sockets, never to a lamp. So you can swap PostgreSQL for a fake that records calls, and the core cannot tell. This
> shape has a second name, *hexagonal architecture*.

## 6. Threads

![comando's six kinds of thread: three use operating-system threads, the event loops, the watchdog and one reader per running Claude session; three are virtual threads, strands, errands and forks, of which there may be any number; one strand, the disk's, has an operating-system thread of its own](images/arch-threads.svg)

This section is the thread rules. `core.loop.Threads`, `core.loop.Processes` and `ThreadRulesTest` cite it.

Every thread the window starts for itself is one of six kinds. The first three use operating-system threads, and so
does one strand, the disk's. That budget is fixed: **three, plus one per running Claude session**, whatever the number
of folders, panels or runs: the reducer, the watchdog and, while files are written, the disk's strand.
A few named threads sit [outside the budget](#outside-the-budget).

| # | Kind | What it is | Threads |
|---|---|---|---|
| K1 | Event loop | owns the state or the toolkit; never blocks | the EDT (AWT's own); `comando-reducer` (platform) |
| K2 | Watchdog | must run while what it watches is stuck | one `watchdog` (platform), shared by the EDT and the reducer |
| K3 | Session reader | reads a session's pipe; a pipe read holds a real thread even from a virtual one | `claude-out-<session>` (platform), one per running Claude session |
| K4 | Strand | work in order on one resource; its waits hold no operating-system thread | one virtual thread each, from `Threads.strand` or `Threads.timedStrand`; the disk's, `disk-force`, is a platform thread, as a force to the disk holds a real one |
| K5 | Errand | one blocking call started by a gesture or an event, then gone | a virtual thread from its owner's `Errands` |
| K6 | Fork | a helper its caller collects in the same call, with a bound | a virtual thread from `Threads.fork` |

### The rules

1. **An event loop never blocks.** No I/O, no lock that another thread holds for long, no wait. Blocking work moves to
   a strand or an errand.
2. **Threads come from the thread kit.** Virtual threads come from `Threads`; a per-task virtual executor is its
   `Threads.perTask`, which names the threads. No executor, thread pool or `java.util.Timer` is built
   outside it. Platform threads are started by `StateLoop`, `Watchdog` and `ClaudeProcess`, by `Threads` for the
   disk's strand, and by `Main` for quitting: its `exit` and `shutdown` threads.
3. **`cdb` owns its threads.** cdb, a library from its own repository, depends on the JDK alone, so it cannot take the
   thread kit. Its platform threads come from `Applier`, `QueryPool`, `LogForcer` and its launcher's shutdown hook.
   Its server's admission starts virtual request threads. See [cdb](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md).
4. **Nothing runs on the shared fork-join pool.** No `parallelStream`, no `.parallel()` on a stream, no parallel
   `StreamSupport` stream, no `Arrays.parallel*`, no `ForkJoinPool` or `ForkJoinTask` call, and no
   `CompletableFuture.*Async` without an executor. Work spread over the cores goes to forks.
5. **Every thread has an owner that stops it.** An owner's `close()` interrupts its threads and waits a bound. A thread
   still alive at the bound is logged with its owner. The disk's strand serves every writer: it ends by itself
   after 5 s without a file to force, and `App.close()` waits last, up to 2 s, for the work it still has.
6. **A program run to its end goes through `Processes`.** Its input and output are temporary files, so no thread sits
   in a pipe read while it runs.

Two tests hold the rules. `ThreadRulesTest` runs with the `app` module's tests, so in every build. It fails when code
outside the lists above starts a platform thread, calls `Thread.ofVirtual`, or builds a pool or a timer, and when a
class other than `AtomicFiles` forces a file to the disk.
`ThreadBudgetTest` opens the real window, so it runs only in `./gradlew :app:uiTest`. It runs more sessions than
the machine has cores (cores + 4), counts the window's own platform threads, and checks that none is left after
the close. It also has four virtual threads per core write files at once, and checks that their forces add no
operating-system thread.

### Outside the budget

The budget counts the window's own threads. These platform threads are the named exceptions:

| Who | Platform threads | When |
|---|---|---|
| `cdb` | `cdb-applier-<name>` and `cdb-log-force-<name>`, one each per store; the `cdb-query-<n>` workers, one pool per process | a connection of kind cdb opens the database in this process |
| The MCP server | `HTTP-Dispatcher`, made by the JDK's HTTP server | while the MCP server runs; its close stops it |
| `Main` | `exit` and `shutdown` | at quit |
| `StateLoop` | `comando-reducer-stopped` | once, when an `Error` ends the reducer's loop: it tells the app |
| `MachineCdb` and `MetricsSink` | a selector thread each, made by the JDK's HTTP client | from the first request to the machine's cdb until the owner's close |
| JavaFX | the toolkit's own threads | from the first HTML page or video view until the process exits ([record 190](adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md), [record 196](adr/0196-mp4-videos-play-in-the-side-pane-through-javafx-media.md)) |

A cdb file force or a CPU-bound query holds an operating-system thread.

### Who owns what

| Owner | Kind | Thread |
|---|---|---|
| `StateLoop` | K1 | `comando-reducer` |
| `Watchdog` | K2 | `watchdog`: started with the first watcher, ended after the last |
| `ClaudeProcess` | K3 | `claude-out-<session>` |
| `DiskThread` | K4 | `disk-force`, a platform thread: forces every written file to the disk and moves it into place; started with the first, ended after 5 s without one |
| `ui`'s `Settings` | K4 | `settings`: writes `settings.json` |
| `ClaudeAdapter` | K4 | `claude-strand-<session>`: owns a session's process and writes its transcript |
| `db`'s `Lane` | K4 | one per connection; it ends when it has no connection and no work |
| `db`'s `LoginThread` | K6 | `db-login`, one per login: the PostgreSQL driver starts it and waits for it at most 20 s; a cancel of the run it is for, the disconnect of a connection still opening, or the lane's close ends it |
| `CodexAdapter` | K4 | `codex-strand-<session>`: owns a Codex session's server and writes its transcript |
| `Errands` of `App`, `MachineCdb`, `MetricsSink`, `ClaudeAdapter`, `CodexAdapter`, `CodexRpc`, `TurnEffortEndpoint`, `DbAdapter`, `ToolsAdapter`, `UiErrands` | K5 | one virtual thread per call; `CodexRpc`'s include `codex-out-<session>`, the reader of a Codex server's output |

Each module's page lists its own threads and what stops each.

### How work crosses threads

- **Into the reducer.** `IntentSink.dispatch` puts the intent on an unbounded queue. Intents from one thread keep their
  order.
- **Out of the reducer.** A port queues the work on its strand and returns. A port that throws comes back as an intent
  too ([core](modules/core.md#2-the-loop)).
- **To the EDT.** One listener asks for a render through a `Coalescer`: many state changes become at most one pending
  run on the EDT.
- **From the EDT.** Input becomes an intent; blocking work moves to an errand.

### The loops are watched

The watchdog looks at both event loops. A slow handler is the one bug an event loop cannot hide.

| Loop | Stall | Hang |
|---|---|---|
| The reducer | one intent takes 200 ms (`STALL_MILLIS`): a log line naming its slowest part | still applying at 1 s (`HANG_MILLIS`): logged with the thread's stack, while it is stuck |
| The EDT | a 200 ms pause: a log line | past 1 s: logged with the EDT's stack |

A long rendered page would break the EDT's budget, as Swing lays a page out whole in one event. `HtmlPane` reads a page of
more than 50,000 characters off the EDT and lays it out in slices beside the one shown
([record 135](adr/0135-the-comparison-follows-the-theme-and-lies-level.md)).

### Bounded waits

A wait that could last forever carries a bound and says what happens when it runs out.

| Wait | Bound | When it runs out |
|---|---|---|
| An approval card | 24 h | the call is denied, the card withdrawn |
| The reducer at close | 2 s (`CLOSE_MILLIS`) | logged with its stack |
| A written file's force to the disk and its move into place | 10 s on any thread but the event thread | the write fails and the old file stays. The exception is a move already begun, which cannot be called back: the writer waits until it ends, without a bound, and one log line says so |
| The same, on the event thread | 100 ms, shared by the writes that follow a slow one | the writer goes on and the write ends behind it; a failure then is logged and told in a notice |
| The disk's strand at quit | 2 s, after every part has closed | the JVM exits; a file not moved yet keeps its old text |

The other bounds belong to the adapter that waits: see its module page. The reasons for the six kinds and the budget:
[Threads by kind, with a budget](adr/0082-threads-by-kind-with-a-budget.md).

> **Learn: virtual threads.** An operating-system thread is expensive: each needs its own memory for a stack, and the
> system must juggle them all. A *virtual thread* is a thread the Java runtime manages itself. While it waits, for a
> socket or a lock, it gives its operating-system thread to another virtual thread. So a program can afford thousands
> of them, and code can simply wait where it needs to. There is one catch comando measured on JDK 25: a virtual thread
> reading a file or a process pipe, or forcing a file to the disk, keeps its operating-system thread. That is why a
> Claude session's reader and the disk's strand are real threads.

## 7. Sessions

![One session: ClaudeAdapter writes prompts to the claude -p process's standard input and reads its events from standard output, mapping them to transcript blocks and intents; the process calls comando's MCP server over HTTP for tools and approvals; both sides report to the reducer as intents](images/arch-session.svg)

A session is a conversation with Claude Code or Codex. While it runs, it is one process that comando starts and owns:
`claude -p`, or `codex app-server` for a Codex session. comando does not call a model itself: the engine does, with
your login and your settings. A Claude session uses your whole kit; a Codex session uses the parts that
[Claude Code §1.8](claude-code.md#18-codex-sessions) names.

Two channels connect the process and comando.

- **The pipes.** comando writes prompts to the process's standard input and reads events from its standard output.
  Both carry *stream-JSON*: one JSON object per line. `StreamMapper` turns the events into transcript blocks and
  intents.
- **The MCP server.** Claude Code calls back into comando over HTTP, at `POST /mcp` on `127.0.0.1`, on a port the
  system picks. Each process gets its own bearer token, which names the calling session. Through this door Claude
  runs SQL on your connection, places a table or a plot in a panel, and asks for approvals.

**Approvals travel the second channel.** A Claude session's permission question arrives as a tool call, which waits
while a card shows ([Claude Code §4](claude-code.md#4-approvals-and-safety)).

**A Codex session has the same two channels.** It is one `codex app-server` process, started and owned by
`CodexAdapter`. The pipes carry JSON-RPC, one message per line; `CodexRpc` speaks it and `CodexMapper` turns the
events into the same transcript blocks. The process gets its own bearer token for the MCP server, like a `claude -p`
process. The reasons: [Codex sessions over the app server](adr/0197-codex-sessions-over-app-server.md).

What a session can do, and every tool it has: [Claude Code in comando](claude-code.md). The process side:
[claude](modules/claude.md). The server side: [mcp](modules/mcp.md).

> **Learn: pipes and line-delimited JSON.** A pipe is a one-way tube between two processes: what one writes, the other
> reads, in order. Every program has three by default: standard input, output and error. To send structured messages
> through a tube of bytes, both sides need a way to tell where a message ends. The simplest is one JSON object per
> line. comando and Claude Code speak exactly that, so each can be tested with a text file in place of the other.

## 8. Instances

Each running instance has its own JVM, window and data root. See [Workbench](workbench.md#4-running-an-instance)
for how to choose the root and kit.

## 9. Data on disk

![comando's data on disk: the data root holds what you made (specs, panel text, settings), what one run leaves (run, logs, delivered, audit, cache), the cdb connections' folder and the instance's identity; outside it sit the machine's cdb and Claude Code's root with the kit and the conversations](images/arch-disk.svg)

Everything an instance keeps is under one folder, the *data root*. Each file in it, and how it is written, is in
[Workbench §7](workbench.md#7-persistence).

Two things live outside it.

- **`~/.comando-cdb/`**: the machine's cdb, one server for every instance, where comando's measures go. Its registry
  `server.json` holds the pid, the ports and the token. An instance started with `-Dcomando.metrics=false`, as every
  test run is, keeps no metrics and uses a `machine-cdb/` folder in its data root instead.
- **Claude Code's own root**: the kit and each session's conversation. comando reads them; Claude Code writes them.
  See [Kit and brain](kit-and-brain.md).

A crash leaves the old store file or the new one, never half of each, because a store file changes by an
[atomic write](workbench.md#72-store-files).

## 10. Ownership and exit

`App` builds every long-lived part in dependency order and keeps them on a stack. `close()` pops the stack, so parts
close in reverse order, each once. A program that starts cleanly and stops cleanly needs three rules.

- **Every part has one owner.** The owner creates it and closes it. Nobody else does.
- **`close()` is safe to call twice, never throws, and works on a half-built part.** A start that fails rolls back
  through the same path.
- **What the others use closes last.** That is the machine's cdb controller and the window. The cdb server keeps
  running after comando exits.

Quit asks first when work would stop: a running query, a session's turn or background work, a Gradle run, a
shell job. Then `App.close()` runs, and last waits up to 2 s for files still on their way to the disk;
then the JVM exits. The order of every part and what closing it does: [app](modules/app.md).

## Where next

- [core](modules/core.md): the state, the reducer and the thread kit in full.
- [Development](development.md): build, test, and the rules for code.
- [Claude Code in comando](claude-code.md): sessions, tools and approvals from the user's side.
- [cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md): the database comando wrote for itself.
- [The decision records](adr/README.md): why each choice is the way it is.
