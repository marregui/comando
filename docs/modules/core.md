# core: the rules in the middle

![core in the middle, the adapter modules plugged into its ports](../images/mod-core-map.svg)

## In one paragraph

`core` is comando's brain without a body. It holds the whole state of the app as one value, the
list of things that can happen, and the rules that turn one into the other. It opens no window and no socket, and its
rules touch no file; it holds the helpers with which other modules read and write files. It names every outside system
as a *port*, an interface, and lets other modules fill it in. Read this page when you want to know how comando decides
anything, or before you add a feature: every feature starts here.

## 1. The idea: decide in one place, act somewhere else

A desktop app talks to slow things: databases, Claude Code, Gradle, the disk. If each of them changed the screen
directly, two answers arriving together would trample each other.

comando splits the work in two. `core` **decides**: given what the app looks like now and what just happened, what
does it look like next, and what must be done? The other modules **act**: they run the SQL, start the session, paint
the window. They report back by telling `core` what happened.

`core` speaks three small vocabularies:

| Word | Type | Meaning | Size |
|---|---|---|---|
| State | `state.AppState` | Everything the app knows, as one immutable record | 10 fields |
| Intent | `intent.Intent` | One thing that happened: a click, an answer, a failure | About a hundred records |
| Effect | `effect.Effect` | One thing to do in the outside world | 42 records |

