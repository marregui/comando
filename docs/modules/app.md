# The `app` module: the composition root

![The app module: Main reads AppConfig and builds App, which plugs one class of each module into the six ports of core](../images/mod-app-overview.svg)

## In one paragraph

`app` is where comando becomes one program. Every other module is a part with no knowledge of
its neighbours. `app` holds `main`, builds each part, plugs them together and closes them in the right order. It also
owns what belongs to no single part: the files comando keeps, the keychain, the intent log, the machine's database
server. Read this page to learn how comando starts, stops, remembers and ships.

## 1. The idea: one place that knows everything

[`core`](core.md) decides and names six ports. Each port is an interface for one kind of effect. A module implements
a port and knows nothing of the other five. Only `app` sees them all. The six, and the class plugged into each:
[Architecture §5](../architecture.md#5-ports-and-adapters).

One line of `App` joins them: `new EffectRouter(db, engines, mcp, ui, store, devTools)`, where `engines` is the
`EnginePort` over the two session adapters. The reducer needs an effect handler before those six exist, so
`App.DeferredEffects` stands in until they do.

`app` connects more than the ports. A part asks for an interface, and `app` hands it another part:

| Who asks | What it gets | Through |
|---|---|---|
| `mcp` `McpTools` | The databases of `db` | The router, given at construction |
| `claude` `ClaudeAdapter`, `CodexAdapter` | The MCP server of `mcp` | Given at construction |
| `ui` | `claude` `ClaudeTopics` | `ComandoUi.Options`, given to `start` |
| `ui`, the Search view | `Searcher` | `ComandoUi.Options` |
| `ui` | `RootSetup`: the kit root, its version and its jobs | `ui`'s `Setup` |
| `mcp` `McpTools` | `MachineCdb`, to start and stop it | `core`'s `ServerSwitch` |
| `mcp` `McpTools` | The terminals of the window | `ComandoUi.terminals` |
| `mcp` `McpTools` | The HTML pages of the window | `core`'s `PagePort` |
| `mcp` `McpTools` | The metrics log, for how long approval cards wait | `core`'s `WaitLog` |

> **Learn: dependency injection and the composition root.** A lamp does not contain a power station. It has a plug,
> and someone else decides what the plug goes into. Code built this way asks for what it needs through an interface
> and never builds it. That keeps each part small, and lets a test plug in a fake. Somebody must still do the
> plugging, once, in one place: that place is the composition root. In comando it is the class `App`, and the test
> fakes live in [`testkit`](testkit.md).

## 2. Start and stop

### What `Main` does

1. Sets the window's appearance, before AWT starts.
2. Reads `AppConfig` from system properties and the environment.
3. Names the instance: `-Dcomando.name`, else `COMANDO_NAME`, else the name in the data root's `instance.json`, else
   one made from the data root's folder: `~/.comando` has no name, `~/.comando-b` is `b`. A name comando keeps for
   itself, such as `main`, is refused: comando says so and exits with 1.
4. Configures logging (`Logging`).
5. Takes the lock `comando.lock` in the data root. A second comando on the same root says so and exits with 1.
6. Builds `App`, adds a shutdown hook that calls `App.close()`, and calls `App.start()`.

The settings `Main` reads are in [Development §4](../development.md#4-configuration).

> **Learn: a file lock.** Two programs that write the same files corrupt them. A lock file is a "busy" sign on the
> door. The first program asks the operating system for the lock and gets it. The second asks, is refused, and
> leaves. The operating system holds the sign, so it comes down even when the program crashes. comando locks
> `comando.lock` with `FileChannel.tryLock()`, and that makes each data root the home of one instance.

### The life of the parts

![The life of the parts: built in dependency order, closed in reverse, with the machine's cdb controller and the window kept for the end](../images/mod-app-lifecycle.svg)

`App` keeps every long-lived part on a stack. The constructor pushes each part as it builds it. `close()` pops, so
the last part built closes first. The table lists the parts in closing order.

| Closes | Part | What it is |
|---|---|---|
| 1 | The kit check's strand | The periodic read of the kit's version and of the queues |
| 2 | `FileViewReloads` | The re-reads of files open in views |
| 3 | `Searcher` | The Search view's searches |
| 4 | `ClaudeTopics` | The short asks behind the tabs' cards |
| 5 | `ToolsAdapter` | Repositories, folders and runs |
| 6 | `CodexAdapter` | The Codex sessions and their servers |
| 7 | The metrics log | What the sessions measure |
| 8 | `ClaudeAdapter` | The Claude Code sessions and their processes |
| 9 | `McpServer` | The tools the sessions call, and the approvals |
| 10 | `LocalImages`, then `MermaidDiagrams` | The pictures and diagrams of previews |
| 11 | `DbRouter` | Your connections, over `DbAdapter` and `CdbAdapter` |
| 12 | The listener for late write failures | Tells you in a notice of a file that could not be written after its writer went on |
| 13 | `StateLoop` | The reducer and its thread |
| 14 | `IntentLog`, when recording | After the loop, so the last intents are on record |
| 15 | `App`'s errands | The checks made at start |
| 16 | `Store` | The stored files; it writes what is pending |
| 17 | `KitGit` | The git runs on the kit root |
| 18 | The kit root | Code that asks for the kit root gets again the one set before this `App` was built |
| 19 | `MachineCdb` | Its errands stop; the server keeps running |
| 20 | `ComandoUi` | The window, greyed and titled "closing…" until then |

The last two parts are built earlier and kept until the other parts have closed.

The rules of closing:

- `close()` first has the window save its unsaved edits (`ComandoUi.saveEdits`).
- A part that throws while closing is logged, and the rest still close.
- A part that takes 100 ms or more to close is named in the log.
- After the last part, `close()` waits up to 2 s for `core`'s disk thread, `disk-force`, to put the written files in
  place. While comando runs, a file that could not be written after its writer went on is told in a notice.
- A start that fails closes what it built, in the same way, and reports its cause.

**The threads of `app`**, and what stops each. The kinds are in [Architecture §6](../architecture.md#6-threads).

| Thread | Does | Stopped by |
|---|---|---|
| strand `store` | writes the store files and the panels' text | `Store.close()`, which writes what is pending and waits up to 5 s |
| strand `store-secrets` | writes and deletes passwords in the keychain | `Store.close()`, which waits up to 11 s: one keychain call and 1 s |
| strand `kit-check` | reads the kit's version every 6 h and the queues every minute | `App.close()`, first; it interrupts and waits 2 s |
| strands `search-scan`, `search-hits` | scan for a search, hand its hits over | `Searcher.close()`, which cancels the search, interrupts and waits 2 s |
| strand `file-view-reloads` | looks at each open file every 250 ms | `FileViewReloads.close()`, which interrupts and waits 2 s |
| errands of `App` | the checks made at start, such as `claude-version` | `App.close()`, through `Errands.close()`: interrupted, 2 s |
| errands of `MachineCdb` | start, check and stop the machine's cdb | `MachineCdb`'s close, through `Errands.close()`: interrupted, 2 s |
| platform thread `exit` | ends the JVM when you quit | the JVM's end |
| platform thread `shutdown` | the shutdown hook: runs `App.close()` | the JVM's end |

### What `App.start()` sets going

| When | What |
|---|---|
| At once | The reducer, then the window |
| At once | A watch on the git repository of every folder |
| Once | The stored conversation of each session that has one |
| Once | A check of Claude Code's version; a problem is shown as a warning |
| Every 250 ms | A look at each file open in a view; a changed file is read again |
| Every 5 s | A read of the folders open in the folder tabs |
| Every 12 min | The plans' usage |
| Every 6 h | The kit's version, on a kit root |
| Every minute | The queues' readings |

## 3. The files comando keeps

![The files comando keeps: the data root, the machine's cdb folder, the keychain, and a safe write](../images/mod-app-files.svg)

Everything one instance remembers lives in its data root. What each file holds is in
[Workbench §7.1](../workbench.md#71-the-data-root). `Store` implements `core`'s `PersistencePort` and `ui`'s
`PanelTexts`.

| File | Written by |
|---|---|
| `connections.json`, `sessions.json`, `folders.json`, `panels.json` | `Store`, through `JsonFile` |
| `kit-folders` | `Store` |
| `panels/*.md` | `PanelFiles` |
| `settings.json` | [`ui`](ui.md)'s `Settings` |
| `themes/*.json` | you; `ui`'s `ThemeFiles` reads them |
| `opened-files` | `ui`'s `OpenedFiles` |
| `help/tutorial.md` | `ui`'s `HelpFiles` |
| `cache/mermaid/`, `cache/images/` | `ui`'s `MermaidDiagrams` and `LocalImages` |
| `comando.lock` | `Main`, which holds it |
| `instance.json` | whoever creates the instance; `Main` reads it |
| `agents.json` | you; [`mcp`](mcp.md) reads it |
| `logs/comando-<n>.log` | `Logging` |
| `logs/intents-<millis>.jsonl` | `IntentLog`, when recording |
| `audit/` | `mcp`'s `AuditLog` |
| `run/` | [`claude`](claude.md)'s `ClaudeAdapter` and `CodexAdapter` |
| `delivered/` | `claude`'s `DeliveredPrompts` |
| `cdb/` | [`db`](db.md)'s `CdbAdapter`, for connections whose host is `cdb` |
| `machine-cdb/` | `MachineCdb`'s server, with `-Dcomando.metrics=false` |

The rules of a store file, kept by `JsonFile`:

- **A version in every file.** The shape is `{"version": n, <key>: [...]}`.
- **Never guess a newer file.** A file of a later version is refused, kept as it is and never written. You are told.
- **Never half a file.** Every write is an [atomic write](../workbench.md#72-store-files).
- **No idle writes.** Bytes equal to the last write are not written again.
- **Keep the evidence.** A file that does not parse is renamed aside, `.corrupt-<time>`. A file that cannot be read
  stays as it is: you are told, and nothing is saved to it until comando starts again.

`Store` writes from immutable snapshots on its own thread, `store`. Panel text is saved 800 ms after its first unsaved
change. `PanelFiles` adds three promises. A panel's file follows the panel's renames. A document bound to its own path
is never renamed or deleted. No file is overwritten after an edit made outside comando.

Why each file carries a version:
[every stored file has a schema and a version](../adr/0133-every-stored-file-has-a-schema-and-a-version.md).

## 4. The keychain

`Secrets` is a small interface: `available`, `read`, `write`, `delete`. `Secrets.Keychain` calls `/usr/bin/security`;
`Secrets.NONE` leaves the password in `connections.json`. `Store` reads the passwords while comando starts, on the
starting thread. It writes and deletes them on a thread of its own, `store-secrets`, so an unlock prompt never holds
back your panel text. Which one applies, and what the keychain holds, is in
[Claude Code §4.3](../claude-code.md#43-secrets).

The reasons:
[passwords in the macOS keychain through `security`](../adr/0020-passwords-in-the-macos-keychain-through-security.md).

## 5. The intent log

![The intent log: recorded as JSON lines while you work, replayed by a test through the real reducer and the real window](../images/mod-app-intent-log.svg)

Start comando with `-Dcomando.recordIntents=true`. `IntentLog` then writes `logs/intents-<millis>.jsonl`:

```
{"at":…,"type":"@state","version":1,"checkpointThreshold":…,"state":{…}}
{"at":…,"type":"SaveSession","intent":{…}}
{"at":…,"type":"Notify","intent":{…}}
```

The first line is the starting state, with the log's version and the checkpoint threshold. The state's fields are written
flat, whichever record groups them in `core`. Each later line
is one intent, in the order the reducer took it. A `@threshold` line records a change of the checkpoint threshold.
Every `password` field is blanked. `IntentLog` observes the `StateLoop` on the reducer thread, so the order is exact.

`IntentLog.read(file)` gives a `Replay`: the first state and the list of intents. `Replay.loop(clock, effects)` builds
a real `StateLoop` from it. The window test `UiReplayTest` plays a recording this way: see [tests](#8-tests).

> **Learn: the append-only log and replay.** A bank does not store only your balance. It stores every deposit and
> withdrawal, in order, and never erases a line. The balance is what you get when you add them up. A program that
> keeps its inputs this way can rebuild any past moment: start from the first state and apply the same inputs. The
> same inputs through the same rules give the same result, every time. comando's reducer is such a rule, so a
> recorded session becomes a test that never drifts.

## 6. The machine's cdb

`MachineCdb` looks after the one cdb server of the machine. The server is a process of its own, started from
`~/.comando-cdb/`, and it outlives comando.

| Fact | Value |
|---|---|
| Listens on | `127.0.0.1`: HTTP on 9000, PostgreSQL wire on 8812 |
| Registry | `server.json`, in its folder |
| Who stops it | Only the instance that started it |
| When comando quits | The server keeps running |
| When comando brings another cdb version | The instance stops the server it owns and starts its own copy of the jar. If the move is refused, it tries again after a minute |
| When that new version exits at its start | The former version runs again, and you get a warning |
| When another instance owns the server | The server stays on its version |
| When it dies | The watchdog starts it again, unless this comando stopped it. After a failed start it waits 1 s, then twice as long each time, up to 60 s |
| When it hangs | Its process runs but leaves 3 live checks in a row unanswered. Its owner then stops it and starts it again |
| When a table is suspended (cdb no longer applies its writes) | Each comando asks `wal_tables()` at most once a minute. The owner restarts the server once for such a table; any other only logs it |
| When the table is still suspended after that | You get one warning. The server is not restarted for that table again until a check finds none suspended |
| When you stop it | This comando leaves it stopped until you, or an agent, start it here. A part that needs cdb meanwhile uses a server that is live, and starts none. Another comando that is running starts the server again |
| When you stop it and it does not answer | comando ends the process it last saw answering. If it never saw one, it leaves the process running and warns you, as the process id may belong to another program. The watchdog does not start it again either way |
| With `-Dcomando.metrics=false` | comando uses a private server, in `machine-cdb/` in the data root |

`MachineCdb` implements three interfaces for three callers: `ui`'s `ServerToggle` (the button), `core`'s
`ServerSwitch` (an agent's tools) and `claude`'s `MetricsEndpoint` (the metrics log).

The server itself: [the `cdb` module](https://github.com/marregui/cdb/blob/main/docs/modules/cdb.md) and
[the cdb guide](https://github.com/marregui/cdb/blob/main/docs/cdb.md). Why one server for the machine:
[cdb is the machine server](../adr/0180-cdb-is-the-machine-server.md).

## 7. What `app` may depend on

| `app` uses | For |
|---|---|
| `core` | The state loop, the reducer, the ports, the kit root (`KitRoot`) |
| `db` | `DbRouter`; `app` reaches `cdb` only through it |
| `claude` | `ClaudeAdapter`, `CodexAdapter`, `ClaudeTopics`, the metrics log |
| `mcp` | `McpServer`, `McpTools` |
| `tools` | `ToolsAdapter`, `KitGit` |
| `ui` | `ComandoUi` |

No module depends on `app`. The module is two packages, `dev.marregui.comando.app` and
`dev.marregui.comando.app.cdb` (the machine's cdb), with these main classes:

| Class | Job |
|---|---|
| `Main`, `AppConfig` | Start, and reading the settings |
| `App` | Builds, wires, starts and closes every part |
| `Store`, `JsonFile`, `PanelFiles` | The stored files |
| `Secrets` | The keychain |
| `IntentLog` | The intent log |
| `Logging` | `System.Logger` to the log files, warnings to stderr |
| `MachineCdb` | The machine's cdb: decides what to do with it, watches it and tells you |
| `CdbProcess` | Starts, stops and moves the server, under the machine folder's `start.lock` |
| `CdbHttp` | Asks the server over HTTP, each question bounded |
| `CdbScripts` | The machine folder's copy of the jar and its `bin/start.sh` |
| `CdbState` | What this comando knows of the server and is doing with it |
| `RootSetup` | `ui`'s `Setup`: the kit root, its version and its jobs |
| `Searcher` | `SearchPort`: one search at a time, at most 1 000 hits |
| `Welcome` | The text of the first panel on a fresh data root |
| `FileViewReloads` | A view read from a file follows it: a changed file is read again, looked at every 250 ms |
| `FileStamp` | A file's modification time and size, by which a write from outside is told |
| `Periodic` | Work done at intervals: a run that fails is logged, and the next one still comes |

## 8. Tests

`app` is the only module that can build the whole program, so the tests of the whole program live here.

### Window tests: `./gradlew :app:uiTest`

The task runs the tests against the real Swing window. Its rules and what each class checks are in
[Development §2](../development.md#2-gradle-tasks) and [§2.1](../development.md#21-the-window-tests), its shards in
[§3](../development.md#3-continuous-integration). Two of the rules have a reason worth knowing here. Each class has a
JVM of its own, so a window left behind by one class cannot disturb the next. One `uiTest` JVM runs at a time on the
machine, because two windows would fight over the focus.

**The window replay.** `UiReplayTest` reads `replay/snapshot.jsonl` with `IntentLog.read`. It builds the loop with
`Replay.loop`, and the window on top. Behind them stand the `RecordingPorts` of `testkit`:
`new EffectRouter(ports, ports, ports, ui, ports, ports)`. No database and no Claude take part. The test checks the
tabs, the lower tabs and the side pane against the final state. It also saves a picture,
`build/reports/replay/snapshot.png`.

### Plain tests: `./gradlew :app:test`

| Tests | Cover |
|---|---|
| `StoreTest`, `JsonFileTest`, `PanelFilesTest`, `JsonGoldenTest` | The store files, byte for byte |
| `ReadOnlyDocumentSaveTest` | Saving a read-only document is refused and told; the panel keeps its text, over a restart too, and saves it once the file can be written |
| `StoreAnswersAfterAnErrorTest` | A write, open or save that ends in an `Error` gives its reason, and the next one works |
| `StoredResultSortTest` | A stored result sorts each column by exact value, `NULL` last |
| `IntentLogTest`, `LoggingTest`, `MainTest`, `AppConfigTest` | The intent log, logging, the lock, the data root |
| `AppCloseTest`, `DataRootFoldersTest` | The closing order, whatever a part throws; the folders of the data root |
| `MachineCdbTest`, `MachineCdbWatchdogTest` | The machine cdb server and its registry; its watchdog |
| `CdbHttpTest` | An answer that comes too slowly, a port no server can have and a closed client all count as no answer |
| `AppMetricsLogTest` | The metrics log chosen: none when the machine's cdb is left out, and no metrics folder in the data root |
| `StoreSaveNowTest`, `FileViewReloadsTest` | ⌘S puts the panels on disk before it completes; a file view follows its file |
| `SearcherTest` | A search's sources run in turn, a new search silences the old, at most 1 000 hits |
| `ApprovalTimeoutTest` | A card waits 24 h, and Claude Code is told to wait longer, so comando answers first |
| `UiTestLockTest`, `NativeThreadsTest` | The `uiTest` lock between JVMs; naming the threads the JVM did not start, for `ThreadBudgetTest` |
| `PeriodicTest`, `SecretsTest` | Periodic work goes on after a failed run; a keychain tool that cannot start is reported, never thrown at the store on a write |
| `UiTestListTest` | Every window test is in the list `uiTest` runs |
| `AdrIndexTest` | The decision records' index repeats each record's title, date, deciders and status |

Six rule tests read the classes or the sources of every module, because only `app` sees every module:

| Test | The rule it holds |
|---|---|
| `ThreadRulesTest` | A platform thread only where a kind needs one; every other thread from `Threads` |
| `ColourRulesTest` | Colours are made and named only in `ui.kit.theme` |
| `LibraryRulesTest` | Libraries that comando replaced with its own code stay out |
| `FileReadRulesTest` | A file is read through `core.files.Mapped` |
| `LoggingRulesTest` | Log messages are shaped `[key=value]` (G-5.3, G-6.5), but for the calls in `logging-baseline.txt` |
| `MemberOrderRulesTest` | Members keep G-10.1's bands, in every file |

All tests run with `comando.metrics=false`, so no test writes to your machine's cdb.

### Tasks that run and ship

The tasks that run and package comando are in [Development §2](../development.md#2-gradle-tasks). The class behind
`:app:snapshot` is `Snapshot`, in `app/src/snapshot/java`.

## Where next

- [The `ui` module](ui.md): the window that `app` builds.
- [The `core` module](core.md): the state loop and the ports.
- [Architecture](../architecture.md): the whole picture.
- [Development](../development.md): build, run, test and configure.
