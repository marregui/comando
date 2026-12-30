# Your first hour with agents, hands on

![The walk as a map: nine stops in one window, from the first panel to the checkpoint, with SQL as an optional last stop.](images/tut-map.svg)

## In one paragraph

This page is a walk you take with your hands on the keys. You open comando, start a Claude
session, send it a prompt, read what it did, and answer the one request it cannot carry out alone. Then you start a
second session on another topic and watch both from the status bar: who works, who waits, how full each context is,
how much of your plan is spent and when a turn should end. Last, you run the checkpoint that keeps a long session
healthy. It is for anyone who has used an AI chat and wants to work with agents in an organised, predictable,
improvable and measurable way, from one place. Each stop says what to type, what you see, and what idea is at work.
The picture helps, and the text is complete without it.

| Stop | You do | You learn |
|---|---|---|
| [0. Before you start](#0-before-you-start) | check three things | what the walk needs |
| [1. The window](#1-the-window) | open comando | where everything is |
| [2. A session](#2-a-session) | create the session `tutor` | a session, its folder and its panel |
| [3. A prompt and its transcript](#3-a-prompt-and-its-transcript) | send a prompt, read the answer | the agent loop |
| [4. An approval card](#4-an-approval-card) | deny a request, then allow it | a human in the loop |
| [5. A second session](#5-a-second-session) | create `reader`, give each session work | sessions side by side |
| [6. Who works, who waits](#6-who-works-who-waits) | read the status bar and the sidebar | one place for every session |
| [7. Context, plan and ETA](#7-context-plan-and-eta) | read the session bar | measuring an agent |
| [8. The checkpoint](#8-the-checkpoint) | run Reflect, then Compact | keeping a long session healthy |
| [9. Optional: SQL](#9-optional-sql) | connect to the database, run one query | the bonus: databases |

## 0. Before you start

| You need | Check |
|---|---|
| macOS or Linux | the keys below are written as on a Mac |
| comando | installed from a release (`INSTALL.md` at the top of the repository), or a clone and JDK 25 |
| Claude Code, logged in | `claude --version` prints a version and `claude -p "hi"` answers |

Create an empty folder for the sessions to work in:

```
mkdir -p ~/comando-tutorial
```

## 1. The window

Start comando: the installed application, or `./gradlew :app:run` in a clone. The window opens with one panel,
**scratch**, holding a short welcome text.

| Part | What it is |
|---|---|
| **Sidebar**, left | a row of icons, each a tab: **Sessions**, **Kit**, **Brain** (rest the pointer on one to read its name); the Sessions tab lists every session |
| **Panel tabs**, top | each tab is a panel: one editor with its own text |
| **Editor** | where you write prompts, and SQL when you want it, mixed in one text |
| **Session bar** | the panel's session: its state, its ETA, its model, its context and the checkpoint buttons |
| **Lower tabs** | **Session** (⌃1), **Approvals** (⌃2), **Terminal** (⌃3), **Results** (⌃4) |
| **Status bar**, bottom | the latest notice, the work running, the requests waiting, your plan usage and the clock |

One idea runs through the whole window: **a panel is bound to at most one session and one connection**. A prompt you
send from a panel goes to its session. SQL goes to its connection.

Two keys find everything else. **⌘⇧P** opens the palette: every command that can run now, with its key. **⌘⇧/**
shows the table of keys.

> **Learn: why a harness.** A single chat with a model is easy to start and hard to keep in order. Run three at once
> and you lose track of which one waits for you, what each has cost and which one is about to forget its task. A
> harness puts every session in one place and shows the same facts about each, always in the same place. That makes
> the work organised and predictable. Because each turn is measured, you can also see what got better when you
> changed a prompt, a model or a habit.

## 2. A session

A session is a Claude Code process, or a Codex one when you pick a Codex model, that comando starts for you in a folder
you choose. It keeps one conversation, and it comes with a panel of its own.

1. Right-click the first icon at the top of the sidebar (its tooltip says **Sessions**) and choose
   **New session…**. Fill in:

   | Field | Value |
   |---|---|
   | Name | `tutor` |
   | Model | `haiku` |
   | Working directory, under **▸ More** | your `~/comando-tutorial` folder |

   Click **Save**. *You should see* a new panel, **tutor**, and a row `tutor` in the Sessions tab.
2. Look at the session bar under the **tutor** editor. On the left is the session's chip with its name, then a grey
   plug: the session is stopped. *You should see* the tooltip "Stopped; click to start it" when you rest the pointer
   on the plug. You do not have to click it: the first prompt starts the session. Once the session has a
   conversation, an arrow follows the plug: it starts the session on a new conversation, so leave it for now.

The **scratch** panel has no session: its session bar shows **no session ▾**. Click it to create a session named
after the panel (**New session scratch…**), or to open another session in that session's own panel (**Open tutor**).
Only a file you opened can be attached to a session that exists (**Attach to tutor**). **⌘⇧K**
(**Session settings…**) opens the settings of the focused panel's session, or of a new one when the panel has none.

## 3. A prompt and its transcript

1. In the **tutor** panel, type this block and press **⌘⇧⏎**, which sends the block to the session:

   ```
   In one sentence, what is an AI agent?
   ```

   *You should see* the plug turn green, the lower panel switch to **Session**, and the answer stream in.
2. Send a second block the same way:

   ```
   List the files in this folder, then tell me in one line what you found.
   ```

   *You should see* the transcript grow: your prompt, a card for each tool Claude calls, and the answer. A tool that
   only reads, such as listing a folder, may run without asking you, depending on your Claude Code settings.
3. **⌘⏎** works too. It looks at the block and decides whether it is SQL or a prompt; the gutter beside the block
   shows which way it will go. **⌥⏎** always runs the block as SQL, **⌘⇧⏎** always sends it to the session.
4. While a turn runs, **⌘⇧.** interrupts it. The session stays up and keeps its conversation.

When Claude hands part of the work to a sub-agent, a chip for it appears above the transcript while it runs. Click the
chip to see the sub-agent's card; a double click opens its own tab in the lower panel.

> **Learn: the agent loop.** A language model produces text and nothing else. It cannot list a folder or write a
> file. What it can do is write a request, such as "list this folder", in a fixed format. The program around it
> carries the request out and hands back the result as more text. The model reads that and decides the next step,
> and this loop is what "an AI agent" means. The transcript shows every turn of that loop, so you can see what the
> agent did and not only what it said.

## 4. An approval card

Some tools change things: writing a file, running a shell command. Claude Code asks before using them, and comando
turns each such request into a card in the **Approvals** tab.

1. In the **tutor** panel, send this block with **⌘⇧⏎**:

   ```
   Create a file named hello.txt in this folder, holding the single line: hello from tutor.
   ```

   *You should see* "1 waiting for approval" in gold in the status bar, and a card in the **Approvals** tab (**⌃2**)
   that names the tool and what it would write. If no card comes and the file appears, your Claude Code settings
   already allow file writes in this folder; read the next steps, use `hello.txt` where they say `greeting.txt`, and
   go on.
2. Click in the card's note field, whose hint says "Note for Claude: ⏎ denies with it". Type `not yet, call it
   greeting.txt` and press **⏎**. The request is denied with your note. *You should see* the denial and your note in the
   transcript, and Claude, as a rule, ask again, this time for `greeting.txt`.
3. On the new card, click **Allow once** (or press **⏎**). *You should see* the card go, the gold count disappear,
   and Claude finish its turn. The file `~/comando-tutorial/greeting.txt` now exists.

| Button | Key | Does |
|---|---|---|
| **Allow once** | ⏎ or A | allows this call |
| **For session** | S | allows the same kind of call for the rest of the session; for a file, edits in its folder |
| **Always** | L, then L again | only on the card of a shell command or a web fetch, so not on this one: allows it from now on, in the project's `.claude/settings.local.json` |
| **Deny** | D or Esc | refuses the call |

Other cards use the same keys: a question Claude asks you has **Answer** and **Skip**, a plan has **Approve plan**
and **Keep planning**. With no card waiting, the tab says "No approvals waiting. Permission requests from every
session arrive here." Every session's requests come to this one tab.

> **Learn: a human in the loop.** A model can be wrong with full confidence, and a deleted file cannot always be
> brought back. So the engineering question is where a person must decide. Reading is cheap to allow; changing
> things waits for you. A note on a denial is worth more than a plain no: it tells the agent what to do instead.
> Giving a helper the smallest set of powers that does the job is called the principle of least privilege.

## 5. A second session

Real work runs in parallel: one session on one topic, another on the next.

1. Right-click the first icon at the top of the sidebar again (**Sessions**), choose **New session…**, and fill in
   Name `reader`, Model `haiku`, Working directory `~/comando-tutorial`. Click **Save**. *You should see* a third
   panel, **reader**.
2. In the **reader** panel, send:

   ```
   Read greeting.txt and write a two-line poem about it. Do not create any files.
   ```

3. Without waiting, click the **tutor** tab and send:

   ```
   Write a short notes.md in this folder that lists every file here with one line about each.
   ```

Both sessions now work at once, each on its own topic, each in its own panel and transcript. The **Session** tab
always shows the transcript of the session of the panel in front.

To watch both at once, right-click the **reader** tab and choose **Float in a new window**. Each window has its own
**Session** tab, which follows the panel in front there. **Return to main window**, in the same menu, brings it back.

## 6. Who works, who waits

You do not have to visit each panel to know where things stand.

- **The status bar** counts the work across the window: for example "1 session working", and in gold "1 waiting for
  approval" when tutor asks to write `notes.md`. Click the counts: *you should see* a list of who is working, and on
  what.
- **The Sessions tab** sorts the sessions into groups: **Needs you** (a card waits), **Working**, **To read** (a turn
  ended that you have not read yet) and **Idle**. *You should see* tutor under Needs you while its card waits, and
  reader under To read once its poem is done.
- **The Approvals tab** holds the cards of every session. Answer tutor's card with **⏎**.

Double-click a row in the Sessions tab to bring that session's panel forward; on a To read row it opens at the last
turn's report. Once you have read both, both rows move to Idle.

## 7. Context, plan and ETA

Each session bar carries three measures. Click the **tutor** tab and look along its bar.

| You see | Where | What it tells you |
|---|---|---|
| `ctx 41k (4%)`, numbers of your own | session bar, right | how much of the model's context window the conversation fills |
| a line of times, or "no run yet" | session bar, after the plug and the new-conversation arrow | the UTC start, estimated delivery in UTC and elapsed time |
| `Claude Session 5% (resets …) · Week 43% (resets …)` | status bar | how much of your plan's allowance is spent, in this session window and this week |

Rest the pointer on the ETA line to see the run's details. Once a run passes the displayed time, the line turns gold and
the card shows how late it is. The plan usage is read every 12 minutes, so it trails your work a little.

> **Learn: the context window.** A model reads the whole conversation again at every turn, and it can read only so
> much: that limit is its context window. As the conversation grows, each turn costs more and the model attends less
> well to what came early. Watching the share go up tells you when a session is getting heavy, before its answers
> show it. The fix is not to start over, but to write down what matters and shrink the rest.

## 8. The checkpoint

A checkpoint keeps a long session healthy in two steps: first the session writes down what it learned, then the
conversation is compacted to a summary.

1. On the right of the **tutor** session bar, after the context, are four buttons: **Reflect** (a bookmark), then
   **Compact**, **Clear** and **Wrap up**. The bookmark turns from grey to purple as the context nears the checkpoint
   threshold, and blinks when it is close.
2. Click **Reflect**. It sends the session's checkpoint prompt: `/reflect` unless you change it. `/reflect` is a
   command a kit provides. Without one, press **⌘⇧K**, open **▸ More**, and set **Checkpoint prompt** to a prompt of
   your own, such as `Write what we did and what is left into notes.md.`; leave it empty and Reflect is hidden.
3. When the reflect turn ends, click **Compact**. It sends `/compact`: Claude Code replaces the conversation with a
   summary. *You should see* the context share drop.

You do not have to do this by hand. When a turn ends with the context at or above the checkpoint threshold, 40% unless
you change it with the palette's **Checkpoint threshold…**, comando runs the checkpoint prompt, then `/compact`, then
tells the session to carry on. While it runs, the ETA line says "checkpoint" in purple.

**Clear** sends `/clear` and starts a new conversation in the same session. **Wrap up** clears the conversation and the
panel, stops the session and closes the panel: the end of a piece of work.

> **Learn: write it down, then forget.** People keep a long task going by writing notes and trusting the notes
> rather than their memory. A session can do the same. Reflecting first means the facts worth keeping land in a
> file before the summary drops the detail. Doing it at a fixed threshold, every time, makes long sessions behave
> the same way from one day to the next, which is what lets you compare them.

## 9. Optional: SQL

comando also runs SQL, and brings its own database, cdb. This is a bonus, not the point of the walk; skip it if you
have no use for it.

1. cdb is normally running already: comando starts it about a minute after its own start. To check, press **⌘⇧P** and
   type `machine's`. Only if the list shows **Start the machine's cdb**, press **⏎** on it. If it shows
   **Stop the machine's cdb**, or neither, there is nothing to start: press **Esc** and leave cdb running.
2. In the **scratch** panel, the header shows a database icon and the name `local cdb`. If the icon is grey, click it:
   it turns blue, the panel is connected. If it is blue already, go on.
3. Put the caret in this block and press **⌥⏎**:

   ```sql
   SELECT now();
   ```

   *You should see* the **Results** tab with one row: the server's clock, in UTC.

The databases page (`databases.md` in the docs folder) covers connections, the result grid, plots and cdb in full.

**Quit and come back.** Press **⌘Q**. When something still runs, such as a turn or a query, comando names it and asks
first. Then it stops the sessions' processes and saves your panels. Start it again: *you should see* your panels, their
text and their bindings as you left them. Sessions come back stopped, and the next prompt resumes the same conversation.

**Clean up.** Click **Wrap up** on reader's and tutor's session bars. To remove a session for good, right-click
its row in the sidebar and choose **Remove…**.

## Cheat sheet

| Key | Does |
|---|---|
| ⌘⇧⏎ | send the block to the session |
| ⌘⏎ | run the block where the gutter says: SQL or the session |
| ⌥⏎ | run it as SQL |
| ⌘⇧. | interrupt the session's turn |
| ⌘. | stop the query |
| ⌃1 ⌃2 ⌃3 ⌃4 | Session, Approvals, Terminal, Results |
| ⏎ / D / S / L L | on a card: allow once / deny / for session / always (shell commands and web fetches) |
| ⌘E | focus the editor |
| ⌘T / ⌘W / ⌘⇧T | new panel / close / reopen the last closed panel |
| ⌘⇧K / ⌘⇧O | session settings / manage connections |
| ⌘⇧P | command palette |
| ⌘⇧/ | the table of every key |
| ⌘Q | quit |

## Where next

- [The workbench](workbench.md): every part and gesture of the window.
- [Claude Code in comando](claude-code.md): sessions, tools, approvals and the checkpoint in full.
- [The kit and the brain](kit-and-brain.md): how sessions get standing instructions, memory and `/reflect`.
- [Databases](databases.md): connections, results, plots and cdb.
