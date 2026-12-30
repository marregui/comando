# claude: the Claude Code and Codex adapters

![The claude module: EnginePort sends each session to ClaudeAdapter or CodexAdapter, each with a process, a strand and a mapper per session](../images/mod-claude-map.svg)

## In one paragraph

`claude` is the module that runs the agent sessions at the core of comando's harness. For a Claude Code session it
starts one `claude -p` process, writes your prompts to it, and turns what it prints into transcript blocks and
intents; a Codex session gets the same treatment from one `codex app-server` process. The rest of comando never sees
a process or a line of JSON. This page is for engineers who change these adapters. To use sessions, or if agents,
tools and tokens are new to you, read [Claude Code in comando](../claude-code.md).

## 1. The idea: a program driven through its pipes

Claude Code is a command-line program. Run with `-p`, it has no screen: it reads messages on its input and
writes events on its output. comando holds both ends.

comando and Claude Code agree on one rule: every line is one JSON object. [Architecture §7](../architecture.md#7-sessions)
explains pipes and why the rule works.

## 2. What it offers

Two adapters, one for each engine. `ClaudeAdapter` implements `core`'s `ClaudePort` for Claude Code sessions. `app`
constructs it with an `IntentSink`, a `TranscriptRegistry`, an `McpGateway` and a `ClaudeSettings`.

| Port method | Does |
|---|---|
| `start`, `stop` | Start a session's process; end it and what it started. |
| `send` | Write one user message to the running process. |
| `interrupt` | Ask the running turn to stop. |
| `clearTranscript`, `loadHistory`, `forget` | Empty the tab; load a stored conversation; end the session's process by the steps of a stop, then drop the session. |
| `showSubagent` | Open a view that follows one sub-agent's conversation. |

Every method returns at once. The work runs on the session's strand.

`CodexAdapter` implements the same port for Codex sessions. `app` puts both behind `core`'s
`EnginePort`, which sends each session's calls to the adapter of the engine its model names.

The module is two packages. `dev.marregui.comando.claude` holds the Claude Code side and what both share:

| Group | Classes | Role |
|---|---|---|
| The session | `ClaudeAdapter`, `ClaudeCommand`, `ClaudeProcess`, `StreamMapper` | Start, feed and read one process per session. |
| A child's pipes, for both engines | `ChildStdin`, `ChildLines`, `ChildStderr` | Input queued to 1,024 lines, one past them refused with a warning; output read line by line, a line over 64 Mi characters skipped with a warning; the end of the error output, 40 lines and 64 KB. |
| A child's end, for both engines | `ChildTree` | Waits until a process and all it started have ended, or a deadline has passed. It looks every 20 ms, so it also finds what the tree starts while it ends. |
| One process per conversation, for both engines | `FormerProcesses` | What a start waits for: the runs asked to end and not seen ended, and the removed sessions of the same conversation. A run whose engine has ended and whose stop has run to its SIGKILL holds no start back. |
| What ran | `RunSettings`, `BaseEffort`, `ClaudeVersion` | The model and effort of each message; whether the installed version is in the tested range. |
| Metrics | `MetricsLog`, `MetricsLines`, `MetricsSink`, `MetricsEndpoint` | One line per event, sent in batches to the machine's cdb; the tables are in [Claude Code §3.4](../claude-code.md#34-metrics). |
| Asking cdb | `CdbExec` | One question to a cdb server over HTTP, the whole answer within a bound; [`app`](app.md)'s `CdbHttp` asks through it too. |
| Sub-agents | `SubagentFiles` | Find and read the conversations Claude Code stores for sub-agents. |
| Stored conversations | `SessionCatalogue`, `TranscriptSearch` | List them for import; search them. |
| Side readings | `PlanUsageReader`, `CodexUsageReader`, `ClaudeTopics`, `GitBranch`, `SessionSubjects` | The usage of the Claude and the Codex plan; the summary on a tab's card, asked of a small model; a session's branch; the repositories it writes to. |
| The launch | `RootLaunch`, `KitJson`, `KitJobsCli`, `ClaudeSettings`, `UiInstructions` | The environment and settings a process starts with. |
| Delivered prompts | `DeliveredPrompts` | The prompts comando delivered to a session from another session, kept in the data root's `delivered/` so a reloaded transcript names their sender. |
| Processes left by a crash | `SessionProcesses` | A file per running process in `run/`; a session's start ends the one a crashed comando left ([record 204](../adr/0204-a-start-ends-what-a-crash-left.md)). |

`dev.marregui.comando.claude.codex` holds the Codex side:

| Group | Classes | Role |
|---|---|---|
| The session | `CodexAdapter`, `CodexRpc`, `CodexEvents`, `CodexMapper`, `CodexHistory` | Start one `codex app-server` per session, speak its JSON-RPC over the pipes, turn its items into blocks, replay a stored thread. |
| The launch | `CodexSettings`, `CodexConfig`, `CodexInstructions` | The command, the thread's configuration with the user's MCP servers turned off, the instructions a session starts with. |
| Effort | `TurnEffortEndpoint` | A loopback listener through which a running turn asks to raise its own effort to high. |

## 3. How a session runs

Each session has four parts, shown in the picture at the top of this page.

1. **The command.** `ClaudeCommand` builds the arguments: `-p`, JSON lines in and out, partial messages, hook
   events and sub-agent text. A new conversation gets `--session-id`, a stored one `--resume`, a copy `--resume`
   with `--fork-session`.
2. **The process.** `ClaudeProcess` owns the operating-system process. A platform thread reads its output. A
   virtual thread writes its input from a queue. Error output goes to a file, read once at the exit.
3. **The strand.** Every output line, prompt, history load and exit runs on `claude-strand-<session>`, in
   order. The strand is the only writer of the session's transcript.
4. **The mapper.** `StreamMapper` turns each event into blocks and intents.

When comando's MCP server runs, the command also carries `--mcp-config` and
`--permission-prompt-tool mcp__comando__approve`. Claude Code then sends its permission questions to comando,
and you answer them on a card. [mcp](mcp.md) describes that server.

**Stopping.** `stop` records the process tree and runs the sequence in
[Claude Code §1.3](../claude-code.md#13-turns-interrupt-stop) on it. After a crash, `SessionProcesses` ends what
was left at the session's next start.

> **Learn: a strand.** Two people editing one sentence at once make a mess. One fix is a lock: whoever holds the
> pen writes. Another is a queue: everyone hands notes to one writer, who applies them in order. A strand is that
> one writer, a thread that takes tasks one at a time. A session's transcript needs no lock, because only its
> strand ever touches it.

## 4. From events to blocks

![How StreamMapper turns each JSON event into a transcript block or an intent](../images/mod-claude-stream.svg)

`StreamMapper` handles each event as the table in
[Claude Code §1.2](../claude-code.md#12-mapping-the-stream) says. It writes the blocks to the session's
transcript and dispatches `SessionInit`, `SessionTurnRunning`, `SessionActivity`, `SessionTasksChanged`,
`SessionContext`, `SessionRanAt` and `SessionTurnEnded`.

## 5. Beside the sessions

The classes that work beside the sessions are in the table of [§2](#2-what-it-offers); their limits are in
[Claude Code §1](../claude-code.md#1-the-claude-bridge) and, for the metrics, [§3.4](../claude-code.md#34-metrics).

## 6. Threads

| Thread | Kind | Work |
|---|---|---|
| `claude-out-<session>` | platform | Reads the process's output. The one operating-system thread a session costs. |
| `claude-in-<session>`, `claude-exit-<session>` | virtual | Write the input; wait for the exit. |
| `claude-tree-<pid>` | virtual | Records what a process's tree starts while it ends. |
| `claude-strand-<session>` | strand | Everything that touches the session's state. |
| `claude-timer` | timed strand | The SIGTERM and SIGKILL delays of a stop. |
| `subagent-tail` | timed strand | Follows sub-agent files. |
| `plan-usage`, `topic-reader` | a timed strand, a strand | The plan's usage every 12 minutes; the summary on a tab's card, when a tab needs one. |
| `codex-strand-<session>` | strand | Everything that touches a Codex session's state. |
| `metrics-sink` | virtual | Sends the metrics to cdb in batches. |
| `codex-in-<session>`, `codex-out-<session>`, `codex-exit-<session>` | virtual | Write a Codex server's input; read its output; wait for its exit. |
| `codex-close-<session>`, `codex-close-reader-<session>` | virtual | End the Codex servers when comando quits. |
| `turn-effort-listener-adapter`, `turn-effort-request-adapter` | virtual | Accept a turn's request for more effort; answer it. |
| `transcript-search-<n>`, `cdb-exec` | fork | Search the stored conversations; ask a cdb server one question. |

How a session's process is ended, and how long a start waits for it, is in [Claude Code
§1.3](../claude-code.md#13-turns-interrupt-stop), and for Codex in [§1.8](../claude-code.md#18-codex-sessions). When
comando quits, `ClaudeAdapter.close()` ends every session's process and deletes the MCP config files it wrote.
Removing a Claude session waits on its strand, at most 5.5 s, until its process has ended. A start refused after its
wait says "cannot start beside the conversation's former process, which has not ended".

## 7. Dependencies allowed

- `claude` depends on `core` and the JDK. It reaches the MCP server only through `core`'s `McpGateway`.
- Only `app` depends on `claude`. No other module names a class of it.
- `ClaudeAdapter` never touches the state: it dispatches intents, as every adapter does.

## 8. Tests

Run them with `./gradlew :claude:test`. No test starts the real Claude Code.

| Tests | Prove |
|---|---|
| `ClaudeAdapterTest`, `ClaudeAdapterStopTest`, `ClaudeAdapterFormerProcessTest` | Whole sessions against fake CLI scripts: a normal run, a crash, sub-agents; how a process is ended; never two on one conversation. |
| `SessionProcessesTest` | What a crash left is ended; a reused pid and a running comando's process are not. |
| `ClaudeProcessTest`, `ClaudeCommandTest` | Output delivered whole before the exit; the command line of a new, resumed or forked session. |
| `ChildLinesTest`, `ChildStderrTest` | A line past the limit is skipped and the next one read; the bounds of the error output kept. |
| `StreamMapperTest` | Each event's blocks and intents. |
| `MetricsLinesTest`, `MetricsSinkTest`, `MetricsSinkShadowTest`, `MetricsSinkErrorTest` | The lines' format; batching and dropping. |
| `CdbExecTest` | A cdb that starts an answer and stalls holds the caller no longer than the bound. |
| `SubagentFilesTest`, `SubagentFollowTest`, `SubagentTailEdgesTest`, `SubagentViewTest` | Finding, following and showing sub-agent conversations. |
| `SessionCatalogueTest`, `TranscriptSearchTest` | Listing and searching stored conversations. |
| `RootLaunchTest`, `KitJsonTest`, `KitJobsCliTest` | The launch environment, the kit's manifest and its jobs. |
| `RunSettingsTest`, `ClaudeVersionTest`, `MetricsTest` | The model and effort of each message; the version range; live turns' metrics kept, replayed history's not. |
| `PlanUsageReaderTest`, `CodexUsageReaderTest`, `ClaudeTopicsTest`, `GitBranchTest`, `SessionSubjectsTest` | The side readings. |
| `UiInstructionsTest`, `SkillInstructionsTest`, `DeliveredPromptsTest`, `SubagentFilesProbeTest` | The instructions a session starts with, the kit's skills among them; delivered prompts; sub-agent files read from generated input. |
| `CodexAdapterTest`, `CodexAdapterFormerServerTest`, `CodexAdapterUnansweredTest`, `CodexRpcTest`, `CodexMapperTest`, `CodexConfigTest`, `CodexInstructionsTest`, `TurnEffortEndpointTest` | Codex sessions against a fake `codex app-server` script, the JSON-RPC, the mapping, the launch, the effort listener. |

## Where next

- [Claude Code in comando](../claude-code.md): sessions, cards and sub-agents as you use them.
- [mcp](mcp.md): the tools a session calls back into comando.
- [core](core.md): `ClaudePort`, intents and the event loop.
- [Kit and brain](../kit-and-brain.md): what a session starts with.
- [Architecture](../architecture.md): where the adapter sits among the modules.