[Architecture §5](../architecture.md#5-ports-and-adapters) explains ports and adapters. The `core.port` package holds 16
ports, and `EnginePort`, which passes each session's calls to the Claude Code or the Codex adapter. `db`, `claude`,
`mcp`, `tools`, `ui` and `app` hold the adapters, and [testkit](testkit.md) holds the fakes.

## 2. The loop

![An intent enters the queue, the reducer answers with a new state and effects, effects leave through six ports](../images/mod-core-loop.svg)

Everything that happens becomes an `Intent` and waits in one queue. One thread, named `comando-reducer`, takes them
one at a time. `loop.StateLoop` does five things for each:

1. It shows the intent to its observers (the intent log, for one).
2. It calls `reducer.apply(state, intent)`, which returns a `Transition`: the next state and a list of effects.
3. It publishes the next state. Any thread can read it with `state()`.
4. It hands each effect to `effect.EffectRouter`, one `switch` that calls the right port.
5. When the state changed, it tells its listeners, with the previous and the next state. The window redraws from
   that pair.

No step waits for the outside world. A port method starts the work on another thread and returns at once. The answer
comes back later as a new intent, through `port.IntentSink.dispatch`, and goes to the end of the same queue.

| The loop protects itself | How |
|---|---|
| A rule throws a `RuntimeException` | It is logged; the loop takes the next intent |
| A port throws a `RuntimeException` for an effect | It is logged and comes back as `Intent.EffectFailed`: `EffectRules` ends what the effect had started (a connection opening, a run, a turn, a command) as the port's own failure would, or shows an error notice. A failed desktop notification is only logged |
| An `Error` (out of memory, say) | The loop stops for good; later intents are dropped and logged once, and a dialog says comando stopped and must be restarted |
| One intent takes 200 ms or more | One log line names the slowest part |
| The loop holds for 1 s or more | `loop.Watchdog` logs its stack; once the loop moves again, a notice appears in the window |
| comando quits | Queued intents still apply; `close()` waits at most 2 s |

This is an event loop: [Architecture §3](../architecture.md#3-one-command-start-to-end) explains the idea. Its messages
are intents, and the slow work is the effects, done by other threads.

> **Learn: pure functions and immutable state.** A pure function is a vending machine with no memory: the same
> buttons always give the same snack, and pressing them changes nothing else. *Immutable* means a value never
> changes after it is made; to "change" it you build a new one. Put together, they make a program you can replay:
> feed the same intents, get the same states. comando's `reduce.Reducer` is such a function over `AppState`. Beyond
> its two arguments it reads only the clock, the home folder and one setting. That is why a test can check any rule
> with no window and no database.

## 3. State, intents and effects

`AppState` is a Java record. Its fields are mostly lists of smaller records: panels, connections, sessions, folders,
SQL runs, approvals, views, notices. Fields that change together sit in a record of their own: `PanelSet` (open and
closed panels, the focused one), `PanelTabs` and `Noticeboard`; in a session, `Usage` and `Checkpoint`. A change
builds a new `AppState` through a `with…` method and shares everything it did not touch. Its constructor refuses a
state with no panel, or a focus on a panel that is not there.

`Intent` and `Effect` are *sealed* interfaces: the full list of their records sits in one file each.

The rules live in `reduce`. `Reducer` is the only public door; behind it one class per subject keeps the rules
apart: `PanelRules`, `SessionRules`, `TurnRules`, `QueryRules`, `ApprovalRules`, `FolderRules`, `ViewRules`,
`EffectRules`.
`Reducer.refusal(state, intent)` answers in words why an intent would be refused, so an agent's tool can say so
before it sends one.

Many records carry a small state machine as an enum:

| Enum | Values |
|---|---|
| `model.Status` (a connection, a session) | `CLOSED`, `OPENING`, `OPEN`, `CLOSING`, `FAILED` |
| `state.RunStatus` (one SQL run) | `QUEUED`, `RUNNING`, `DONE`, `FAILED`, `CANCELLED` |
| `state.Attention` (what a session needs from you) | `NEEDS_YOU`, `WORKING`, `TO_READ`, `IDLE` |

Big, fast-changing data stays out of `AppState`: result rows, transcript text, console output, schemas. The state
holds only an id; the bytes live in a registry (`result.ResultRegistry`, `transcript.TranscriptRegistry`,
`console.ConsoleRegistry`, `schema.SchemaRegistry`) that one thread writes and others read.

> **Learn: sealed types and the switch that cannot forget.** Suppose you sort mail into boxes and a new kind of
> letter appears. If nobody tells you, it lands on the floor. A *sealed* type tells the compiler the complete list of
> kinds. A `switch` over it must then handle every kind, or the program does not compile. Add a new effect to
> comando and `EffectRouter` stops compiling until you say which port takes it. The mistake is caught at your desk,
> not in front of a user.

## 4. Work off the loop

![A strand runs tasks in order, errands run one thread per job, a fork helps one call](../images/mod-core-threads.svg)

Adapters need threads, and threads leak when everyone starts their own. `core.loop` makes nearly all of them. The
exceptions are listed in [Architecture §6](../architecture.md#6-threads). It offers a few named kinds:

| You need | Use | What you get |
|---|---|---|
| Tasks in order, never two at once | `Threads.strand(name)` | One virtual thread behind a measured queue |
| The same, with delays and periods | `Threads.timedStrand(name)` | A one-thread scheduler |
| A helper inside one call | `Threads.fork(name, task)` | A started virtual thread you join before you return |
| Independent jobs with one owner | `new Errands(owner).start(name, task)` | A thread per job; `close()` interrupts all and waits 2 s |
| To stop executors on quit | `ExecutorStop.now(…)`, `ExecutorStop.drain(…)` | A bounded stop: 2 s by default |
| A regular look at something | `Watchdog.shared().watch(look)` | One platform thread, a look every 100 ms |
| A file forced to the disk | `DiskThread.shared().run(what, task, finish, undo)` | One platform thread that forces the file and moves it into place; its bounds and failures are in [§6](#6-the-toolbox-other-modules-borrow) |
| A child process with limits | `Processes.run(argv, timeout, maxOut)` | Exit code and output; past the limit the process tree is killed |
| To know a queue's depth | `Queues.gauge(name)` | Depth and peak, readable with `Queues.read()` |

The full thread rules, kind by kind, are in [the architecture](../architecture.md). The reasons are in
[threads by kind with a budget](../adr/0082-threads-by-kind-with-a-budget.md).

comando uses virtual threads for every strand, errand and fork; [Architecture §6](../architecture.md#6-threads) explains
them. It keeps platform threads for the few that must never be starved, the loop, the watchdog and the reader of each
Claude session's output, and for forcing files to the disk, which holds a real thread whichever kind asks.

## 5. SQL or a prompt?

![Five questions decide whether a text goes to the database or to Claude](../images/mod-core-classifier.svg)

One editor serves both the database and Claude. `dispatch.Classifier.classify(text)` reads the text you run and
decides where it goes, by the rules in [Workbench §2.2](../workbench.md#22-sql-or-prompt). It only looks at words; it
never calls a database or a model. A `dispatch.Target` names the choice: `AUTO` lets the classifier decide, `SQL` and
`CLAUDE` force a side.

Two helpers cut the text first. `Blocks` splits an editor into runs of non-blank lines, so you run the block under
the cursor. `Statements` splits SQL at semicolons, and knows not to split inside quotes, dollar-quoted strings or
comments.

## 6. The toolbox other modules borrow

`core` also carries small, dependency-free tools that every module needs.

| Package | Main classes | What it gives you |
|---|---|---|
| `json`, `json.bind` | `Json`, `JsonNode`, `ObjectNode`, `ArrayNode`, `Binder` | A JSON parser and writer, and records to JSON and back; a record named with `inline` is written flat, its fields beside its owner's |
| `files` | `Mapped`, `ByteScan`, `OwnerOnly` | Memory-mapped reads, byte search, owner-only permissions |
| `model` | `AtomicFiles`, `VersionedLines`, `KitRoot`, `HomeDir` | Safe file writes, versioned file headers, where the kit is, `~` in paths |
| `result` | `ResultView`, `ResultRegistry`, `ColumnKind`, `Formats`, `DecimalKey` | The shape of a query result, how a cell prints, and decimals ordered and counted by value |
| `transcript` | `Transcript`, `Block`, `StreamedText`, `TranscriptRegistry` | A session's conversation as blocks, one writer and many readers; a streamed text grows without being copied |
| `console` | `Console`, `ConsoleRegistry` | A command's output; past 4 Mi characters only the last 64 Ki are added |
| `view` | `ViewSpec`, `Placement`, `Layout`, `FileView` | What a side or lower view shows: a table, a plot, a tree, a diff, a file |
| `action` | `Action`, `Actions` | The registry of everything you, or an agent, can do |
| `resource` | `ResourceKind`, `ConnectionKind`, `SessionKind`, `FolderKind` | The kinds of thing you configure in a form: connections, sessions, folders |

Why comando owns its JSON code:
[its own JSON implementation](../adr/0157-comando-owns-its-json-mqtt-diff-completion-and-icons.md).
Why every file is mapped: [every file is read mapped](../adr/0140-every-file-is-read-mapped.md).

`model.AtomicFiles` makes every [atomic write](../workbench.md#72-store-files) of comando. It keeps the file's
permissions, writes the file a link points to and leaves the link, and has the disk take the bytes before the move.
`DiskThread` does both last steps for every file, the force and the move, so a virtual thread that writes holds no
operating-system thread. A write that fails removes its temporary file and leaves the target as it was.

In `DiskThread.run(what, task, finish, undo)`, `task` is the force and `finish` the move. `finish` runs only after a
`task` that did not fail, and `undo` runs when either fails. The thread ends 5 s after its last task.

A write returns once the file is in place, on a platform thread as on a virtual one. It waits 10 s for a disk that does
not answer and then gets the failure; the file is not moved after that. Once the move has begun nothing can call it
back, so the writer waits for the move's own result, however long that takes: a write told as failed never replaces the
file later. The event thread alone waits 100 ms, a bound its calls that follow a slow one share until the disk has been
quick for 1 s, and goes on: the write ends behind it, in order, and a failure is logged and told to the listener of
`onLateFailure`. `core` has no AWT, so `App` names the event thread as it starts, through `eventThreadIs`; until then no
thread is taken for it. 64 writes can wait. One that finds no place within its bound fails, whichever thread asks.

At quit, `drain(millis)` waits for the writes left behind. `App` gives it 2 s, after every part has closed. A file not
moved by then keeps its old text.

## 7. What core may depend on

| Direction | Rule |
|---|---|
| `core` depends on | The JDK. Nothing else: no other module, no library |
| `core` tests depend on | [testkit](testkit.md), JUnit, AssertJ |
| Depends on `core` | Every other module that touches state, intents or ports |

This rule is the point of the module. If `core` imported Swing or a database driver, the rules could not run without
them. Keep it that way: a new outside system means a new port here and an adapter elsewhere.

## 8. Tests

Run them with `./gradlew :core:test`. They need no display, no network and no database.

| Area | Tests |
|---|---|
| The rules | `ReducerTest`, `ReducerAttentionTest`, `ReducerNoticeAndLayoutTest`, `ReducerSubagentTest`, `ReducerChangesTest`, `ReducerFamilyTest`, `ReducerEtaTest`, `ReducerLowerTabTest`, `ReducerPartitionTest`, `ReducerFloatTest`, `ReducerJudgedSqlTest`, `EffectRulesTest`, `UnsentTurnTest` |
| The loop and threads | `StateLoopTest`, `ThreadKitTest`, `ExecutorStopTest`, `WatchdogTest`, `DiskThreadTest`, `ProcessesTest`, `QueuesTest`, `NotifyLoggedTest` |
| Routing | `EffectRouterTest`, `EnginePortTest` |
| Intents and specs | `FromAgentTest`, `SessionSpecTest` |
| SQL or a prompt | `ClassifierTest`, `BlocksTest`, `StatementsTest` |
| JSON | `JsonParserTest`, `JsonWriterTest`, `JsonNodeTest`, `JsonContainerTest`, `JsonGoldenTest`, `BinderTest` |
| Files | `AtomicFilesTest`, `InterruptedWriteTest`, `WriteOnlyTargetTest`, `MappedTest`, `MappedCutTest`, `ByteScanTest`, `OwnerOnlyTest` |
| Results, transcripts, consoles | `FormatsTest`, `ResultTextTest`, `ResultStatsTest`, `TranscriptTest`, `TopicSourceTest`, `ConsoleTest` |
| Kit and model | `KitRootTest`, `KitVersionTest`, `KitFoldersTest`, `KitJobTest`, `HomeDirTest`, `InstanceNameTest`, `LinearTicketsTest` |
| State, views | `AttentionTest`, `ReflectionTest`, `SessionEtaTest`, `ResourceKindTest`, `FileViewTest`, `ClipTest`, `DayIndexTest` |

## Where next

- [The architecture](../architecture.md): how the modules fit together, and the thread rules.
- [testkit](testkit.md): the fakes that let these rules run alone.
- [db](db.md): a full adapter behind two ports, with lanes and cancel.
- [ui](ui.md): the listener that turns each new state into pixels.
- [app](app.md): where the loop, the router and the adapters are wired together.
