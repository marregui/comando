# <img src="docs/images/comando.svg" width="44" alt="comando's icon: three chevrons, grey, gold and orange, on a graphite tile"> comando

![A mind map: comando at the centre, with its branches kit, brain, sessions, agents and gates](docs/images/kb-map.svg)

**A desktop harness for working with AI agents: organised, predictable, improvable and measurable, in one window.**

![comando's window: five sessions in the sidebar, one session's prompt and transcript, a latency plot beside them, and a status bar that counts an approval waiting](docs/images/screenshot.png)

[![build](https://github.com/marregui/comando/actions/workflows/build.yml/badge.svg)](https://github.com/marregui/comando/actions/workflows/build.yml)
![Java 25](https://img.shields.io/badge/Java-25-E76F00?logo=openjdk&logoColor=white)
![macOS and Linux](https://img.shields.io/badge/macOS%20%C2%B7%20Linux-desktop%20app-000000)
![Claude Code 2.1](https://img.shields.io/badge/Claude%20Code-2.1-D97757?logo=anthropic&logoColor=white)
[![Apache 2.0](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

## In one paragraph

comando is where you work with agents. It runs real Claude Code and Codex sessions, several side by side, and gives
each one a panel: an editor to write to it, a transcript of what it does, and the tables, plots, diffs and approval
cards it produces. Around the sessions sit a kit, the rules and tools that say how agents behave, and a brain, what
they remember from one session to the next. comando hosts both, measures the work, and keeps every view you need
in one client, so many agents can work at once and you still know who does what, what waits on you, and whether
the work is getting better.

## Why a harness

An agent in a terminal is one conversation you watch scroll by. Real work runs several at once, on different
topics, over days. comando is built for that.

| | What comando does | Read |
|---|---|---|
| **Organised** | one session per panel and per topic; sub-agents open as tabs you can read; sessions hand work to each other; the status bar lists who works, who has finished and who waits for you | [Workbench](docs/workbench.md) |
| **Predictable** | an agent's tool calls pass the kit's permission rules and hooks, and a call left to ask becomes an approval card you answer in the window; an append-only audit log records every tool call comando serves and every decision | [Claude Code in comando](docs/claude-code.md#4-approvals-and-safety) |
| **Improvable** | a checkpoint writes what a session learned into the brain before its context is compacted; the next session starts from it | [The brain](docs/brain.md) |
| **Measurable** | context use, plan usage and an ETA per run on screen; every instance's metrics and the kit's measurements in one time-series database you can query | [Workbench](docs/workbench.md#17-the-session-bar-and-the-status-bar) |
| **Centralised** | transcripts, results, plots, diffs, a terminal, Gradle runs, files and git changes in one window, which agents can drive through comando's MCP server | [Workbench](docs/workbench.md) |

## The agents

| | | Read |
|---|---|---|
| **Claude Code, as it is** | each session is a real `claude -p` process with your own login, rules, hooks and skills | [Claude Code in comando](docs/claude-code.md) |
| **Codex too** | a Codex session runs over `codex app-server` when the Codex CLI is installed | [Codex sessions](docs/claude-code.md#18-codex-sessions) |
| **A kit** | the agents' habits, written down: instructions, permission rules, hooks, skills, agent types, tools | [The kit](docs/kit.md) |
| **A brain** | memory, a knowledge base and a scratchpad, kept true by a reflect cycle | [The brain](docs/brain.md) |
| **Isolated instances** | several comandos on one machine, each with its own kit, brain and data | [Architecture](docs/architecture.md) |

No kit ships with comando: you bring one or make one ([Make a minimal kit](docs/kit.md#9-make-a-minimal-kit)).
Without a kit comando still runs, on your own Claude Code setup.

## A bonus: databases

The same editor runs SQL. A block of text goes to the panel's session as a prompt, or to the panel's database as a
query, and results come back as tables, plots and `EXPLAIN` trees. comando connects to PostgreSQL and QuestDB over
the PG wire protocol, and runs its own time-series database, [cdb](https://github.com/marregui/cdb), which also
holds its metrics. Agents can query the same connections, with your approval for anything that writes.

## Install

Ask Claude Code:

```
Install comando from https://github.com/marregui/comando/releases/latest
```

Claude Code follows [INSTALL.md](INSTALL.md). Then **Help ▸ Tutorial** opens the [tutorial](docs/tutorial.md).
comando runs on macOS (Apple silicon) and Linux (x64) and has no Windows package.

| System | Release file |
|---|---|
| macOS 11 or later, Apple silicon | `comando-<version>-macos-arm64.dmg` |
| Linux, x64 | `comando-<version>-linux-x64.tar.gz` |

Each file carries its own Java runtime. You also need the [Claude Code](https://github.com/anthropics/claude-code)
CLI, in a version [Development](docs/development.md#1-prerequisites) names; the Codex CLI is optional. To install
by hand, start at **Without an agent** in [INSTALL.md §1](INSTALL.md#1-prerequisites). comando keeps its data in
`~/.comando`, and its metrics in `~/.comando-cdb`.

## Build from source

You need JDK 25 and the Claude Code CLI.

```sh
./gradlew :app:run       # start comando
./gradlew build          # compile and test
./gradlew :app:package   # this system's release file, in app/build/package
```

[Development](docs/development.md) lists every task and setting.

## Documentation

Start at [docs/README.md](docs/README.md). It is a map with three reading paths.

| You want to | Start with |
|---|---|
| use comando | [Tutorial](docs/tutorial.md) |
| learn how agents get rules, tools and a memory | [Kit and brain](docs/kit-and-brain.md) |
| read or change the code | [Architecture](docs/architecture.md) |
| learn how the database works inside | [cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md) |

## Built with

Java 25 and Swing, JavaFX (its WebView shows HTML pages in panels), FlatLaf, jsvg, RSyntaxTextArea, JediTerm and
pty4j, commonmark-java, SLF4J, the PostgreSQL JDBC driver. The JSON, the diffs, the SQL completion and the icons are
comando's own code, and so is the database, cdb, a library of its own
([marregui/cdb](https://github.com/marregui/cdb)). The build has eight Gradle modules.

## Licence

comando is under the [Apache License 2.0](LICENSE). Third-party components keep their own licences.
[Third-party components](licenses/THIRD-PARTY.md) names each with its version, holder, source and full licence text:

| Licence | Components |
|---|---|
| GPL-2.0 with the Classpath Exception | the Java runtime (Eclipse Temurin), JavaFX |
| LGPL-3.0 or Apache 2.0 | JediTerm |
| LGPL-2.1 or Apache 2.0 | JNA |
| EPL-1.0 | pty4j |
| Apache 2.0 | FlatLaf, cdb, Kotlin's standard library, JetBrains annotations |
| BSD | RSyntaxTextArea, commonmark-java, the PostgreSQL JDBC driver |
| MIT | jsvg, SLF4J |
| several, listed on that page | the native libraries JavaFX carries, the libraries cdb carries |
