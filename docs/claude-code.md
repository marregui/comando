# Claude Code in comando

![comando and Claude Code: you type in comando's window; comando runs one agent process per session, claude -p or codex app-server, and talks to it over its standard input and output; the agent runs the loop with the model; its tool calls come back to comando's MCP server, which turns them into intents for the window](images/cc-overview.svg)

## In one paragraph

comando does not imitate an agent. It runs one. A Claude session is a real `claude -p` process with your own Claude
Code setup loaded: your login, your rules, your hooks and your skills. A session on a Codex model is a real
`codex app-server` process ([§1.8](#18-codex-sessions)). comando is where the session's work lands, and where a Claude
session asks you about what your permission rules leave open. In bypass mode it asks about much less. The first table
says what a session may do without asking. The rest is the reference: one process per session and a tab per sub-agent
([§1](#1-the-claude-bridge)), the checkpoint that saves what a session learned ([§2](#2-the-checkpoint)), the tools
through which agents drive comando and each other, the audit log and the metrics ([§3](#3-mcp-tools)), and the
approval cards ([§4](#4-approvals-and-safety)).

**What a session may do without asking**

| The session wants to | What happens |
|---|---|
| do something your Claude Code permission rules settle | It runs, or is refused, as the rule says. comando is not asked ([§4.1](#41-approval-cards)). |
| do something your rules leave open | A card asks you, and the session waits ([§4.1](#41-approval-cards)). |
| run a command or edit a file, in a Claude session in bypass mode | It runs, unless a rule forbids it. Claude Code may still ask about a command it cannot check, or one your rules say to ask about. comando then allows it for you, unless it holds `rm` or `rmdir`: that one gets a card. An `rm` that Claude Code does not ask about runs without one ([§4.1](#41-approval-cards)). |
| run a command or edit a file, in a Codex session | It runs, anywhere your user may write, with the network on ([§1.8](#18-codex-sessions)). |
| ask you a question, or show you a plan | It waits for your answer. |

Some of comando's own tools have a gate of their own. A Claude session's call passes your permission rules first; then:

| The tool would | What happens |
|---|---|
| read a database | It runs ([§4.2](#42-sql-from-claude)). |
| change a database | A card asks you. On a production connection it is refused ([§4.2](#42-sql-from-claude)). |
| type into a terminal | A card asks you, unless you granted the session `terminal` ([§4.1](#41-approval-cards)). |
| clear a connection's production mark, or lower its TLS mode | A card asks, and only you can answer it ([§4.2](#42-sql-from-claude)). |
| remove a session, a panel or a connection, clear a session's transcript, or end a terminal's shell | It is refused, unless you granted the session `destructive` or it made the session it removes or clears ([§3.2](#32-the-tools)). |
| do anything else, such as stop a session, edit its settings or run Gradle | It runs, with a few exceptions: for example, only you or a session's creator can start it again once it was stopped, and a session cannot answer its own card ([§3.2](#32-the-tools)). The status bar names the session behind each change, and the audit log keeps every call ([§3.3](#33-the-audit-log)). |

> **Learn: an LLM agent.** A language model does one thing: it reads text and writes the text that comes next. An
> agent is a loop around that. A program shows the model a task and a list of tools. The model answers with words, or
> with a request such as "run this command". The program runs it, adds the result to the text, and asks again. The
> loop ends when the model answers with no request. In comando, Claude Code or Codex is that program, and comando
> shows each step of the loop as it happens.

## 1. The Claude bridge

This section describes Claude sessions. [§1.8](#18-codex-sessions) says what differs for Codex.

comando starts one child process per session. It writes your prompts to the process's standard input and reads
events from its standard output, one JSON object per line. That format is called stream-JSON. Each event becomes a
block in the transcript, an intent, or both. An intent is a message that asks comando to change what it holds or shows
([Architecture §4](architecture.md#4-state-intents-effects)).

![A session's life: closed, opening, open (idle or with a turn running), closing, and failed when the process cannot start or ends by itself with an exit code that is not 0; below, the stop sequence: interrupt and close stdin, SIGTERM after 3 seconds, SIGKILL 2 seconds later](images/cc-session.svg)

| State | Means | Leaves it when |
|---|---|---|
| `CLOSED` | no process; the transcript shows from disk | you start it or send a prompt |
| `OPENING` | `claude -p` is starting | the process has started, or cannot |
| `OPEN` | the process runs, idle or in a turn | you stop it, or the process ends |
| `CLOSING` | the stop sequence is under way | the process exits |
| `FAILED` | the process could not start, or ended by itself with an exit code that is not 0; the error is kept | you start it again |

### 1.1 The process

```
claude -p --input-format stream-json --output-format stream-json --verbose \
  --include-partial-messages --forward-subagent-text --include-hook-events \
  ( --session-id <new uuid> | --resume <id> | --resume <id> --fork-session ) \
  --name <session name> \
  --mcp-config <run>/<session>-<uuid>.mcp.json --permission-prompt-tool mcp__comando__approve \
  --append-system-prompt <comando's UI instructions> \
  [--model m] [--effort e] [--max-budget-usd n] [--permission-mode plan]
```

| Part | What it means |
|---|---|
| Start mode | A new session gets a fresh id. A session with a conversation resumes it. An imported conversation is forked on its first start, and a cloned session forks its source, so two processes never write one conversation ([record 4](adr/0004-a-session-open-in-another-terminal.md)). |
| Your setup | No `--bare`: the session loads CLAUDE.md, hooks, plugins, skills and your MCP servers as a terminal session does. The login is Claude Code's own; comando stores no key. |
| Permissions | No `--add-dir`, and no `--permission-mode` except for a session in plan mode ([§1.7](#17-models-and-effort)). A session runs under the root's `settings.json`. Its working folder's `.claude/settings.json` and `settings.local.json` apply on top and may change the mode and widen the rules ([record 7](adr/0007-default-permission-mode.md)). An agent may give a session any working folder, so the kit's rules do not bound a session it creates. The session dialog names the project's files and the mode they set. |
| MCP configuration | One file per running process under `run/` in the data root, readable by its owner only from creation. It names comando's server, a bearer token for this process, and a timeout of 24 hours and 5 minutes, so an approval card can wait its 24 hours ([record 150](adr/0150-a-card-only-when-a-session-cannot-go-on.md)). comando deletes the file and revokes the token when the process exits. Files a killed comando left are deleted at the next start. |
| After a crash | A session's process can outlive a comando that crashed. The session's next start ends it first, then resumes the conversation, and a note in the transcript names it. The command it was running is cut off; the files it changed stay ([record 204](adr/0204-a-start-ends-what-a-crash-left.md)). If that process has not ended after about 5 s, the session does not start. Every later start tries again, and is refused until the process is gone. |
| Instructions | `--append-system-prompt` carries `UiInstructions`: comando's tools and when to use them. A view when a table, plot or diff shows a result better than text; explanations stay in text. |
| Working folder | The session's. comando reads its git branch from `.git/HEAD` after each turn. A folder inside Claude Code's own folder shows no branch ([§1.5](#15-what-a-session-works-on)). |

Every `claude` that comando starts runs on the root: the folder that holds your Claude Code setup, or your kit.
comando points the process at it with environment variables. [The kit](kit.md) lists them and says what reads
each.

A Claude session costs one operating-system thread, `claude-out-<session>`, which reads the process's standard output.
Everything else runs on virtual threads. Every change to a session runs in order on the session's own strand, a queue
that runs one task at a time. So the transcript has one writer and the process one owner. The classes are in
[claude](modules/claude.md); the thread kinds are in [Architecture](architecture.md).

Beside the sessions, comando runs Claude Code in three ways and Codex in one, each with a time limit:

| Run | When | Limit |
|---|---|---|
| `claude --version` | once at start | 5 s, and 1 s more for its output |
| `claude --safe-mode -p /usage` | at start and every 12 minutes, for the plan's usage; no prompt, no saved session | 30 s |
| `claude --safe-mode -p --model haiku --effort low` | the summary on a tab's card, one at a time | 30 s |
| `codex app-server` | after each usage read, when Codex is installed, for the Codex plan's usage | 10 s |

The Claude Code versions comando is tested with, and where it looks for `claude`, are in
[Development, Prerequisites](development.md#1-prerequisites). Another version gets a warning at start, not a
refusal. comando reads what a session can do from the capabilities in its `system/init` event.

### 1.2 Mapping the stream

> **Learn: a stream of events.** A program can answer once, at the end, or in many small pieces while it works. The
> second way is a stream. Each piece is an event: "the model started", "here are three more words", "the tool
> returned". A reader that handles events one by one can show progress at once and never waits for the whole answer.
> comando reads one JSON event per line and updates the transcript block that the event belongs to.

| Event | Becomes |
|---|---|
| `system/init` | the conversation id (the next start resumes it), the model, the CLI version, the permission mode and the capabilities; a note when the model changed |
| `system/status`, `task_started`, `task_notification` | what the session is doing: calling the model, compacting, a task's description |
| `system/background_tasks_changed` | the whole set of open background tasks ([record 43](adr/0043-a-session-waiting-on-background-work-shows-it.md)) |
| `stream_event` `message_start` with no parent tool call | the turn runs, also a turn Claude Code starts by itself after background work |
| `stream_event` block start and deltas | a text, thinking or tool-call block that grows in place |
| `assistant` | the final form of each block; for the main thread, the model and effort the message ran at ([§1.7](#17-models-and-effort)) |
| `user` with `tool_result` | the result on its tool card; the card turns done or failed |
| `user` with text | a note: the compaction summary, a local command's output or the interrupt marker |
| `system/compact_boundary`, `hook_response`, `api_retry`, `permission_denied` | a note of that kind |
| `system/informational` | an info note with its text, at most 2 000 characters; "Warning: " in front at level `warning` |
| `result` | the turn's end: its duration, the error text when it failed, the time of day. Also the queued turn count, the context size and the context window |
| `rate_limit_event` | a note when its status is not `allowed` |
| `conversation_reset` | a note "Conversation cleared"; the context size is 0 until a model call reports the new one |

The context size is the input of the turn's last main-thread model call, and the compacted size after
`compact_boundary` ([record 120](adr/0120-the-context-follows-each-model-call.md)). comando shows no cost. A tool
result is kept to 64 kB of text and shown to 400 lines.

### 1.3 Turns, interrupt, stop

| Action | What happens |
|---|---|
| A prompt mid-turn | Claude Code folds it into the running turn or queues it. `result.queued_turn_count` says what is still queued, and the session is busy while that count is above zero. |
| A turn ends | With nothing queued, comando posts "Turn finished" or "Turn failed: <message>" as a desktop notification while the window is not active. A turn that handed work to the background notifies when the turn after that work ends. |
| Interrupt | comando writes a `control_request` with subtype `interrupt`. The turn ends marked "interrupted", in ivory, not red. The session stays open and no failure is notified. |
| Stop | Interrupt, close stdin, SIGTERM after 3 s to what is left of the process tree, SIGKILL 2 s later. What the session starts while it ends is stopped too, except what a process starts in about the last 20 ms before it exits. |
| Remove a running session | The same steps as Stop. |
| A prompt while the session stops | Refused with a notice; the text stays in the editor. |
| Start again on the same conversation | The start waits up to 11 s for the old process, and fails if it has not ended. What the old process started and no signal ends, another user's process for one, is not waited for once the stop steps have run; the log names its pid. |
| Quit comando | Every session gets SIGTERM at once and SIGKILL 2 s later. One already stopping keeps the rest of its 5 s. |
| The process ends mid-tool | The tool card reads "no result: the session ended before the tool returned". |
| A prompt after the input closed | An error note, and the turn ends "session input closed". |
| A process that cannot start | Reported once, naming `COMANDO_CLAUDE` or the run folder when one of them is the cause. |

Slash commands (`/compact`, `/clear`, `/model x`, `/effort x`) go out as prompts. `/clear` ends its turn with no
model call and reports a new conversation in a new `system/init`. comando then sets the context to 0, notes the
clear, and resumes the new conversation from then on. The note says you can import the previous one again.

### 1.4 Stored conversations

Claude Code keeps every conversation as a file of JSON lines under `<root>/projects/`. comando reads those files; it
never writes them.

| What | How |
|---|---|
| Import | The session catalogue reads `<root>/projects/*/*.jsonl` and lists the newest 500. It reads a file's first 64 kB for the folder and branch, and its last 256 kB for the title, the last prompt and the latest branch. An imported session's next start is a fork. Its dialog can set "Conversation" to resume, which is safe only when no terminal holds the conversation; comando does not check. |
| History | A session with a conversation id shows its stored transcript without starting a process. After a restart every session comes back closed with its transcript. Nothing is sent until you send something, and the first prompt resumes the conversation. The whole file is read, whatever its size; each tool result is still kept to 64 kB. |
| Turn ends in history | A stored conversation records no turn results. A turn ends where a message stopped with `stop_reason` `end_turn`; a turn cut off mid-way gets no end ([record 137](adr/0137-a-turn-reads-as-its-report.md)). |
| Search | `TranscriptSearch` scans the top-level conversation files, newest first, with no index and no sub-agent files. It maps each file and looks for the word in the raw bytes, ASCII letters in either case. Only a line that holds the word is parsed. |

A search hit must lie in a prompt, yours or one another session sent, or in an assistant's text block: not in a key,
metadata, thinking or a tool. A message gives one hit, with at most 200 characters around it. A word that is not
ASCII is looked for as UTF-8, so text stored as an escape sequence is not found. The hits go to the Search view
([Workbench](workbench.md), [record 139](adr/0139-one-window-finds-in-files-and-conversations.md)).

### 1.5 What a session works on

A session's working folder says where it runs, not what it changes. A session started in a kit's folder may write
to a repository elsewhere. So `SessionSubjects` reads the subject from the session's own writes
([record 138](adr/0138-a-session-shows-what-it-writes-to.md)).

| Question | Answer |
|---|---|
| What counts | A `Write`, `Edit`, `MultiEdit` or `NotebookEdit` call that succeeded, by its `file_path` or `notebook_path`. `Bash` is not parsed. |
| What is dropped | A path under the working folder or under Claude Code's folder. |
| The repository | The nearest folder up the path that holds `.git`. The latest write's repository is the subject; the others follow, the latest first. |
| The ticket | The first run of two or more letters, a dash and digits in the branch, in upper case. |
| When it is read | At a turn's end and after a history load, over the blocks added since the last pass. |
| Its life | A cleared view and `/clear` keep the repositories; a fresh start forgets them. |

The session bar shows the branch and repository, and the session's card shows the ticket ([Workbench](workbench.md)).

### 1.6 Subagents

![A sub-agent shown twice: its stream events carry parent_tool_use_id and nest in the Agent card of the Session tab; Claude Code also writes the sub-agent's conversation to a file under the session's subagents folder, and comando tails that file every 2 seconds into a tab of its own, at most 4 tabs at once](images/cc-subagent.svg)

> **Learn: sub-agents.** A hard task splits into smaller ones. An agent can hand a part to a helper: a second agent
> loop with a fresh, empty context and one clear job. The helper reads twenty files and returns three sentences. The
> main agent keeps its context small and can run several helpers at once. The price is that the helper knows only
> what its brief says. comando shows a helper's work live, so you can see what it does.

A session calls Claude Code's Agent tool to start a sub-agent. comando shows it in two places.

| Place | Source | What you see |
|---|---|---|
| The Agent card in the Session tab | stream events with `parent_tool_use_id` set to the Agent call | the sub-agent's blocks, nested in the card that started them |
| A tab of its own in the lower panel | the sub-agent's file on disk, read as it grows | its whole conversation as a transcript ([record 109](adr/0109-a-sub-agent-is-a-session-tab.md)) |

A background sub-agent returns from its Agent call at once. Its messages keep arriving with the same parent, so its
blocks nest as a foreground one's do. The card reads as running in the background while the task is listed, and a
`task_notification` ends it ([record 64](adr/0064-sub-agents-are-shown-live.md)).

Claude Code does not document the sub-agent files. comando reads what it observes:

| File | Holds |
|---|---|
| `<session-id>.jsonl` | the session's conversation |
| `<session-id>/subagents/agent-<id>.jsonl` | one sub-agent's whole conversation |
| `<session-id>/subagents/agent-<id>.meta.json` | its type, its description, the Agent call's id, and `finished: true` once it ended |

`ClaudeAdapter.showSubagent` finds the meta file whose `toolUseId` matches the card. While the session runs, it
adds the whole lines the file gained, every 2 s. A file over 256 MB is read from where its last 256 MB start, and
the tab says so.

| The tail stops when | Note |
|---|---|
| the stream says the sub-agent ended | the Agent call's result, or a background task's `task_notification` |
| the meta file says `finished` | |
| the session stops | |
| the file has not grown for 10 minutes | a backstop: a sub-agent writes nothing while a tool runs or the model answers |
| a fifth tab starts to follow | at most 4 tabs follow at once; the oldest stops first |

The tab's last line says whether it still updates and, if not, why. A file that is missing or moved gives the
notice "transcript not found for this sub-agent".

### 1.7 Models and effort

A session has a model and an effort. The model says which agent answers, Claude Code or Codex, and on which model.
The effort is how long it may think before it answers.

| Setting | Values comando offers | At start | While the session is open |
|---|---|---|---|
| model | Claude Code: `fable`, `opus`, `sonnet`, `haiku`. Codex: `sol`, `astra`, `luna` | `--model`; for Codex, a field of the thread | comando sends `/model <x>` as a prompt |
| effort | `low`, `medium`, `high`, `xhigh`, `max` | `--effort`; for Codex, a field of each turn | comando sends `/effort <x>` as a prompt |

Leave a setting of a Claude session empty and comando passes no flag, so Claude Code's own settings decide. Two more
settings of a Claude session can be made only in `sessions.json` in the data root: `budgetUsd` passes
`--max-budget-usd`, where 0 means no cap, and `planMode` passes `--permission-mode plan`.

The Model menus and the palette offer the models of the agent the session runs, and an agent changes a session's model
and effort with `session_model` and `session_effort` ([§3.2](#32-the-tools)). A session with a conversation stays with
its agent ([§1.8](#18-codex-sessions)).

A turn can run at another model or effort than the session asked for: a skill may raise the effort, and Claude Code
may replace a model. So comando reads what each message ran at. `RunSettings` takes the model and effort from the
message's line in the conversation file, and the transcript marks the turn's first message with them. The base
effort comes from the root's `settings.json`: `modelSettings.<model>.effortLevel`, else `effortLevel`.

### 1.8 Codex sessions

> **Before you start one.** A Codex session asks for no approval of its own shell commands and file edits. It may
> write anywhere your user may, and it reaches the network. The cards of comando's own tools still ask you: SQL that
> writes, typing into a terminal, a change that weakens a connection.

A session's model chooses its agent. `sol`, `astra`, `luna` or any `gpt-…` id runs OpenAI's Codex; every other model,
and an empty one, runs Claude Code. Pick the model in the session dialog, or type a `gpt-…` id there. An agent passes
`sol`, `astra` or `luna` to `session_new`, which refuses a `gpt-…` id.

You need the Codex CLI ([Prerequisites](development.md#1-prerequisites)). comando starts one `codex app-server` process
per session and speaks JSON-RPC with it over its standard input and output. The startup log records the executable and
the version the process reports. The panel, the transcript, the session bar and the checkpoint work as they do for a
Claude session.

| Start | What happens |
|---|---|
| A new session | A new thread, which is Codex's word for a conversation, named after the session. |
| A session with a thread | The thread resumes. While the session is stopped, the panel shows its stored turns. |
| A copy of a session | The thread is forked, so the original stays as it is. |
| The effort | `medium` when the session sets none; `max` runs as `xhigh`. |

comando refuses to start the session, and says why, when:

- its folder does not exist;
- a Codex `config.toml` cannot be read: yours, or one in a `.codex/` folder from the working folder up;
- a Codex `.rules` file holds anything but plain `prefix_rule` entries that decide `prompt` or `forbidden`, since an
  allow rule would run a command outside the sandbox. comando reads `.codex/rules` in every folder from the working
  folder up, so for a project under your home folder your own `~/.codex/rules` counts even with another `CODEX_HOME`.
  Remove the allow rules there.

| What differs | In a Codex session |
|---|---|
| Permissions | No permission cards. A request Codex still makes is declined, with a note. |
| Your setup | Your own MCP servers, plugins and apps are off; comando's MCP server is on. With a kit, its skills, its guard hooks on shell commands and file edits, its session hooks and its read-only IntelliJ server load ([The kit](kit.md)). |
| A question to you | A card from the `ask_user` tool ([§4.1](#41-approval-cards)). |
| A prompt during a turn | It waits in comando until the turn ends, 16 at most. One more is not sent, and a note says so. |
| `/model x`, `/effort x` | The next turn uses it, until the session stops. A Claude model is refused with a note. |
| `/compact`, `/clear` | Between turns only. `/clear` starts a new thread; the old one stays stored. |
| `/reflect` | Runs the kit's reflect skill; refused when there is none. |
| Any other Claude Code command | Its turn ends in error: "… is a Claude Code command; Codex sessions do not have it". |
| The checkpoint | The same threshold. A running turn that reaches it is told once to finish its step. |
| Sub-agents | The same card and tab, read from Codex's threads; the limits in [§1.6](#16-subagents) do not apply. |
| Stop, Remove | comando closes the process's input and waits up to 2 s, then SIGTERM to what is left of its process tree, SIGKILL 2 s later. |
| Quit comando | The same steps, with 1 s for each wait. |
| Start again on the same conversation | As for Claude Code ([§1.3](#13-turns-interrupt-stop)), with a wait of up to 12 s. |

**When Codex stops a turn.** Codex can stop a turn under its own usage policy, with the error `cyberPolicy`. The
transcript keeps the turn's earlier output and adds the warning with the failure details Codex gave. **Copy
diagnostics** copies the warning, the error code, the UTC time and, where known, the model, the version and the
identifiers. It leaves out the prompts, tool calls and responses around it.

**Not supported:** a budget, plan mode, importing a stored Codex conversation and searching stored Codex
conversations. The import list and the search read Claude Code's files only.

**A conversation stays with its agent.** A conversation belongs to Claude Code or to Codex, and the other cannot resume
it. So comando refuses a model of the other agent, and says why, while the session runs or keeps its conversation, and
for a copy of it. To move a session, stop it, open its settings, and pick a new conversation together with the model.
The old conversation stays stored. A session whose start failed before its agent reported the conversation takes either
agent's model, so one saved with the wrong model can be put back.

[Record 197](adr/0197-codex-sessions-over-app-server.md) says why it is built this way.

## 2. The checkpoint

![The checkpoint: a session's context grows turn by turn; when a turn ends at or above the threshold, 40 percent of the context window by default, comando sends the checkpoint prompt with --auto, then /compact, then one prompt to continue; the session is locked during the first two](images/cc-checkpoint.svg)

> **Learn: the context window.** A model has no memory between calls. Everything it knows about your task is the
> text sent with the call: the context. The context window is the most text one call can hold, counted in tokens,
> which are pieces of words. Your prompts, the files the session opens and every tool result fill it, and a full
> context costs more, answers slower and loses detail. Compaction replaces the conversation so far with a short
> summary. A summary forgets, so first the session writes down what must survive: that pair is the checkpoint.

You start each half by hand, one at a time, from the session bar, the session's menu or the palette
([record 156](adr/0156-one-icon-set-and-a-split-checkpoint.md)):

| Action | Sends |
|---|---|
| Reflect | the session's checkpoint prompt, `/reflect` by default; `/compact` follows by itself when that turn ends at or above the threshold |
| Compact the conversation | `/compact` |
| Clear the conversation | `/clear` |

The checkpoint prompt belongs to the session: the field **Checkpoint prompt** in its dialog, `/reflect` by
default. A session may set another command. An empty one hides **Reflect** and turns the automatic checkpoint off.

The automatic checkpoint and the `session_checkpoint` tool send the pair. comando sends the checkpoint prompt.
Once that turn has finished, with nothing queued and no background work still out, comando sends `/compact`. The
same conversation goes on, and the panel's text stays ([record 129](adr/0129-a-checkpoint-reflects-then-compacts.md)).
A checkpoint prompt you type goes out as you typed it, and one from another session is a prompt like any other.
Neither compacts anything, unless its turn ends at or above the threshold; the rules below say what happens then.

**The automatic checkpoint.** The threshold is a share of the session's own context window:
`sessions.checkpointThresholdPercent` in comando's `settings.json`, 40 by default, from 10 to 100. The palette's
"Checkpoint threshold…" changes it. The threshold has no off; only an empty **Checkpoint prompt** keeps a session
from its automatic checkpoint.

| Step | What comando does |
|---|---|
| The context comes within 2 points of the threshold | **Reflect** blinks until the checkpoint prompt is sent. |
| A turn ends at or above the threshold | The session falls due; the session bar's context and checkpoint turn purple. |
| 1 | It sends the checkpoint prompt with `--auto`. |
| 2 | Once that turn has ended, it sends `/compact`. |
| 3 | Once the compaction has ended normally, it sends one prompt: "Continue the work the checkpoint paused, from the summary above: its next step first." |

The third step is an ordinary turn: the session is not locked, and the turn notifies at its end. Only the automatic
checkpoint continues by itself; after Reflect the session waits for your next prompt.

| Rule | Detail |
|---|---|
| Once per crossing | Any checkpoint prompt sent disarms the session. A model call that reads below the threshold, a fresh start or `/clear` arms it again. |
| Only a measured size arms it | The count Claude Code reports after a compaction is shown but never arms it. |
| A reflect already running | A checkpoint prompt you send, typed or by Reflect, owns the crossing its own work makes: its model calls arm nothing, and when its turn ends at or above the threshold comando sends `/compact` alone, with no `--auto` reflect and no continue prompt. Ending below, it compacts nothing. |
| No loop | After the continue prompt, a turn that ends above the threshold starts no checkpoint. A prompt from you or another session, or a model call below the threshold, allows the next one. |
| It waits | While a prompt is queued or background work is out. |
| It does not run | After a failed or interrupted turn, for a session without a checkpoint prompt, or while the context window is not known. |

**When nothing is compacted.** In these cases comando sends no `/compact` and no continue prompt:

| What happens before the checkpoint's turn ends well | What you see |
|---|---|
| A prompt arrives | for the automatic checkpoint and `session_checkpoint`, a warning |
| The automatic checkpoint or `session_checkpoint` gets a blank answer | a warning |
| The turn fails or is interrupted | that the turn failed or was interrupted |
| The process ends | the session is closed; if the process failed, its exit code and error |

A prompt sent or queued during the compaction takes the place of the continue prompt. A session that holds a carried
summary puts it in front of its next prompt that is not a slash command; until then a checkpoint runs its command
alone ([record 86](adr/0086-a-checkpoint-clears-and-carries-its-summary.md)).

**The lock.** While a checkpoint runs, by any route, the session is locked until its turn has ended and, when
`/compact` follows, until the compaction has ended ([record
130](adr/0130-a-session-locks-while-its-checkpoint-runs.md)).

| While locked | Behaviour |
|---|---|
| The session's panels | read only and grey, under one veil with its Session tab; Run and Clear are off |
| The session's menu | keeps Open, Stop, Interrupt, Copy details and Clone |
| Stop (⌘.) | interrupts the checkpoint: the lock lifts and nothing is compacted |
| A prompt from another session or an agent | queues, and runs once the checkpoint's turn has ended |
| Compact, from the palette or an agent's `session_command` | held: a notice says the session compacts once its checkpoint ends, and `/compact` follows that turn; a checkpoint that fails or is interrupted drops it |
| Anything else that acts on the session | refused without a notice: a prompt from its panel, Fresh, Checkpoint, its settings, Remove. A checkpoint another session asks for is refused with a notice |
| A waiting approval card | lifts the veil from the Session tab, so the card looks as answerable as it is |

A failed turn, a process that ends, or a blank answer that compacts nothing lifts the lock too. The lock is live
state and is never stored. Other sessions are not touched.

**It asks nothing.** An automatic checkpoint never waits for you
([record 131](adr/0131-an-automatic-checkpoint-asks-nothing.md)). Its command carries `--auto`. A command that knows
the argument writes each decision it would have asked as a `**Needs you:**` line in its task's entry of the
scratchpad's `INDEX.md`, which gathers them under **Needs you**. Reflect and a typed command carry no argument and
ask as usual.

## 3. MCP tools

![The MCP server: a request from a session's process passes the checks at the door, among them capacity, token, origin and method, each with its refusal; then the tool runs: asking you, showing views, databases and results, sessions, terminals, pages, Slack, or the window's actions; every tool sends intents to the reducer as the window does, and every call adds a line to the audit log](images/cc-mcp.svg)

> **Learn: tool use and MCP.** A model cannot click, query or save. It can only write text. So a program offers it
> tools: each has a name, a description and a list of arguments. The model writes a call, the program runs it and
> returns the result as text. The Model Context Protocol (MCP) is a standard way to offer tools, so any agent can
> use any server. comando is an MCP server: its tools let an agent show you a table, run SQL or open a session.

### 3.1 The server

comando's MCP server speaks streamable HTTP and answers on this machine only; the checks every request passes, and
their limits, are in [mcp §3](modules/mcp.md#3-how-a-request-runs).

> **Learn: loopback and a bearer token.** `127.0.0.1` is the loopback address: it reaches only programs on the same
> machine. That keeps the network out, but not other local programs or a web page in your browser. So each session
> gets a long random secret, a bearer token, and sends it with every request. Whoever bears the token is the
> session; nobody else can guess 256 random bits. comando keeps tokens in memory and in files only you can read.

### 3.2 The tools

| Tool | Arguments | Does |
|---|---|---|
| `approve` | `tool_name`, `input`, `tool_use_id` | Claude Code's permission prompt: a card, and a wait for the answer ([§4](#4-approvals-and-safety)) |
| `ui_show_table` | `title`, `columns`, `rows`, `placement` | a table view |
| `ui_plot` | `title`, `x_label`, `y_label`, `time_x`, `series`, or `x` and `y` for one series, `placement` | a plot; with `time_x`, x is epoch milliseconds |
| `ui_show_view` | `type`, `title`, `data`, `placement` | a `markdown`, `diff`, `text`, `tree`, `table` or `plot` view; `deliverables` shows the Files written view ([record 143](adr/0143-a-session-lists-the-files-it-wrote.md)) |
| `ui_set_editor` | `text`, `panel`, `force` | replaces a panel's text, as one step your ⌘Z undoes |
| `ui_insert` | `text`, `panel`, `mode`, `force` | adds text as its own block, at the end (`append`) or after the block that ran last (`insert`); your caret and selection stay put |
| `ui_open_file` | `path`, `line` | shows a file in the side pane: Markdown rendered when no `line` is given, other text read-only at the line; at most 4 MB. HTML and video: below the table |
| `ui_notify` | `text`, `level` | a status-bar message, and a desktop notification while the window is not active |
| `ui_get_state` | none | what the window holds: open and closed panels with bindings and last run, the lower tab in front, connections, sessions with model, effort and creator, open views, pending cards, the folder tabs' folders, and this machine's [cdb](databases.md#5-the-machines-cdb) server (cdb is comando's own time-series database) |
| `ui_set_layout` | `panel`, `lower_tab`, `sidebar`, `side_pane`, `lower_share`, `transcript_above` | arranges the window for this session's panel; panes and shares change once you have not typed for 2 s; "Restore layout" in the palette undoes it |
| `ui_close_view` | `id` | closes a view this session placed; yours and pinned views are refused |
| `db_run_sql` | `sql`, `connection`, `max_rows`, `show`, `title` | runs SQL under the policy ([§4.2](#42-sql-from-claude)); returns the first result as tab-separated text in PostgreSQL COPY text form (`\N` is SQL NULL); `show` also opens it as a table |
| `db_describe` | `table`, `connection` | a table's columns and types, in the same text form |
| `result_list` | none | the SQL results the panels hold: id, panel, connection, SQL, status, rows, columns with types ([record 145](adr/0145-agents-read-held-results-a-page-at-a-time.md)) |
| `result_read` | `result`, `offset`, `limit`, `columns` | a page of a held result, without running the query again; 200 rows by default, at most 10 000 and 64 kB |
| `result_stats` | `result`, `columns` | per column: type, NULLs, smallest and largest value, distinct values; a scan over 20 s answers with the rows it reached; at most two scans run at once |
| `session_send` | `session`, `text` | prompts another session through its open panel, headed `[from session <sender>]`, without a card ([record 44](adr/0044-sessions-prompt-each-other-without-asking.md)). A session that is not running starts for it; one that was stopped starts only for a session that created it. Returns a cursor for `session_read` |
| `session_read` | `session`, `after`, `wait_seconds` | another session's transcript as numbered blocks after a cursor, or the last 40; can wait up to 600 s until its turns are over |
| `slack_read_thread` | `provider`, `channel_id`, `message_ts` | reads one Slack thread through a named Claude session with the Slack connector |

`ui_open_file` opens an HTML page with no `line`, at most 2 MB, rendered in a panel. It plays an MP4 of any size in
the lower panel ([record 196](adr/0196-mp4-videos-play-in-the-side-pane-through-javafx-media.md)). A view follows its
file: changed on disk, it is read again. The scratchpad's task index is regenerated first
([The brain §4](brain.md#4-the-scratchpad)); when that fails, the file opens as it is and the result says why.

To read Slack from a Claude Code or Codex session, name another running Claude session with an open panel and the
Slack connector already connected. Supply the Slack channel ID and the thread parent's timestamp as text with six
fractional digits. The provider receives a visible prompt and runs under its own permissions. The tool waits up to
45 seconds for the provider turn and returns the observed connector result, including any pagination metadata. If
the caller times out, the provider may still finish its queued read. Each call requests one page.

**Every action you have, an agent has** ([record 121](adr/0121-an-agent-has-every-action-the-user-has.md)). `core`
keeps one registry of actions, `Actions`. Each entry is a tool, most of them named `<area>_<verb>`. The tools in the
table below get their schema from the registry; those in the table above, and `ask_user`, have theirs in `tools.json`.
A tool sends the same intents the window sends for the same gesture. `ActionParityTest` fails when the window sends an
intent that has no action.

| Area | Tools |
|---|---|
| sessions | `session_new`, `session_edit`, `session_open`, `session_start`, `session_stop`, `session_interrupt`, `session_fresh`, `session_checkpoint`, `session_command`, `session_model`, `session_effort`, `session_eta`, `session_order`, `session_import`, `session_subagent`, `session_clear`\*, `session_remove`\* |
| panels | `panel_add`, `panel_close`, `panel_reopen`, `panel_rename`, `panel_move`, `panel_place`, `panel_pin`, `panel_focus`, `panel_bind_session`, `panel_bind_connection`, `panel_run`, `panel_cancel`, `panel_refresh`, `panel_remove`\* |
| approvals | `ask_user`: raise a question card and wait for its answer. `approval_answer`: answer an existing card |
| connections | `connection_save`, `connection_test`, `connection_open`, `connection_close`, `connection_schema`, `connection_remove`\* |
| views and the window | `view_pin`, `view_place`, `view_close`, `notice_dismiss` |
| servers | `server_start`, `server_stop` for the local `cdb` server |
| commands and folders | `gradle_run`, `command_cancel`, `folders_browse` |
| terminals | `terminal_list`, `terminal_start`, `terminal_send`, `terminal_read`, `terminal_interrupt`, `terminal_stop`\* ([record 148](adr/0148-agents-drive-a-panel-terminal.md)) |
| pages | `page_list`, `page_snapshot`, `page_read` ([record 190](adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md)) |

Tools marked \* are destructive. Notes on single tools:

- `session_new` takes a name, a working folder, a model, an effort, a checkpoint prompt and an optional first
  `prompt`, which starts the session. It takes no permission mode ([§1.1](#11-the-process)).
- `session_eta` reports the step under way and the task's goal in minutes from now, the timebox you gave, and a
  percentage from 0 to 100. The [session bar](workbench.md#17-the-session-bar-and-the-status-bar) shows the timing.
- `terminal_send` types at most 4 096 characters, with no control character but tab and newline. It raises a card
  ([§4.1](#41-approval-cards)).
- `terminal_read` returns numbered lines of plain text: the last 200 unless asked for more, at most 2 000 lines and 64
  kB. With `wait_seconds`, at most 120, it waits until a line matches `until`, the output has been quiet for
  `quiet_ms` (100 to 10 000), the shell ends or the time is up. Without it, it answers at once. The `until` expression
  has 1 s to match, else the tool answers an error that asks for a simpler one.
- `page_snapshot` draws the page a panel shows into a PNG and answers its path, for the Read tool; `page_read` answers
  its file, its title, the user's selection and its visible text: 65,536 characters unless asked for more, at most 256
  kB.

Rules every action follows:

| Rule | Detail |
|---|---|
| The answer | An action first asks the reducer, the one function that changes comando's state ([Architecture §4](architecture.md#4-state-intents-effects)), whether it would refuse the intent, and answers a refusal as a tool error. Otherwise it answers `sent: <intent>`, and the intent applies in order after those already queued. For SQL the answer says more: see below. |
| The creator | A session made by `session_new` or `session_import` records its caller in `createdBy`. Removing a session hands its children to its own creator, so no chain breaks. |
| No self-approval | `approval_answer` refuses a card for any caller in the asker's creation family: the asker, its creators, and every session any of them made. Only you or an unrelated session answers it. A connection card and a terminal card take no agent's answer, only yours. |
| Destructive tools | A destructive tool runs only for a caller you granted it in the data root's `agents.json`: `{"grants": {"<caller>": ["destructive"]}}`. `session_clear` and `session_remove` also run for the session's creator. |
| What runs at once | Every other action, such as stopping a session or editing its settings: no card, a line in the audit log. Three things raise a card first: typing into a terminal, SQL that writes, and a change that weakens a connection ([§4.1](#41-approval-cards)). |
| Starting a stopped session | Only you or one of its creators start it again, whichever action would start it. Stopping and interrupting are open to every caller. |
| A notice | Every act except a read and a refusal names its caller in the status bar. |

**What became of SQL sent to a panel.** `panel_run` and `panel_refresh` answer before the SQL runs. It runs only if
the panel is still open, unchanged and on the connection judged, with no statement someone else started running there.
`panel_refresh` also needs the panel's last statement to be the one it repeats, and to have ended. The answer gives
the id of the panel's last run and a request id of its own. Compare them with the panel's `lastRun` in `ui_get_state`:

| `lastRun` shows | The SQL |
|---|---|
| the id the answer gave | has not run |
| a later id, and the answer's `request` | is this run |
| the answer's `request` in `earlier` | ran, and a later run replaced it; the entry has the status it ended in |
| the answer's `request` in neither place | has not run, unless `earlier` lists 16: it may have run and dropped off |

`earlier` holds the panel's last 16 replaced requests, oldest first. `lastRun.from` names who started the run; it
follows a renamed session, and has ` (removed)` after the name once that session is removed.

Rules the `ui_` and `db_` tools follow:

| Rule | Detail |
|---|---|
| Which panel | Without `panel`, an editor tool writes to the focused panel when it is bound to the calling session, else to the session's own panel. A panel bound to another session needs `force`. Every edit posts a notice. |
| Which connection | Without `connection`, a database tool uses the connection of that same panel. |
| Validation | Every view argument is checked before an intent is sent. An invalid one is a tool error that names the problem and changes nothing. |
| Limits | 100 000 table rows; 2 000 000 plot points; 200 SQL rows to Claude by default, up to 10 000 with `max_rows`; 64 kB of text to Claude. |
| Placement | A session's view replaces its own unpinned view with the same title that it first asked for in the same place. The view stays where you moved it, and you are not moved to it. A pinned view is never replaced. Titles are clipped to 80 characters. |

A prompt from another session is marked as a relay (`isSynthetic: true`), so Claude Code can tell it from one you
typed; its turn and hooks run as usual. A reloaded transcript shows the relay as a delivered prompt, and the search
finds it, also when it was sent during a turn.

### 3.3 The audit log

comando appends each call of its tools to `audit/audit-<UTC date>.jsonl` in the data root, one file per day, readable
by your user only. A line holds the time, session, event, tool, the arguments clipped to 2 000 characters and the
outcome; credentials in the arguments are written as `***`. The decision on a permission, yours or comando's own, has
a line of its own, and so has your answer to a question or a plan of Claude Code's, or to an SQL write card. For an
`ask_user`, connection or terminal card, the log has only the outcome of the call that raised it. What a session does
with Claude Code's or Codex's own tools is in its transcript, not in this log, unless it asked comando first. comando
never reads the log back.

### 3.4 Metrics

These rows make the work measurable: how long turns take, what they cost in context, how sub-agents
end, how long cards wait on you. What sessions spend and how their work ends goes to the machine's cdb, and to no file
([record 146](adr/0146-every-metric-goes-to-the-machine-questdb.md),
[record 180](adr/0180-cdb-is-the-machine-server.md)). Each row carries the data root as `instance`.

| Table | A row per |
|---|---|
| `comando_turn` | turn: model, base effort, duration, model calls, token usage, context and window, how it ended |
| `comando_turn_model` | model of a turn's `modelUsage`, as running totals per conversation |
| `comando_agent` | sub-agent's end: type, description, model, status, duration, tool calls, and its spend read from its own file |
| `comando_usage` | plan-usage read: provider, window, percent, reset |
| `comando_queue` | queue reading: depth and peak |
| `comando_wait` | closed approval card: who asked, the kind and tool, how it ended, how long it waited |

One thread writes the rows from a queue of at most 10 000 events, in batches of up to 1 000 rows; a batch waits at
most 200 ms to fill. A full queue drops events, so metrics never slow a session. When the server refuses a batch for
some of its rows, only those rows are lost. A batch that fails otherwise is lost whole, and the first of an outage is
a warning notice. Money fields are kept as they arrive and shown nowhere. comando reads back one row: a stored
conversation's last context size and its window, when the conversation loads. `-Dcomando.metrics=false` keeps no
metrics, as the tests do ([record 110](adr/0110-metrics-for-calibration.md)).

## 4. Approvals and safety

![Which tool calls reach you: when Claude Code's own permission rules settle a call, comando is not asked; otherwise Claude Code calls the approve tool; for a session in bypass comando allows Bash, Edit, Write, MultiEdit and NotebookEdit once by itself, unless the command holds rm or rmdir (git rm does not count); every other call becomes a card that you answer with Allow once, For session, Always or Deny; an unanswered card is denied after 24 hours](images/cc-card.svg)

> **Learn: least privilege.** A program should be able to do what its job needs and nothing more. Then a mistake, or
> a trick hidden in a web page the agent reads, can only do limited harm. An agent that edits files and runs
> commands is powerful, so each new kind of action needs a yes from a person first. comando's cards are that yes. A
> rule you save turns one yes into a standing one. The rule covers the command's first words, so read it before you
> press Always.

### 4.1 Approval cards

`--permission-prompt-tool mcp__comando__approve` makes Claude Code ask comando before each tool call that its own
permission rules do not settle. The call waits while its card shows in the Approvals tab, and your answer returns as
the call's result. Other sessions work on meanwhile. The audit log keeps your answer ([§3.3](#33-the-audit-log)).

![An approval: claude -p calls the approve tool on comando's MCP server with the tool's name, input and id; the server puts a card in the Approvals tab and waits until you answer, at most 24 hours; your answer goes back to Claude Code as allow or deny, with any changed input and any permission rule to remember](images/approval.svg)

| Kind | Raised by | Answers |
|---|---|---|
| tool | Bash, Edit, Write, an MCP tool | Allow once (⏎ or A), For session (S), Always (L twice; Bash and WebFetch only), Deny (D or Esc) |
| question | Claude Code's `AskUserQuestion` or comando's `ask_user` | Answer (⏎ or A, once every question has one) or Skip (D or Esc). Each question has a plain text box. |
| plan | `ExitPlanMode` | Approve plan (⏎ or A), "Approve, auto-accept edits", Keep planning (D or Esc). After a yes, a session in bypass stays in bypass, and one with `planMode` set ([§1.7](#17-models-and-effort)) stays in plan mode |
| SQL write | `db_run_sql`, `panel_run` or `panel_refresh` with a statement that is not read-only | Run (⏎ or A), Deny (D or Esc); the card names the connection and the statement |
| connection | `connection_save` that clears `production` or lowers the TLS mode | Allow (⏎ or A), Deny (D or Esc), by you only: `approval_answer` refuses it for every agent |
| terminal | `terminal_send` | Allow (⏎ or A), Deny (D or Esc), by you only: `approval_answer` refuses it for every agent. A caller granted `"terminal"` in `agents.json` raises no card |

Codex uses `ask_user` in a regular session. The card displays up to four questions, each with up to five options.
Type your own answer, or choose an option and add feedback in the same box. If the question offers **Do later**,
select it and submit to send that choice back to the session. A cancelled call withdraws its card.

**A session in bypass** gets no card for Bash, Edit, Write, MultiEdit or NotebookEdit. When Claude Code asks about
one, comando allows the call once, saves no rule, writes `Allow[self: session in bypass]` to the audit log and names
the call in a notice. When Claude Code asks about one of these, you get the card: an MCP tool, a question, a plan, a
session that reports `plan` mode, comando's own cards, and a Bash command that holds `rm` or `rmdir` as a word, `git
rm` apart ([record 164](adr/0164-comando-allows-claude-codes-own-cards-in-bypass.md)).

**The rule an answer saves.** "For session" and "Always" return a rule to Claude Code, for the session or for the
project's `.claude/settings.local.json`. The card shows the rule before you answer. For most Bash commands the rule
is the command's first words, so it also allows the same command with other arguments. Press Always on
`git commit -m x` and the rule is `Bash(git commit:*)`: from then on `git commit --amend` runs without a card too. A
rule follows how Claude Code matches it (`PermissionRules`):

| Tool | Rule | Always |
|---|---|---|
| Bash | one rule per subcommand: a prefix for ordinary commands, the exact command for those that run other code | yes |
| WebFetch | `domain:<host>` | yes; for a URL with no host, the tool for the session only |
| Edit, Write, MultiEdit, NotebookEdit | `Edit(//abs/dir/**)`, the file's folder | no |
| Read, Glob, Grep | `Read(//abs/dir/**)`; without a `path`, the tool | no |
| MCP and other tools | the tool | no |

Subcommands are split at `&&`, `||`, `;`, `|`, `|&`, `&` and newlines, after the wrappers Claude Code strips
(`timeout`, `time`, `nice`, `nohup`, `stdbuf`, `command`, `builtin`, `noglob`). A prefix is one word (`Bash(ls:*)`),
two for commands with subcommands (`Bash(git commit:*)`), three for runners (`npm run test:*`) and
`python -m <module>`. The rule is the exact command for `sudo`, `env`, `xargs`, `eval`, shells, interpreters, `ssh`,
`rm`, `docker exec`, `find -exec` and their like, for nested commands and here-documents, and where the prefix would
hold a quote, `$`, `=` or an option.

**How the Approvals tab behaves.**

| Event | Behaviour |
|---|---|
| A new card | The Approvals tab comes forward at its top. The keyboard stays where it is, so your typing goes on. The tool call reads "waiting for your approval · ⌃2" in the Session tab. |
| The queue | One queue for all sessions, in groups: the focused panel's session first, then each other session, the group with the oldest card first. The title counts the cards: "Approvals (2)". |
| Always | It writes a project file, so press its key twice within 3 s. Esc cancels a pending Always before it denies. |
| Deny | It carries the note you type on the card. ⌘⏎ denies with the note. ↑ and ↓ move between cards. |
| The last card answered | The Session tab of the session that asked comes forward, with the keyboard. |
| No answer in 24 hours | The card is withdrawn and its call denied; the denial says you did not answer. |
| Claude Code cancels the call, the process exits, or the session is removed | The card is withdrawn and its call denied. At exit every waiting card is denied. |
| A turn ends with nothing queued and no background work | A SQL write card, a terminal card and an `ask_user` question card are withdrawn. While background work runs every card stays ([record 43](adr/0043-a-session-waiting-on-background-work-shows-it.md)). |

A card appears only when a session cannot go on without you
([record 150](adr/0150-a-card-only-when-a-session-cannot-go-on.md)). A decision that blocks nothing is a
`**Needs you:**` line in its task instead ([§2](#2-the-checkpoint)).

### 4.2 SQL from Claude

Databases are a bonus of comando, described in [Databases](databases.md). For an agent they are one more set of
tools, `db_run_sql`, `db_describe` and the `result_` tools ([§3.2](#32-the-tools)), and the same rule holds as for
every other tool: what can change something passes a gate first. This section is that gate.

`db_run_sql` runs on the connection's lane, the queue that runs that connection's statements one at a time, behind your
own runs ([Databases §2](databases.md#2-lanes)). It waits at most 90 s for an answer. Direct SQL requests a stop after
60 s of execution. Embedded cdb honours the request at the next cancellation check. A write
that has begun committing can finish and report its result. At the end of the tool's wait, a statement that has yet
to start is withdrawn. For an active statement the tool requests cancellation and reports an unknown outcome if the
database has yet to answer. Check whether a write took effect before retrying. Your ⌘. does not stop direct SQL.
While you have a transaction open, some statements are refused, and on QuestDB all.

SQL an agent runs in a panel, with `panel_run` or `panel_refresh`, passes the same gate before it reaches the panel:
the policy below judges the text the panel would run, on the connection the panel is bound to. A write that was
allowed runs only if the panel is still open and still bound to the connection judged; if it closed or moved to
another connection meanwhile, nothing runs, and a notice naming the caller says so. Your own runs in a panel pass no
gate.

An agent does not replace a statement someone else started: while one runs in the panel, `panel_run` and
`panel_refresh` are refused, and the panel is looked at again when the run is applied. An agent may replace its own
statement, and you may replace any. `panel_refresh` is also refused in a panel that has run no statement, or whose
statement still runs, the agent's own included.

| Statement | Ordinary connection | Production connection |
|---|---|---|
| read-only | runs | runs |
| not read-only | a card; runs on Run | refused; nothing runs |

A statement is read-only when all three hold, with comments removed:

| Check | Words |
|---|---|
| its first word is one of | `SELECT`, `WITH`, `SHOW`, `EXPLAIN`, `DESCRIBE`, `TABLES` |
| no later word outside quotes is one of | `INSERT`, `UPDATE`, `DELETE`, `MERGE`, `UPSERT`, `INTO`, `CREATE`, `DROP`, `ALTER`, `TRUNCATE`, `GRANT`, `REVOKE`, `COPY`, `CALL`, `VACUUM`, `REINDEX`, `CLUSTER`, `LOCK`, `REFRESH`, `NOTIFY`, `SHARE` |
| it holds none of | a semicolon between statements, a `$` outside quotes, a backslash inside a quoted string |

The check catches a write behind a read-only first word: a data-modifying CTE, `EXPLAIN ANALYZE` of a write,
`SELECT … INTO`, `SELECT … FOR UPDATE`. It refuses what it cannot settle, so text with several statements is never
read-only. It cannot see a function with side effects called from a `SELECT`. The check guards against mistakes and
is not access control: give a production connection a role without write privileges
([record 23](adr/0023-sql-from-claude-lexical-policy-production-refused.md)).

A production connection frames its panels in red, shows a red "prod" on its sidebar row, refuses Claude's writes,
and runs your own statements as typed. An agent cannot weaken a connection unasked. A `connection_save` that clears
`production`, or lowers the TLS mode, raises a connection card, and nothing changes until you allow it. The TLS
modes, weakest first: `disable`, `allow`, `prefer`, `require`, `verify-ca`, `verify-full`. `connection_save` keeps
every field the call leaves out ([§4.3](#43-secrets) has the one exception).

### 4.3 Secrets

| Secret | Where it lives |
|---|---|
| Claude login | Claude Code's own; comando never sees an API key |
| MCP tokens | in memory, and in the session's MCP configuration under `run/`, readable by its owner only; deleted when the process exits |
| Database passwords | on macOS with the standard data root, the login keychain, service `comando`, through `/usr/bin/security`; `connections.json` keeps an empty password. On any other system or data root, `connections.json`, as plain text ([record 20](adr/0020-passwords-in-the-macos-keychain-through-security.md)) |
| Intent log | every `password` field blanked |

The standard data root is `~/.comando`. On macOS, `-Dcomando.keychain=true` uses the keychain for another data root
too, and `-Dcomando.keychain=false` keeps the standard one's passwords in `connections.json`. So a test that moves the
data root never touches your keychain.

A password belongs to the host, port, database and user it was given for. The keychain account names the connection
and that target: `name user@host:port/database`, each part URL-encoded. A save that changes one of the four drops the
password, unless the save gives it again, and a notice asks for it. In the dialog, only typing in the password field
gives it again. From `connection_save`, a `password` argument does. So a stored password is never sent to another
target.

The keychain tool takes the password as an argument, so the process list shows it for the milliseconds the tool
runs. It reaches a file only when the keychain does not take it: `connections.json` then keeps it, so it is not lost.
Every keychain call is bounded at 10 s. Passwords are read while comando starts, before the window shows. Later
calls run on a thread of their own, `store-secrets`, so an unlock prompt never holds back your panel text. When the
keychain cannot be asked, the connection loads without its password and later saves keep the stored item. "Copy
details" on a connection never includes the password.

### 4.4 Text is never rendered as HTML

Swing renders a label, button, tooltip, tab title or table cell as HTML when its text starts with `<html>`, and
loads the images that HTML names. Text from Claude, a database or a stored conversation is someone else's text. So
it goes through `Plain`: renderers with HTML off, and a guard character before an `<html>` prefix.

Markdown shows only pictures that are files on this machine; any other image is its alt text
([record 58](adr/0058-markdown-shows-the-pictures-beside-it.md)). So text, Markdown and query results make comando
send no network request. A link in them opens in the browser only at your double click.

An HTML page you or an agent opens is the exception. A browser engine renders it in a panel and loads the pictures and
styles the page names, from the network too. The page's scripts run only for a page in a folder the Kit or
Brain tab lists, a session's working folder or Claude Code's temporary folder
([record 190](adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md)).

## Where next

- [Tutorial](tutorial.md): start a session and answer your first card.
- [Workbench](workbench.md): the window the tools act on.
- [claude](modules/claude.md) and [mcp](modules/mcp.md): the classes behind this page.
- [The kit](kit.md): the root a session runs on, and what a kit adds to it.
- [Architecture](architecture.md): intents, the reducer, and why a tool and a gesture are the same thing.
