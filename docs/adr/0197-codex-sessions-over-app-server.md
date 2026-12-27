# 197. Codex sessions over `codex app-server`

| Date | Status | Decided by |
|---|---|---|
| 2026-11-27 | accepted; built; amended 2026-11-29 (§4), 2026-12-25 (§2) | Miguel and Claude |

## 1. Context

Miguel's ChatGPT Pro plan makes OpenAI's Codex a second agent beside Claude Code. A Codex session must feel like a
Claude session: its own panel, the same transcript blocks, the session list, start and stop, model and effort, prompts
from other sessions, comando's MCP tools and metrics. Since 2026-11-29 it holds a Claude Code session's rights (§4).

## 2. Decision

1. **The model names the engine.** `Engine.of(model)`: the Codex families `sol`, `astra`, `luna` and any `gpt-…` id run
   on Codex, everything else on Claude. No new session field, so `sessions.json` is unchanged. A model of the other
   engine is refused while the session runs or keeps its conversation, which that engine cannot resume, and for a copy
   of it, unless its start failed before the engine reported the conversation; the menus and the palette offer the
   session's own engine's models (amended 2026-12-25: such a model was saved, and the next start handed the
   conversation's id to the wrong engine).
2. **One router.** `EnginePort` implements `ClaudePort` and sends each session's calls to `ClaudeAdapter` or
   `CodexAdapter`; the reducer and `EffectRouter` stay engine-blind.
3. **One `codex app-server` process per session**, JSON-RPC over stdio. `thread/start` carries the model (`sol` →
   `gpt-6.2-sol`, effort `medium` by default), approval `never`, developer instructions, and a `config` map with a
   permission profile, `peer`, that writes the whole disk and reaches the network (§4), plugins and apps off,
    the user's resolved MCP servers off and comando's MCP server on with the session's bearer ticket and its tools approved
   (`default_tools_approval_mode = "approve"`: under approval `never` a tool that needs approval fails; comando's
   write tools ask the user through its own cards).
    Before the thread call, `config/read` identifies the servers Codex resolved for the working directory.
    Older servers can fall back to reading the configuration files.
   Before the thread call, `skills/extraRoots/set` gives Codex the kit's `skills/` folder, when the kit has one, to
   list beside its own; a refusal is a note in the session, not a failed start.
   The `config` map also carries `bypass_hook_trust` and a `PreToolUse` hook on the shell tools
   (`Bash|shell|exec_command`) that runs the kit's `kill-guard` and `instance-guard` through `bin/kit-python`, each
   whose script exists (since 2026-11-29 the other guards §4 names too); probed the same day, `kill-guard` denied a
   `pkill -f` unchanged.
4. **Prompts map onto turns.** A prompt is `turn/start`; Interrupt is `turn/interrupt`; `/model X` and `/effort X` change
   the next turn's. `/compact` (the compact buttons, the automatic checkpoint) is `thread/compact/start` on the running
   thread, with a note; its `contextCompaction` item shows as the compaction note a Claude session shows, and a refusal
   is a note. Codex compacts in a turn of its own and refuses `turn/start` until it completes, so the command's turn
   ends with that turn, at the context Codex estimates after it; a prompt sent meanwhile, as the checkpoint's carry-on,
   waits for it (amended 2026-12-03: the turn had ended at the request, and the carry-on was refused). `/clear` starts a new thread on the running server with the parameters the session started with, between
   turns only: the transcript empties and the new thread's id reaches the session as its conversation id. A Claude
   command Codex lacks is answered with a note and ends its turn in error, so no checkpoint takes it for one that ran;
   `/reflect [args]` (the checkpoint's) is a turn that reads the kit's `skills/reflect/SKILL.md` and follows it.
   A stopped session's history is its stored thread, read by a short-lived `codex app-server` of its own (no MCP
    ticket): `thread/turns/list` reads full turns oldest first, paging through history. A first-page invalid-request
    or method-not-found reply triggers a compatibility read with `thread/read` and `includeTurns`. Each stored item shows as the live
    turn showed it, and there is a turn end per
   turn, without a turn event or an intent; a thread that cannot be read is a log line and a note. Notifications
   of a thread the session left by `/clear` are dropped, and `/compact`, like `/clear`, runs between turns only. A resume keeps sending the
   whole permission table: without it Codex 0.172.0 refuses the saved profile (probed 2026-11-27).
5. **Items map onto blocks.** `agentMessage` → assistant text, `reasoning` → thinking, `commandExecution`, `fileChange`
   and `mcpToolCall` → tool calls, `turn/completed` → turn end; `thread/tokenUsage/updated` → context; each turn writes
   the metrics `turn` event.
6. **Sub-agents show as Claude's do.** A `subAgentActivity` item of kind `started` (the spawn call's id, the child's
   `agentThreadId` and `agentPath`) is an `Agent` call, running until the activity of kind `completed` or
   `interrupted`. The child thread's notifications arrive on the session's connection with the child's `threadId`
   (probed 2026-11-27, 0.172.0) and go to a mapper of its own, into the transcript the sub-agent view shows, so the view
   follows it live; notifications of any other thread are dropped. A sub-agent of a stored thread is read, when its
    view opens, from its own stored thread, by the running server or a short-lived one.

