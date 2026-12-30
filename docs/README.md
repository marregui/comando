# comando's documentation

![The comando universe: you and one client at the centre; around it sessions, agents, the kit, the brain, gates and measures, and the code, each with the pages that explain it; databases and cdb small, marked as a bonus](images/arch-universe.svg)

## In one paragraph

This is the map of comando's documentation. comando is a desktop harness for working with AI agents: many sessions
at once, organised by topic, predictable because their actions pass rules and your approval, improvable because what
they learn is kept, measurable because their context, usage and time are on screen, and all of it in one client.
The pages follow that frame: the window and its sessions first, then the kit and the brain that make agents better
over time, then the code. Databases are a bonus the same editor carries, on a page of their own. A page that explains
starts with a picture and one paragraph, so you can stop early and still know the idea. Boxes marked **Learn** explain
the computer science behind a design, in plain words. Pick a path below, or jump to any page from the table.

## Three reading paths

![Three reading paths: a newcomer goes from INSTALL to the tutorial, the workbench and Claude Code; someone who wants agents that learn goes from kit and brain to the kit and the brain; a developer goes from the architecture to the module pages, development and the decision records; databases, cdb's SQL and cdb are a bonus, read at any time](images/arch-paths.svg)

| You are | You want | Read, in this order |
|---|---|---|
| **A newcomer** | to work with agents in comando today | [INSTALL](../INSTALL.md) → [Tutorial](tutorial.md) → [Workbench](workbench.md) → [Claude Code in comando](claude-code.md) |
| **Building agents that learn** | rules, tools and a memory that make agents better from one session to the next | [Kit and brain](kit-and-brain.md) → [The kit](kit.md) → [The brain](brain.md) |
| **A developer** | to read or change the code | [Architecture](architecture.md) → [the module pages](#the-code) → [Development](development.md) → [the decision records](adr/README.md) |

## Every page

### Work with agents

| Page | What it explains |
|---|---|
| [INSTALL](../INSTALL.md) | how to install, upgrade and remove comando, with Claude Code or by hand |
| [Tutorial](tutorial.md) | a guided first session: a prompt, a transcript, an approval card, a second session, the checkpoint |
| [Workbench](workbench.md) | the window as the one client for agents: panels, the sidebar, views, approvals, the session bar and status bar |
| [Claude Code in comando](claude-code.md) | sessions, the checkpoint, the tools an agent has in comando, approvals and safety |

### Make agents better over time

| Page | What it explains |
|---|---|
| [Kit and brain](kit-and-brain.md) | the two ideas together, and how comando shows them |
| [The kit](kit.md) | the rules, tools and checks an agent works with |
| [The brain](brain.md) | what an agent remembers between sessions, and how it stays true |

### A bonus: databases

| Page | What it explains |
|---|---|
| [Databases](databases.md) | the same editor runs SQL: connections, results, plots, the schema, the machine's cdb, and agents' queries |
| [cdb](https://github.com/marregui/cdb/blob/main/docs/cdb.md) | comando's own time-series database: how it stores, writes and queries |
| [cdb's SQL](https://github.com/marregui/cdb/blob/main/docs/cdb-sql.md) | the SQL cdb speaks |

### The code

| Page | What it explains |
|---|---|
| [Architecture](architecture.md) | how the pieces fit: modules, one command's path, threads, sessions, instances, files |
| [core](modules/core.md) | the state, the reducer, the ports, the thread kit |
| [testkit](modules/testkit.md) | the fakes the tests share |
| [db](modules/db.md) | connections, lanes, results |
| [claude](modules/claude.md) | the `claude -p` process and its stream |
| [mcp](modules/mcp.md) | the MCP server and its tools |
| [tools](modules/tools.md) | Gradle, folders, git |
| [ui](modules/ui.md) | the Swing window and its widgets |
| [app](modules/app.md) | the wiring, the store, start and exit |
| [Development](development.md) | build, test, release, and the rules for code |
| [The decision records](adr/README.md) | why each choice is the way it is, one record per decision |

## How to read a page

The pages that explain comando have the same shape, so you always know where you are. INSTALL is a list of steps to
follow, and the decision records have a form of their own.

1. **A picture.** The whole idea, before any words.
2. **In one paragraph.** What it is, who it is for, why it exists.
3. **Numbered sections.** The idea, how it works, what it offers. A picture where structure matters.
4. **Learn boxes.** The general idea behind the design: an event loop, a reducer, publish and subscribe.
5. **Where next.** Two to five pages that follow from this one.

These colours mean the same in every picture. Silver marks one more part, which the picture names, such as the
instances.

| Colour | Means |
|---|---|
| Gold | the centre of the picture: you, or the part the page is about |
| Blue | comando |
| Copper | Claude Code |
| Green | the kit and the brain |
| Grey | what lies outside comando, and what travels to it |

> **Learn: abstraction.** Nobody can hold a whole system in their head at once. So engineers draw it at several
> levels, like maps: a country map shows cities, a city map shows streets. Each level hides the detail of the one
> below and keeps only what you need to decide where to go. These pages work the same way. The hub shows the universe,
> the architecture page shows the modules, a module page shows the classes. When you feel lost, go up one level.

## Where next

- [Tutorial](tutorial.md): start working with agents in comando.
- [Kit and brain](kit-and-brain.md): start making agents that learn.
- [Architecture](architecture.md): start reading the code.
