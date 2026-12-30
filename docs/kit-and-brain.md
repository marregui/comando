# The kit and the brain

![A mind map: comando at the centre, with its branches kit, brain, sessions, agents and gates](images/kb-map.svg)

## In one paragraph

comando is the one place where you work with agents. What makes that work organised, predictable, improvable and
measurable is not comando alone. It is two folders comando hosts, and the sessions and agents that run on them.
The **kit** is how the sessions behave. The **brain** is what they remember and know. This page is the map: five
branches around comando, the place each of the four qualities lives, and a link to the page that goes deep. Read it
first if the words kit, brain, session, agent and gate are new to you.

## 1. The map in one table

Each branch answers one question.

| Branch | The question it answers | Where it lives | Go deeper |
|---|---|---|---|
| [Kit](#3-the-kit) | How do sessions behave? | A folder of Claude Code configuration, in git | [The kit](kit.md) |
| [Brain](#4-the-brain) | What do sessions remember and know? | A second folder, in git | [The brain](brain.md) |
| [Sessions](#5-sessions) | Who does the work? | One Claude Code or Codex process per session | [Claude Code in comando](claude-code.md) |
| [Agents](#6-agents) | Who helps, on what? | Sub-agents and other sessions in comando | [Claude Code in comando](claude-code.md) |
| [Gates](#7-gates) | What may stop an action? | The kit's rules and hooks, comando's approval card | [The kit](kit.md#8-agents-and-gates) |

No kit ships with comando. You bring one or make one: [Make a minimal kit](kit.md#9-make-a-minimal-kit).
Without a kit comando still works, on your own Claude Code setup. It then has no brain.

What an agent is, and the loop it runs, is in [Claude Code in comando](claude-code.md).

## 2. Four qualities, and where each lives

The [README](../README.md#why-a-harness) says what comando does for each quality. The mechanisms have pages of their own:

- **Organised**: [sessions](claude-code.md#1-the-claude-bridge), [sub-agents](claude-code.md#16-subagents) and
  [the tools](claude-code.md#32-the-tools) by which sessions prompt and read each other.
- **Predictable**: [approvals](claude-code.md#4-approvals-and-safety) and [the kit's gates](kit.md#8-agents-and-gates).
- **Improvable**: [the checkpoint](claude-code.md#2-the-checkpoint) and [the reflect cycle](brain.md#6-the-reflect-cycle).
- **Measurable**: [the status bar](workbench.md#17-the-session-bar-and-the-status-bar),
  [the metrics](claude-code.md#34-metrics) and [the learning loop](brain.md#8-the-learning-loop).

The four feed one another. A measure shows where work goes wrong; the brain and the kit change; the gates keep the
change safe; the next sessions run on it.

## 3. The kit

The kit is the agent's habits, written down: one folder that every session runs on. Read [The kit](kit.md) for its
eight parts, the manifest, and how comando finds, hosts, backs up and upgrades the folder.

## 4. The brain

The brain is the agent's notebook. A session forgets everything when it ends. The brain is where the useful part
goes, so the next session starts from it. It has three shelves and one habit:

| Part | What it holds |
|---|---|
| Memory | Working context: state, preferences, lessons |
| Knowledge base | What is true about the thing you work on |
| Scratchpad | Work in progress: plans, drafts, reports |
| Reflect | The habit that moves a session's lessons onto the shelves |

comando gives every session the brain's folder and names its memory folder to Claude Code. It runs the checkpoint
that triggers reflect, and backs the brain up with a git commit.

Read [The brain](brain.md) for the shelves and the reflect loop.

> **Learn: behaviour and state, kept apart.** A game has rules and a saved game. The rules change rarely, and with
> care. The saved game changes every time you play. Mixing them makes both hard to trust: an update to the rules
> could wipe your progress. Good systems keep the two apart. The kit is the rules and the brain is the saved game.
> comando keeps them in two folders, each with its own git history and its own backup.

## 5. Sessions

A session is one conversation with one agent process. comando starts the process, hands it your prompts, and draws
what comes back. The session runs on the kit and writes to the brain.

Every session has a context window: the text the model can see at once. Before it fills, comando runs the
[checkpoint](claude-code.md#2-the-checkpoint), so the session saves what it learned before its history shrinks.

Read [Claude Code in comando](claude-code.md) for sessions, models, effort and transcripts.

## 6. Agents

One session can hand narrow tasks to two kinds of helper.

| Helper | What it is | In comando |
|---|---|---|
| Sub-agent | A helper a session starts, with a context of its own and a type from the kit's `agents/` | A tab you can read ([ADR 0109](adr/0109-a-sub-agent-is-a-session-tab.md)) |
| Another session | A peer with its own topic | Sessions prompt each other, without a card ([ADR 0044](adr/0044-sessions-prompt-each-other-without-asking.md)) |

The kit says how helpers are briefed. See [Agents and gates](kit.md#8-agents-and-gates).

## 7. Gates

An agent acts through tools, and a tool can delete a file or send a message. A gate is a point where such a call
can be stopped. Read [Agents and gates](kit.md#8-agents-and-gates) for the gates and who owns each.

> **Learn: human in the loop.** An automatic system is fast, and it can be wrong at full speed. One fix is to put
> a person at the few steps that cannot be undone. The machine does the routine work and stops to ask before the
> dangerous step. The skill is in choosing those steps: too many questions, and you stop reading them. comando's
> approval card is that stop, and the kit's permission rules decide which calls reach it.

## 8. Follow one prompt around the map

The branches are not a list. They are a loop, and every prompt walks it.

![One prompt travels the map in six steps: you, the kit's hooks, the session, the gates, the agents, reflect](images/kb-prompt.svg)

1. **You** type a prompt in comando. comando hands it to the session's process.
2. **The kit**'s hooks can add context, such as its rules and the memory files to open.
3. **The session** thinks and asks to use tools.
4. **The gates** check each tool call. Most pass. Some stop, and one may ask you.
5. **Agents** take the narrow tasks and report back.
6. **The brain** grows: at the checkpoint, reflect writes down what the session learned.

The next prompt starts from a brain that knows a little more. That is the point of the whole map: comando, the
habits and the notebook together make each session better than the one before, and the measures show whether it
is.

## Where next

- [The kit](kit.md): the eight parts, the manifest, how comando finds and hosts a kit.
- [The brain](brain.md): memory, knowledge base, scratchpad, reflect and the learning loop.
- [Claude Code in comando](claude-code.md): sessions, approvals, the checkpoint and the metrics.
- [Architecture](architecture.md): how comando itself is built.
- [The documentation hub](README.md): every page of the network.