## 3. Consequences

- Under approval `never`, Codex's own denied writes return to the model. For comando's question cards, see
  [Approval cards](../claude-code.md#41-approval-cards).
- A session accepts rule files that use literal `prefix_rule` declarations with `prompt` or `forbidden`
  decisions. An allow rule runs a command outside the sandbox and `codex app-server` cannot skip it.
  If a file's effect cannot be established, the session reports the file and refuses startup.
- An imported or copied session forks the thread (`thread/fork`); a restarted one resumes it.
- A session's engine is fixed by the model it starts with: `/model` of a Claude model on a Codex session is refused
  with a note. In the session's dialog a model of the other engine is refused while the session runs or keeps its
  conversation (amended 2026-12-25, §2): pick a new conversation there, or make a new session.
- A turn's end reports the prompts that wait behind it (amended 2026-12-22: it reported none, so a prompt queued
  behind the turn that crossed the checkpoint threshold ran as the reflect in comando's count, `/compact` came while the
  reflect ran and was refused, and the carry-on followed with nothing compacted). A turn is steered to its end at the
  threshold only while a checkpoint is to follow it (`SessionState.awaitsCheckpoint`, the reducer's own condition).
- Known limit: an interrupt asked before a turn's id arrives is sent once it arrives.

## 4. Amendment: Codex as a peer (2026-11-29)

Miguel: a Codex session is a first-class peer of a Claude Code session, with the same rights, tools, metrics, cdb
access and checks.

- **Rights.** The profile `peer` writes `:root` and enables the network: a Claude Code session under the kit runs in
  bypass mode with the same reach. Every shell command passes the guards the kit runs on a Claude session's:
  `kill-guard`, `instance-guard`, `pr-assign-guard`, `day-folder-guard` and the commit gate (`standard-gate commit`).
  The developer instructions carry the kit's rules.
- **Reflect.** `/reflect` runs the kit's reflect skill as a turn, so the checkpoint's reflect → compact → continue runs
  in order on Codex too; the turn's end, from `turn/completed`, is what the checkpoint waits for.
- **Refusals.** A slash command Codex lacks ends its turn with `error` and the reason: before, it ended without one and
  the checkpoint read a refused `/reflect` as a finished one and sent its carry-on prompt.
- **Voice.** The developer instructions ask for clear British English with dry wit, errors and incidents plain.
- **Unchanged.** cdb and the comando MCP tools reach Codex through the session's MCP ticket as before; its turns write
  the same metrics `turn` event, engine named by the model.

## 5. IntelliJ and native file edits

- **Code reading.** When the kit supplies an IntelliJ endpoint and a read-only tool list, interactive Codex uses
  IntelliJ for indexed navigation. The kit's guards check shell reads and IntelliJ `read_file` calls.
  Other user-configured MCP servers stay
  disabled by this launcher. If the user already declared an `idea` server in Codex, the kit's server uses an
  unused name and leaves the user's entry disabled.
- **File guards.** When the kit supplies native file hooks, a patch's paths pass through
  the instance, day-folder and coding-standard guards. A whole shell read of the standards file counts for the
  standard gate. The downstream file hooks check written code and update the brain and scratchpad records.
- **Shell and stop.** Shell-based file writes and turn completion reach the kit's shared checks through
  Codex's hook events. The kit pairs shell start and completion by tool call to obtain elapsed time.
- **Launch.** A kit may provide a launcher that adds its tool directories to the process environment.
  The thread and its hooks receive the active kit and data roots. Comando logs the executable and the version
  the server reported on successful start.

## 6. Kit skills and effort (2026-12-02)

Thread start, resume and fork read the kit's skill frontmatter into the developer instructions alongside the existing
skills root. The instructions tell the model to read matching skills in full before acting, and to use medium for
sub-agents except security and concurrency review lenses at xhigh. The `deep` skill uses a run token on the
adapter's shared loopback listener to request high effort through `turn/settings/update`. Before starting a turn,
comando sends a developer message with the starting effort and the live command when promotion is needed. That
message supersedes earlier promotion instructions on resume. A turn that starts at high effort or higher proceeds
after reading the skill. The listener captures the active turn on receipt and rejects the request if that turn has
ended before the strand handles it. Each run revokes its token on exit, and the adapter closes the listener on
shutdown. Each later turn starts at the session's configured effort. If promotion fails on a turn that needs it,
the model asks the user to set `/effort high` and start the work.
