# Workbench

![The comando window and its eight regions: sidebar, panel tabs, corner, header and editor, side pane, lower panel, session bar and status bar](images/wb-window.svg)

## In one paragraph

The workbench is comando's window and the panels floated out of it, the one client from which you work with agents. It
is for you, at the keyboard while several sessions work at once. It keeps that work organised: each session has its
own panel, an editor to write to it and a transcript of what it does, and the sidebar groups the sessions by what each
asks of you. It keeps it predictable: what a session may not do alone becomes a card you answer here. And it keeps it
measurable: the session bar and the status bar show context, plan usage, an ETA per run, and who works and who waits.
Everything else gathers around that: the views a session opens, a terminal, Gradle runs, the kit and the brain as
folders, git changes. The same editor runs SQL too, a bonus described in [Databases](databases.md). This page is the
reference, feature by feature. The [tutorial](tutorial.md) is the guided walk. Keys are written as macOS writes them
([§2.3](#23-keys)).

1. [The window](#1-the-window)
2. [Running text](#2-running-text)
3. [The database](#3-the-database)
4. [Running an instance](#4-running-an-instance)
5. [Development tools](#5-development-tools)
6. [The Kit and Brain tabs](#6-the-kit-and-brain-tabs)
7. [Persistence](#7-persistence)

| Find it fast | Go to |
|---|---|
| Which key does what | [§2.3](#23-keys) |
| Answer a session that waits | [§1.6](#16-approvals) |
| Read the session bar | [§1.7](#17-the-session-bar-and-the-status-bar) |
| Put a panel in a window of its own | [§1.2](#12-panels) |
| What comes back after a restart | [§7.3](#73-after-a-restart) |

## 1. The window

The main window has eight regions. The numbers match the picture above. A floating window has four of them: 2, 4, 6
and 7 ([§1.2](#12-panels)).

| # | Region | Holds |
|---|---|---|
| 1 | Sidebar | three tabs: Sessions, Kit, Brain ([§1.4](#14-the-sidebar)) |
| 2 | Panel tabs | one tab per open panel ([§1.2](#12-panels)) |
| 3 | Corner | Stop refreshing plots, the machine's cdb, the theme button, New panel |
| 4 | Header and editor | the icons and the text of the panel in front, with a gutter that marks each block's target |
| 5 | Side pane | what sits beside the editor: the schema, Changes, Search, any tab you move there |
| 6 | Lower panel | Session, Approvals, Terminal, Results, then view tabs ([§1.5](#15-the-lower-panel-and-views)) |
| 7 | Session bar | the session of the panel in front ([§1.7](#17-the-session-bar-and-the-status-bar)) |
| 8 | Status bar | the notice, the plans' usage, the work running, the UTC clock |

You arrange the window; a session may arrange it too, and **Restore layout** undoes that
([why](adr/0024-the-window-belongs-to-the-user.md)).

### 1.1 One model for connections, sessions and folders

A connection, a session and a folder are **resources**: you configure each once and comando stores it. The sidebar
lists sessions and folders; the connection dialog lists connections (Help ▸ **Manage connections…**, ⌘⇧O). One
dialog edits connections and sessions. Folders have a window of their own
([§6](#6-the-kit-and-brain-tabs)).

| | Connection | Session | Folder |
|---|---|---|---|
| You set | name, host, port, database, user, password, production, TLS mode | name, folder, model, effort, checkpoint prompt, the conversation to continue | name, path, index file, names left out, icon, Trash, listing file, group |
| Live state | closed, opening, open, closing, failed | the same, plus turns, context, activity, branch, background tasks | none |
| Stored in | `connections.json` | `sessions.json` | `folders.json` |

The model chooses the engine. The session form's **Model** also offers `sol`, `astra` and `luna`, which run the
session on Codex ([Claude Code §1.8](claude-code.md#18-codex-sessions)). The Model menus and the palette offer the
models of the engine the session runs.

The dialog shows one resource: stored, new, or an unsaved copy. For connections a list sits left of the form: a picked
row fills the form, after asking about unsaved changes, and **Add**, **Clone** and **Remove** sit under it. In
a session's form a hint sits under each field, an ⓘ explains it, and the rare fields sit under "▸ More". A connection's
fields carry a hint where one helps. An empty choice shows the default it stands for.

- **A session's form** asks its name, then which conversation it continues and how Claude runs. A line above the form
  names the kit, brain and instance, and the permission mode the kit's `settings.json` sets. The form asks no
  permission mode: the kit holds it for every session ([why](adr/0007-default-permission-mode.md)).
- **Save** or ⏎ saves. A session's form then closes; the connection dialog stays open on what it saved. A form comando
  refuses stays open with the reason.
- **⌘⏎** saves, then binds a connection to the focused panel, or brings a session's own panel forward.
- **Connect**, **Start** and the Assign or Open button save a changed form first. **Test** tries the form as typed,
  without saving.
- **Esc** asks before it drops unsaved changes.

A session row's menu in the sidebar, and the connection dialog's list, edit, clone and remove a resource. Renaming
one renames every binding; a running session must stop first. Removing one in use asks **Stop and remove**,
**Disconnect and remove**, **Close and remove**, or **Leave it**. Why sessions are configured like connections:
[ADR](adr/0013-sessions-configured-like-connections.md).

### 1.2 Panels

A panel is a tab: a title, a text, and two bindings by name, a connection and a session. Either may be empty. Several
panels may share a connection.

| Kind of panel | What it is |
|---|---|
| A session's own panel | Every session has one, titled with its name. Rename or remove one and the other follows ([why](adr/0038-a-session-has-one-panel.md)). |
| A panel without a session | An editor for SQL and notes. The Sessions tab lists it under **Without a session**. |
| A document | A file opened with ⌘O, a link or a folder tab. You may attach it to a session; a selection run there goes to that session. |

| To | Do |
|---|---|
| Make a panel | ⌘T. It takes the focused panel's connection and no session. A title already taken gets a number. |
| Open a file | ⌘O, or a double click in a folder tab. A file already open comes forward. |
| Open a session | A double click on its row, or the session bar's chip. Its own panel comes forward. |
| Attach a document | The session chip's menu: "Attach to ‹session›", "Detach from ‹session›", "New session ‹title›…". |
| Rename | A double click on the tab, or **Rename panel…** in the palette. |
| Move | Drag the tab along the row; a line marks where it lands. The order is kept. |
| Go to | ⌘1–9, ⌘⇧] and ⌘⇧[. ⌘E puts the keyboard in the editor. |
| Close | ⌘W, for the view that has the keyboard, else for the focused panel. A panel of comando's own stays stored, closed. A document tab closes too. The last open panel stays. |
| Reopen | ⌘⇧T reopens the last of ten closed tabs, panels or documents. The Sessions tab reopens any closed panel. |
| Close many | The tab's right-click menu: Close, Close others, Close to the right, Close to the left. |
| Put it on the right | The tab's menu: **Move to the right side**, and there **Move to the main tabs** ([why](adr/0141-the-right-side-is-a-partition-of-the-workspace.md)). |

A close from the tab's menu asks nothing. A tab that waits for you stays open. So does a tab whose shell runs a program.
One notice counts what closed and what stayed. ⌘W asks first when the panel's shell runs a job in the foreground.

**Closing returns to where you came from.** Each panel and view remembers where you were before you arrived. Closing
it returns there, with the keyboard ([why](adr/0112-closing-gives-the-keyboard-back.md)).

**The header** holds icons at its right. Each tooltip says what a click does.

| Icon | Does |
|---|---|
| Database, with the connection's name | The icon connects or disconnects: grey closed, blue open, amber opening or closing, red failed. The name binds another connection or unbinds. |
| Browser | Opens an HTML file's page in the desktop's browser. |
| Outline | Lists the headings at the panel's right. A double click or ⏎ goes to one. |
| Preview or Edit | Renders a Markdown file, or returns to its text (⌘⇧M). |
| Run, Stop | As ⌘⏎ and ⌘. |
| Locate | Selects the panel's file in its folder tab, else its session in the Sessions tab. |
| Clear | Empties the panel's own text. One ⌘Z brings it back. |

A production connection frames the panel in red.

**The tab icon** shows the first state that applies.

| Icon | Means |
|---|---|
| Question mark | A request waits for your answer. |
| Red mark | The last turn or query failed, or the session died, while you looked elsewhere. |
| Green check | A turn or query finished while you looked elsewhere. |
| Spinner | A turn or query runs. |
| Hourglass | Background work the session started has not ended. |
| The session's state icon, or a file | Nothing above applies. |

The question mark holds until you answer; the red mark and the check hold until you look. A waiting request or a
failure bounces the Dock while the window is not active. Resting the pointer on a tab shows the panel's card
([§1.4](#14-the-sidebar)).

**Documents.** How a file shows depends on its kind. A file edited outside comando reloads into its panel
([§7.4](#74-panel-files)).

| A file | How it shows |
|---|---|
| Markdown | Rendered, with its pictures (PNG, JPEG, GIF or SVG on this machine), its code blocks in the theme's colours and its front matter as a table. Mermaid diagrams draw when `mmdc` is installed. ⌘⇧M switches to its text and back. |
| HTML | Rendered as a page ([record 190](adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md)), or as text where there is no display. ⌘⇧M switches to its text and back. A page with no style sheet of its own takes the theme's colours. The session of its panel reads it with the page tools ([Claude Code](claude-code.md)). |
| MP4 video (`.mp4`, `.m4v`) | Plays in a tab of the lower panel, with play/pause, a seek bar and its time ([record 196](adr/0196-mp4-videos-play-in-the-side-pane-through-javafx-media.md)). |
| `.log` | Read-only. The view follows the end as the file grows. |

**Scripts in an HTML page** run only when comando's own work made or keeps it: in a folder the Kit or Brain tab
lists, a session's working directory, or Claude Code's temporary folder.

**A video's tab** stays whichever panel has the keyboard. A click on the picture or the space bar plays or pauses.
Several videos can be open: the one started last plays and the others pause. A video keeps playing behind another tab
or panel, and stops when its tab closes. At its end it goes back to the start. A video the platform cannot decode says
why.

**Links** are followed at a double click, wherever text shows: a page, a panel, the transcript and its cards.

| Link | Opens |
|---|---|
| A web address | the desktop's browser |
| An HTML page | that page rendered in a panel |
| Any other file | that file in a panel, or the panel that has it |
| `[[name]]` | the note of that name, searched in the document's git repository, else its folder |
| `#heading` | that heading at the top of the view, in this document or the other one |

**Each panel keeps its lower area.** The lower divider and the lower tab are each panel's own, and come back with it
([why](adr/0160-each-panel-keeps-its-lower-tab.md)). A file opened to read takes the whole height; ⌃1–⌃4 bring the
lower area back for it.

**Panels in windows of their own** ([why](adr/0205-panels-float-in-windows-of-their-own.md)). A session's panel or a
document floats in its own window, with its tabs, its lower panel and its session bar. The sidebar, the status bar and
the menus stay in the main window. No window stays above another. The main window's **Window** menu lists the
floating ones; on a Mac, ⌘\` moves between all of them.

| To | Do |
|---|---|
| Float a panel | **Float in a new window**, in its tab's menu, its session's or its file's. The last panel of the main tabs stays. |
| Open one that is closed in a window of its own | **Open in a new window**, in the session's or the file's menu. |
| Bring it back | **Return to main window**, in the same menus. The window's other tabs stay. |
| Follow a link | It opens in a new tab of the same window. A file already open comes forward where it is. |
| Close | A tab closes its panel, and the last one the window. Closing the window closes all its panels, and asks first when a shell runs a program. The sessions carry on. |

A panel closed in a floating window opens again in the main one, and so does every panel after a restart.

**What only the main window does.** The keys work in a floating window, but these act in the main one and bring it
forward: ⌘T, ⌘⇧T, ⌘1–9, ⌘K, ⌘⇧F, ⌘⇧E, ⌘⇧/, a plot, and **Keep in a tab**. ⌘B and ⌘\ show and hide the main window's
sidebar and side pane, and leave the floating window in front. Views placed by agents show in the main window too.
**Transcript above the prompt** ([§1.5](#15-the-lower-panel-and-views)) applies there only.

### 1.3 Themes

A theme is a ground and the tint made for it. Everything follows it: panels, editors, the terminal, diffs, plots and
rendered Markdown. Fourteen ship with comando. Your choice is kept.

| Dark | Its light twin |
|---|---|
| Graphite and gold (the default) | Paper and ochre |
| Espresso and champagne | Cream and champagne bronze |
| Aubergine and yellow gold | Lilac and deep gold |
| Midnight and electric blue | Ice and navy |
| Evergreen and tropical forest | Mint and forest |
| Slate and silver | Fog and slate |
| Console amber, Console cyan | none |

A built-in theme's `id`, which a theme of your own may name as its `twin`, is not its label. The dark ones are
`graphite_gold`, `espresso_champagne`, `aubergine_gold`, `midnight_blue`, `evergreen_forest`, `slate_silver`,
`console_amber` and `console_cyan`; the light ones `paper_ochre`, `cream_bronze`, `lilac_gold`, `ice_navy`,
`mint_forest` and `fog_slate`.

- **The chooser.** The theme button is the gilded square left of New panel. A click opens a Dark | Light switch over
  a grid of cards, each theme drawn small in its own colours. A click or ⏎ applies a card and leaves the chooser open.
  D and L switch to the twin. The arrows move. Esc closes. The palette lists every theme too.
- **The console style.** The two Console themes draw the window as an instrument console: square corners, corner
  brackets round each region, condensed capitals, and gauges for plan usage and context
  ([why](adr/0151-a-theme-has-a-style-the-console.md)). The figures stay in the tooltips.
- **Icons.** comando draws one set of icons under every theme. A theme recolours their gold to its tint; attention's
  amber stays.
- **The fade.** A chosen theme fades in over the one before for half a second.

**Your own theme** is a JSON file in `themes/` of the data root (Help ▸ **Reveal comando folder** opens the root).
comando reads the folder at start. The built-in themes are files of the same shape
([why](adr/0126-themes-are-json-files.md)).

```json
{
  "id": "ink_rose",
  "label": "Ink and rose",
  "description": "Pale rose on violet ink: soft and warm, medium arousal.",
  "mode": "dark",
  "ground": {"label": "Ink", "color": "#14101A"},
  "tint": {"label": "Rose", "highlight": "#FFE3EC", "body": "#F2A7C0", "shade": "#B5627F"}
}
```

| Field | Means |
|---|---|
| `id` | Lower case letters, digits and underscores, at most 40 characters. It names the theme's command (`theme.ink_rose`) and keeps your choice. |
| `label` | The name in the chooser and the palette. |
| `description` | Optional, at most 140 characters: what the colours do to the mind. Shown in tooltips. |
| `mode` | Optional: `dark` (the default), or `light` for a pale ground under dark text. |
| `twin` | Optional: the id of the theme of the other mode it pairs with. |
| `style` | Optional: `plain` (the default) or `console`. |
| `ground` | The background of every panel. Its `label` is optional. |
| `tint` | The accent in three steps: `highlight` stands out most, then `body`, then `shade`. Its `label` is optional. |

comando leaves out a file that is not valid, repeats an id, or would be hard to read. The status bar names the file
and the reason.

> **Learn: contrast ratio.** Text is easy to read when it is much brighter or much darker than what lies behind it.
> A contrast ratio puts a number on that: 1:1 is the same colour twice, 21:1 is black on white. Below about 4.5:1,
> small text tires the eye. A ratio is computed from the two colours alone, so a program can check it. comando
> checks each theme at load: the tint's body must read above 7.5:1 on the ground and its shade above 4:1, and text,
> code and terminal colours have floors of their own. A theme that misses one is left out.

### 1.4 The sidebar

![The Sessions tab of the sidebar: rows grouped by what each session asks of you, the marks on a row, and the panels without a session](images/wb-sidebar.svg)

Three tabs sit in one row, each an icon named by its tooltip. A right click on a tab opens its menu. ⌘B, or the `⋯`
button, hides the sidebar to a rail of icons; an icon there shows the sidebar at that tab. No list has a bar of
buttons: each row's menu holds its actions.

| Tab | Shows | Its menu |
|---|---|---|
| Sessions | every session, grouped by what it asks of you; panels without a session | New session…, Import stored conversations…, Sort, New panel, Reopen closed panel |
| Kit, Brain | folder trees ([§6](#6-the-kit-and-brain-tabs)) | the folders window; **Configure kit jobs** on Kit |

**A session row** is one line: a state icon and the name.

| Part | Reads |
|---|---|
| Icon | The engine's mark: running, Claude's is orange and Codex's indigo; grey stopped, faint starting or stopping, red failed. It spins while the session works. A click starts or stops the session. |
| Name | Dimmed while its own panel is closed. In the accent colour while one of its panels has the focus. |
| ↑ (gold) | The session runs an older Claude Code, or Codex, than another running session on the same engine. Start it again to use the newer. |
| Context (purple) | Its checkpoint is due. |
| ⚑ and a count | Approvals wait. |
| ⓘ | A click shows the session's card. |

A double click opens the session's panel; on a To read row it opens at the last turn's report.

**The groups** sort the sessions by what each asks of you, the first that applies
([why](adr/0136-finished-work-waits-to-be-read.md)):

| Group | The session |
|---|---|
| Needs you | has a request waiting |
| Working | runs a turn or background work |
| To read | finished work you have not looked at |
| Idle | the rest |

A session goes under To read when a turn ends, fails or stops while you look elsewhere. Focusing its panel, or a new
turn, clears the mark. The mark outlasts a restart. Inside a group, rows list running first, then by name. A drag
orders them by hand until **Sort** in the tab's menu.

**The card** lists what comando knows of the session: state, model and effort, context, folder and branch, the
repository it writes to, its ticket, its conversation and the version of its Claude Code or Codex. Then come its
sub-agents (a double click opens one as a tab in the lower panel), a short summary that Haiku writes, and the Linear
tickets the panel names. While a card is open, the pointer on another row shows that row's card.

**The row's menu:**

| Item | Does |
|---|---|
| Open in a panel | Brings the session's own panel forward. |
| Open in a new window, Float in a new window, Return to main window, Close panel | Those that fit where the session's panel is ([§1.2](#12-panels)). |
| Start, Stop | Starts or stops the process. |
| Interrupt the turn | As ⌘⇧. |
| Start a new conversation | Starts a stopped session at once, on a new conversation. The old one stays importable. A running session is left as it is. |
| Reflect, Compact the conversation, Clear the conversation | As the same buttons of the session bar ([§1.7](#17-the-session-bar-and-the-status-bar)). |
| Rewrite ‹panel› as a document | Sends the panel's text to the session, which rewrites it as Markdown in place. |
| Model ▸, Effort ▸ | Saves the choice. A running session takes it at once. |
| Copy details | As ⌘C on the row: name, path, branch, conversation id, status, context, model, effort, version. |
| Edit…, Clone…, Remove… | The dialog; a copy that forks the conversation; removal with its own panel. |

Select several rows with ⇧-click or ⌘-click. One menu then acts on all of them: Open in a panel, Start, Stop, Start
a new conversation, Model, Effort. Each item skips the sessions it does not apply to.

**Without a session** lists comando's own panels that no session has: ● open, ○ closed, with title, connection and
file. A double click opens one. Its menu: Open (or Bring forward), Rename…, New session ‹title›…, Remove….

**Connections** have no tab ([why](adr/0201-connections-are-managed-in-a-dialog.md)): Help ▸ **Manage connections…**
(⌘⇧O) opens their dialog ([Databases §1](databases.md#1-how-comando-reaches-a-database)).

### 1.5 The lower panel and views

Each window's lower panel follows its tab in front. Four tabs are always there; view tabs follow them.

| Tab | Key | Shows |
|---|---|---|
| Session | ⌃1 | the transcript of the session of the panel in front |
| Approvals | ⌃2 | every session's requests ([§1.6](#16-approvals)) |
| Terminal | ⌃3 | the shell of the panel in front ([§5.1](#51-terminal)) |
| Results | ⌃4 | the last SQL run of the panel in front ([Databases](databases.md#3-results)) |

⌃Tab and ⌃⇧Tab go to the next and the previous tab. ⌘⇧W closes the view in front. A request selects Approvals on
the panel in front and on the asking session's panels, nowhere else.

**The Session tab** holds the whole conversation. It follows the end until you scroll; "↓ Latest" returns there.
A finished turn reads as its report. The steps before it fold under one row, such as "44 tools · 6 min"; a click
opens the row ([why](adr/0137-a-turn-reads-as-its-report.md)). Home, End, ⌥↑, ⌥↓, PgUp and PgDn move through it
([§2.3](#23-keys)). **Clear the Session tab** empties it once the turn has ended; the conversation goes on.

**A view** is a tab that shows one thing. You open some; a session opens others with its tools
([Claude Code](claude-code.md)).

| View | Shows |
|---|---|
| Table | rows: a kept result, or rows a session shows |
| Plot | series over shared axes ([Databases](databases.md#3-results)) |
| Diff | two versions of a text |
| Markdown | a rendered page: a help sheet, a `.md` file, a page a session shows |
| Text | a text or file, read-only, at a line |
| Video | an MP4 video, with play/pause, a seek bar and its time |
| Tree | a labelled tree: the schema, test results |
| Changes | uncommitted changes ([§6.1](#61-changes)) |
| Search | Find in files ([§1.9](#19-find)) |
| Deliverables | **Files written by the session**: each file the focused session wrote, gold until you open it |
| Console | a Gradle run's output ([§5.2](#52-gradle-runs)) |
| Agent | a sub-agent's conversation as a tab of its own |

A view lives in the lower panel or on the right side. Its tab carries a pin and a close button; a right click offers
**Move to the lower panel** or **Move to the right side**, whichever it is not in. A new view replaces an earlier one
of the same title. A pinned view stays: Claude does not replace it. ⌘\ shows and hides the side pane. ⌘⇧C copies a
view's content, and ⌘⇧S exports it. ⌘=, ⌘- and ⌘0 zoom the component that has the keyboard.

A Markdown or Text view read from a file follows that file: within a second of a change it shows the new text at the
same scroll position, pinned or not. If the file is deleted, the view keeps what it last read. Opening the same file
at a line goes to that line.

**Transcript above the prompt** (palette, off by default) puts the main window's lower area above its panels while a
session's panel is in front. **Transcript below the prompt** puts it back.

### 1.6 Approvals

![An approval card in the Approvals tab: its buttons, the keys on a card, and the green answer for each kind of card](images/wb-approval.svg)

A session asks before it does what its permissions do not cover. The request is a card in the Approvals tab, and the
session waits. The tab lists the cards of **This session** first, then **Other sessions**. Empty, it reads "No
approvals waiting. Permission requests from every session arrive here."

| Card | Asks | Buttons |
|---|---|---|
| Tool | to run a tool | Allow once ⏎, For session S, Always L, Deny D |
| Question | you to choose or answer | Answer ⏎, Skip, Other answer |
| Plan | you to approve a plan | Approve plan ⏎; Approve, auto-accept edits; Keep planning |
| SQL write | to run SQL that writes | Run ⏎, Deny D |
| Connection, Terminal | to change a connection, or to type into a terminal | Allow ⏎, Deny D |

| Key on a card | Does |
|---|---|
| ⏎ or A | the green answer |
| D or Esc | deny (Esc first cancels a pending Always) |
| S | allow for the session (a tool card) |
| L, then L within 3 s | allow always: adds a rule to the project's `.claude/settings.local.json` |
| ↑ ↓ | the card above, below |

A tool card has a note field. ⏎ there denies with the note once it holds text, and ⌘⏎ does too. In "Other answer", ⏎
is a new line and only the **Answer** button sends. Esc in a field returns to the card.

Which actions need a card, and how rules are stored, is in [Claude Code](claude-code.md).

> **Learn: a human in the loop.** A program that acts by itself is fast, and its mistakes are fast too. A human in
> the loop means the program stops at the risky steps and asks a person first. The trick is choosing the steps. Ask
> too often and people click yes without reading. Ask too rarely and a mistake slips by. comando asks only for what
> a session's permissions do not already cover, shows exactly what would run, and makes the safe answer one key.

### 1.7 The session bar and the status bar

![The session bar and the status bar, part by part](images/wb-bars.svg)

**The session bar** shows the session of the panel in front, in each window. A panel without one
shows only the chip, "no session ▾".

| Part | Shows | A click |
|---|---|---|
| Chip | the state icon, the name, ⎇ the branch | opens the chip's menu ([§1.2](#12-panels)) |
| Plug | green while running | starts or stops the session |
| Fresh start | once the session has a conversation; greyed out while it runs | starts the session at once, on a new conversation |
| ETA | UTC start ▸ UTC delivery estimate ▸ elapsed time | hover for the card of the run |
| Model, effort | what the session runs at | a menu that changes it now and keeps it |
| Context | tokens in use and their share of the window, "ctx 412k (41%)" | none |
| Reflect | purple as the checkpoint nears | sends the session's checkpoint prompt (`/reflect` by default) |
| Compact | | sends `/compact` |
| Clear | | sends `/clear`: a new conversation, the old one importable |
| Wrap up | | empties the panel's text and sends `/clear`; once that has taken, stops the session and closes the panel. If the clear fails, nothing is stopped |

The ETA reads like "Started 16:02 UTC ▸ ETA 16:30 UTC ▸ Elapsed 12 min 05 s". The delivery time moves when the session
revises its estimate. Without a declared task, the estimate uses the median of the session's last 20 turns and shows
a ~. A timebox shows its end as "Due" when it has no estimate or the run has finished. A running task past the displayed
time turns gold, and the card says by how much. An idle session shows its last run, muted
([why](adr/0159-a-utc-clock-and-session-etas.md)).

A stopped session starts to run any of the four buttons. Reflect blinks from two points below the checkpoint threshold,
and the context turns purple at it. While a checkpoint runs, the ETA is purple and only the plug works. What a
checkpoint does, and its threshold, are in [Claude Code §2](claude-code.md#2-the-checkpoint).

**The status bar**, in the main window, covers every session.

| Part | Shows | A click |
|---|---|---|
| Notice | the latest notice | goes to what it is about; a right click lists recent notices |
| Plan usage | each plan's session and week windows, with reset times in UTC | none; the tooltip gives the dates |
| Work running | "2 sessions working", "1 to read", and in gold "1 waiting for approval" | lists who needs you, who works, what waits; a line goes to its panel |
| Clock | the time in UTC. Other times are UTC too and say so; only a job's start time is local, and it says so | none; the tooltip gives local time |

### 1.8 The command palette and the menus

**The palette** (⌘⇧P) lists every command that can run now. Type to filter: a name that starts with your text ranks
first, then a word that starts with it, then a name that contains it. The arrows move, ⏎ or a double click runs, Esc
or a click elsewhere closes. Commands sit under areas: Panels, Run, Session, Connection, Results, Edit, Find, Files,
Kit, Window, comando, Theme and Help. Every command and its key is in [§2.3](#23-keys).

**The menu bar** has four menus: Edit, Find, Window and Help. The Window menu only lists the floating windows, and is
greyed out while there are none; the commands of the palette's Window area are not in it. Help holds Command palette
(⌘⇧P), Manage connections… (⌘⇧O), Tutorial, Keyboard shortcuts (⌘⇧/), Markdown sheet, Show the log, Show cdb's log and Reveal comando folder.

**The corner** has two buttons left of the theme button: Stop refreshing plots, and the machine's cdb
([Databases](databases.md#5-the-machines-cdb)). Each shows what a click does, and is off when it cannot run.

A session reaches the same commands through its tools: an agent has every action you have
([why](adr/0121-an-agent-has-every-action-the-user-has.md)).

### 1.9 Find

**Find in a view** (⌘F) searches what has the keyboard: an editor, the grid, the transcript. ⌘G and ⌘⇧G step
through the matches. In the transcript it counts over the whole conversation and opens the folded rows that hold a
match.

**Find in files** (⌘⇧F) opens the Search view in the side pane; pressed again there, it closes it. It looks through
the folders of the Kit and Brain tabs and through the stored conversations
([why](adr/0139-one-window-finds-in-files-and-conversations.md)).

- The field starts with your selection when it is one line, else with the last search.
- Two check boxes, Files and Conversations, say where to look.
- A search starts 200 ms after your last keystroke. ASCII letters match in either case.
- Hits show by where they are: each folder with its count, each file, then each hit with its headings and line.
  Conversations come last. A search stops at 1,000 hits and says so.
- ↓ or ⏎ in the field moves to the first hit. The selected hit shows in the **preview tab**: one tab, its title in
  italics, reused for each hit. ⏎, a double click or an edit keeps the tab.
- F7 and ⇧F7 go to the next and the previous hit.
- A conversation's hit opens in the session that holds it, or in the Import dialog when none does.
- **Show in the sidebar** reveals the hit's file in its folder tab.

Nothing is indexed and nothing is saved. A binary file is passed over.

## 2. Running text

![How a block of text becomes SQL for the connection or a prompt for the session, the four keys that run it and the one that stops it](images/wb-run.svg)

One editor holds prompts and SQL. A prompt goes to the panel's session; SQL goes to the panel's connection
([Databases](databases.md)). A prompt starts a stopped session, and running SQL opens a closed connection.

### 2.1 What runs

The selection runs, when there is one. Else the block under the caret runs: a run of lines between blank lines. On a
blank line, the nearest block above runs. Several SQL statements in one block run in one call: Results shows the
first result, and a warning says how many ran. The block that ran stays tinted until your next edit.

### 2.2 SQL or prompt

The classifier decides, by the first rule that fits:

1. A first line `-- @sql` or `-- @claude` decides, and is removed.
2. A leading `/` and a letter is a Claude command (`/compact`, a skill): a prompt.
3. A block of comments only has nothing to run. ⌘⏎ says "Nothing to run".
4. A leading SQL keyword, followed by the shape that keyword takes, is SQL. An English function word outside quotes,
   or a closing `?` or `.`, makes it a prompt instead.
5. Anything else is a prompt.

The keywords are `SELECT`, `WITH`, `INSERT`, `UPDATE`, `DELETE`, `CREATE`, `ALTER`, `DROP`, `TRUNCATE`, `EXPLAIN`,
`SHOW`, `COPY`, `VACUUM`, `REINDEX`, `SET`, `CANCEL`, `BACKUP`, `CHECKPOINT`, `SNAPSHOT`, `DECLARE`, `BEGIN`,
`COMMIT` and `ROLLBACK`. So "update the README" and "show me the log" are prompts. The gutter shows each block's
target, a database or a Claude icon, shortly after you stop typing. ⌥⏎ forces SQL when the classifier misses a
statement.

> **Learn: a classifier.** A classifier is a rule that puts things into bins. A spam filter is one: each mail goes
> to "inbox" or "junk". A good classifier is right almost always, and tells you its answer before it matters. It
> also lets you overrule it, because no rule is right every time. comando's classifier has two bins, SQL and
> prompt. It shows its answer in the gutter before you run, and two keys overrule it.

### 2.3 Keys

The keys that run text ([why these](adr/0003-keys-for-running-text.md)):

| Key | Runs | As |
|---|---|---|
| ⌘⏎ | selection or block | classified |
| ⌘⇧⏎ | selection or block | a prompt |
| ⌥⏎ | selection or block | SQL |
| ⌃⏎ | selection or line | typed into the panel's terminal |
| ⌘. | | stops the panel's SQL run, else interrupts the session's turn |
| ⌘⇧. | | interrupts the session's turn |

Every other key, by the palette's area. A command of the Find or Help menu sits under its menu:

| Area or menu | Key | Command |
|---|---|---|
| Panels | ⌘T, ⌘O, ⌘S, ⌘W | New panel, Open file…, Save, Close |
| | ⌘⇧T | Reopen closed panel |
| | ⌘⇧] ⌘⇧[, ⌘1–9 | Next and Previous panel, Go to panel 1–9 |
| | ⌘⇧M, ⌘E | Edit / Preview Markdown, Focus the editor |
| Edit | ⌘Z, ⌘⇧Z | Undo, Redo; Cut, Copy, Paste and Select all keep their usual keys |
| | ⌘⇧C | Copy view content |
| | ⌃Space or ⌥Esc | Complete SQL |
| Find | ⌘F, ⌘G, ⌘⇧G | Find…, Find next, Find previous |
| | ⌘⇧F, F7, ⇧F7 | Find in files…, Next hit, Previous hit |
| Run | ⌥⌘G | Run Gradle tasks… |
| Session | ⌘⇧K | Session settings… |
| | Home, End | the first block; the latest block, following the end |
| | ⌥↑ ⌥↓, PgUp PgDn | the previous and next prompt; a page up and down |
| Connection | ⌘⇧E | Explore the schema |
| Results | ⌘J, ⌘⇧J | Plot; Plot, refreshing… |
| | ⌘⇧R, ⌘⇧I | Keep in a tab, Attach to the editor |
| Window | ⌘B, ⌘\ | Sidebar, Side pane |
| | ⌘K, ⌘⇧S | Uncommitted changes, Export view… |
| | ⌃1–⌃4 (also ⌘⌥1–4) | Session, Approvals, Terminal, Results |
| | ⌃Tab, ⌃⇧Tab, ⌘⇧W | Next tab, Previous tab, Close the view in front |
| | ⌘=, ⌘-, ⌘0 | Zoom in, Zoom out, Reset zoom |
| Help | ⌘⇧P, ⌘⇧O, ⌘⇧/ | Command palette, Manage connections…, Keyboard shortcuts |

Commands without a key, reached from the palette or a menu:

| Area or menu | Commands |
|---|---|
| Panels | Rename panel… |
| Run | Start the shell, Stop the shell, Restart the shell |
| Session | Start or stop the session; Clear the Session tab; Reflect; Compact the conversation; Clear the conversation; Wrap up; Start a new conversation; Rewrite the panel as a document; Copy the session's details; Clone the session…; Remove the session…; Checkpoint threshold…; Open a session…; Import conversations…; Model (`fable`, `opus`, `sonnet`, `haiku`, or a Codex session's `sol`, `astra`, `luna`); Effort (`low`, `medium`, `high`, `xhigh`, `max`) |
| Connection | Connect or disconnect; Bind a connection…; Test the connection; Copy the connection's details; Clone the connection…; Remove the connection…; Start the machine's cdb; Stop the machine's cdb |
| Results | Stop refreshing plots |
| Files | Configure Sidebar folders (the folders window); Configure kit jobs |
| Kit | Upgrade the kit…; Back up the brain; Back up the kit; Repair comando-kit.json… |
| Window | Files (a folder tab, with the keyboard in its filter); Files written by the session; Restore layout; Transcript above the prompt, Transcript below the prompt; Recent notices |
| Help | Tutorial; Markdown sheet; Show the log; Show cdb's log; Reveal comando folder |
| comando | About comando; Quit comando |
| Theme | one command per theme |

The four keys that run text act while the keyboard is in a panel's editor. ⌘. and ⌘⇧. act wherever the keyboard is,
while there is something to stop. The transcript's keys act when the component with the keyboard does not take the
key itself.

**Other desktops.** Each key is the same with Ctrl for ⌘: ⌘⇧P is Ctrl+Shift+P. Two differ, since Ctrl would clash:
the lower tabs are Alt+1–4, and ⌃⏎ is Ctrl+Alt+⏎. Quit is Ctrl+Q. In a terminal, Ctrl with a
letter goes to the shell, so Ctrl+T or Ctrl+W reaches comando only from elsewhere. The palette and the shortcuts
table name your desktop's own keys ([why](adr/0065-keys-on-desktops-other-than-macos.md)).

### 2.4 Where things land

| What ran | Lands in |
|---|---|
| SQL | the Results tab. An error is selectable text; a position the database names is underlined in the block. |
| A prompt | the Session tab, where the turn streams. |
| A line for the shell | the Terminal tab. |

**Attach to the editor** (⌘⇧I) appends what the last run produced as a block: the selected rows (up to 500), else the
first 50, else the error. Type a question on the next line and ⌘⏎ sends rows and question together. A query of 10 s
or more ends with a desktop notification while the window is not active.

## 3. The database

Connections, results, plots, the schema explorer and the machine's cdb have a page of their own:
[Databases](databases.md).

## 4. Running an instance

Several copies of comando can run at once, each on its own data root; a second start on the same one refuses. They
may share a kit and its brain, or each have its own. [§7.1](#71-the-data-root) shows how to choose the data root and
the kit.

## 5. Development tools

Each panel has a terminal, and comando runs a project's Gradle tasks and shows their tests.

### 5.1 Terminal

Each panel has a terminal of its own, for the shell work that remains
([why](adr/0005-a-terminal-for-residual-shell-work.md)). ⌃3 shows it. The shell starts the first time you show the
tab: `$SHELL -l`, else `/bin/zsh`, else `/bin/sh`, in the session's folder, else your home. It sets
`TERM=xterm-256color` and `TERM_PROGRAM=comando`.

- **⌃⏎** in the editor types the selection or line into the terminal and presses Enter. It waits for a starting
  shell to go quiet, at most 3 s.
- **Start the shell**, **Stop the shell** and **Restart the shell** (palette) act on the focused panel's shell. An
  exited shell offers a restart bar.
- **In the terminal**, Ctrl with a letter goes to the shell. On a Mac comando's ⌘ keys still work there, but
  for ⌘K, the terminal's own Clear Buffer. On other desktops its keys with Shift, Alt or a digit still work there.
- **Agents** reach a panel's terminal with the `terminal_*` tools. What an agent types waits for your Allow on a
  Terminal card, unless `agents.json` grants that agent `"terminal"` ([why](adr/0148-agents-drive-a-panel-terminal.md)).

> **Learn: a pseudo-terminal.** Long ago a terminal was a machine: a keyboard and a printer on a wire to a
> computer. Programs such as shells still expect that machine. They ask how wide it is and send it codes for
> colour and cursor moves. A pseudo-terminal is a pretend machine made by the operating system. One end looks like
> the old device to the shell. The other end is a pipe a program reads and writes. comando holds that other end.
> It draws what the shell sends, and types what you, or ⌃⏎, give it.

### 5.2 Gradle runs

⌥⌘G asks for tasks, offering the last ones used (`build` the first time). It runs them in the build of the focused
panel's session: the nearest folder at or above its working folder with an executable `gradlew`.

| Aspect | Rule |
|---|---|
| Command | `gradle-serial <root> <tasks>` when an executable `gradle-serial` is on comando's `PATH`, else `<root>/gradlew --console=plain <tasks>`. `gradle-serial` is an optional program of your own that wraps Gradle; comando ships none. No setting chooses between the two ([why](adr/0062-gradle-runs-by-convention.md)). |
| Output | A Console view, filled as output arrives. Past 4 Mi characters the rest is held back, and the last 64 Ki characters show at the end. |
| Again | The same command replaces an unpinned view and stops the old run. |
| Stop | SIGTERM to the process tree, SIGKILL 2 s later. |
| Tests | The JUnit XML the run wrote becomes a tree, failures first. A failure links to its source line. **Send failures to Claude** sends messages and stacks to the panel's session. |
| Long runs | A run of 10 s or more ends with a desktop notification while the window is not active. |

## 6. The Kit and Brain tabs

![From a folder tab to the Uncommitted changes view to the side-by-side comparison with HEAD](images/wb-files.svg)

Two sidebar tabs show the folders your sessions work from: the kit, and the brain with its scratchpad
([why](adr/0152-the-files-tab-splits-into-kit-brain-scratchpad.md),
[why two](adr/0200-the-scratchpad-joins-the-brain-tab.md)). What a kit and a brain are is in
[The kit and the brain](kit-and-brain.md). The tabs are navigators, not a browser of code repositories. A tab shows
and opens; it writes nothing but the Trash of a deletable folder.

**Which tab.** `folders.json` lists the folders. The Brain tab holds the folders of the group `Brain` and those
whose icon is `scratchpad`: the BRAIN row first, then the SCRATCHPAD row. The Kit tab holds every other folder.
Without a kit and without `folders.json`, the Kit tab shows one folder: Claude Code's own, opening `CLAUDE.md`.

**The tree.**

| Aspect | Rule |
|---|---|
| Top rows | One per group, in capitals (KIT; BRAIN, then SCRATCHPAD), with its repository's short commit. KIT's also names a newer kit release. |
| Order | The index file first. Then folders, date-named folders (`yyyy-MM-dd`) oldest first, then files, by name. |
| Left out | Hidden entries, `node_modules`, `build`, `target`, `__pycache__`, `out`, the folder's own exclusions, and what git ignores. |
| Links | A link to a folder is listed, not followed. |
| Bounds | 12 levels and 20,000 entries per tree, of at most 80,000 looked at; past a bound the folder ends with `…`. |
| Unreadable | A folder that cannot be read says so on its row; the rest of the tree shows. |
| Sync | Open rows are read every 5 s while their tab shows and comando is active. |
| Filter | The field under the tree finds entries by name across the tab's folders. Esc returns to the tree as left. |

**Clicks and menus.**

| On | A double click | The menu |
|---|---|---|
| A file | opens it in a panel (⏎ too) | Open in a panel; the window items of its panel ([§1.2](#12-panels)); Edit in a panel; Compare with HEAD when it changed; Move to the Trash in a deletable folder |
| A folder | nothing beyond open or close | Open ‹index file› on a listed folder's own row; Move to the Trash on a subfolder of a deletable folder |
| **Jobs**, on Kit | opens the Kit jobs window | Configure kit jobs; Apply pending changes, when there are any ([Kit §7](kit.md#7-scheduled-jobs)) |
| A top row | shows its changes ([§6.1](#61-changes)) | Show changes in it; **Back up the brain** on BRAIN; **Back up the kit** and **Upgrade the kit…** on KIT |

A text file of at most 2 MB opens in a panel. A larger one, to 4 MB, or a binary one shows in the side pane.

**A generated index.** With a kit, opening the `INDEX.md` of the brain's `SCRATCHPAD` folder, or of its newest dated
folder when it has any, first runs the kit's `tools/task-index/task-index snapshot`, for at most 10 s, then shows the
file it wrote. That tool is an optional program of your own; comando ships none. It gets the kit as
`CLAUDE_CONFIG_DIR` and the brain as `COMANDO_BRAIN`. Without the tool, or when it fails or runs past its time, the
file opens as it is and a notice says why.

**Git's marks** follow a name; the name keeps its colour, and only a file in conflict is red.

| Mark | Means | Clears when |
|---|---|---|
| ↗ | The file differs from `HEAD`. Every folder on the way down to it carries the mark too. | a commit or a roll back |
| • | A new, untracked file you have not opened. Its folders carry the mark too, and so does a folder git does not track, with everything inside it. | you open the file, or it is added |

Hovering a repository's top folder says its branch and what it holds uncommitted, by kind.

**The Trash.** In a deletable folder, a file's or subfolder's menu moves the selection to the desktop's Trash, after
one question. Nothing is deleted for good. With a listing file set, the entry's own lines leave that file too. The
comparison window drops its edits of what goes, and the move waits for its save, as in
[the comparison window](#61-changes).

**The folders window**, titled Sidebar folders, opens from each tab's menu and from the palette. Entries are on the
left (+ adds, − removes, ↑ ↓ move); the selected one's fields are on the right. Each field is checked as you type, and
a line under the form says why one fails. A folder must lie inside the kit's root or the brain's folder. **Save**
writes `folders.json` once and creates an index file a folder names but lacks. comando also reads the file again when
it changes outside.

### 6.1 Changes

The Changes view, titled **Uncommitted changes**, lists what the folders' repositories hold that their last commits
do not. It only reads; it never commits ([why](adr/0068-git-changes-and-a-side-by-side-diff.md)).

- **⌘K** opens it on every folder's repository, and closes it again. A top row's double click shows that folder
  alone.
- **Rows.** One row per repository, with its branch and count. Then up to three groups, by folder: Changed
  (modified, added, renamed, copied, in conflict), Untracked and Removed. At most 2,000 changes per repository.
- **Reading.** The view runs `git status` every 5 s while open. A repository that cannot be read says why.

**Comparing.** A double click or ⏎ on a file, or **Compare with HEAD**, opens it side by side with its `HEAD`
version in one floating window, reused for every file.

| In the comparison | Does |
|---|---|
| Colours | Lost lines are red, gained lines green, changed words marked. A band joins each difference across. |
| F7, ⇧F7 | In the window: the next and the previous difference. In the view: the next and the previous file. |
| Scrolling | One side scrolls the other to the matching line. |
| The working tree's side | An editor. ⌘Z and ⌘⇧Z walk its edits. It saves every second, on ⌘S, on leaving the file, on closing the window and on quitting ([§7.3](#73-after-a-restart)). "● edited", "✓ saved" or "✗ not saved" shows beside the title. |
| ⌘⇧M | Renders both sides of a `.md` file, lying level, with changed blocks shaded. |
| Roll back to HEAD | Gives the file `HEAD`'s text as one edit that undo takes back. Other kinds of change go back through git, after a question, the current version to the Trash first. |
| Move to the Trash… | Moves the file to the Trash, after a question. |
| Esc | Closes the window. |

While it shows, the file is read again every 3 s, so a session's edits appear. A binary file, a version over 4 MB, a
line over 10,000 characters, a Git LFS file or a submodule is not compared; the window says why. In the view, the
selection's menu rolls back or removes several files after one question
([why](adr/0072-the-comparison-window-edits-rolls-back-and-removes.md)). Going back through git and moving to the Trash,
from the window, from the view or from a folder tab, wait up to 5 s for the window's own save of the file, or of any file
in a folder that goes. Past that nothing is done, and a notice says why. Until that save ends, asking again is refused
with a notice; then another notice says whether the file was saved.

> **Learn: a diff.** Give a friend two versions of an essay and ask what changed. A good answer is the shortest
> list of edits: these lines went, these lines came. That list is a diff. Finding the shortest one is a puzzle of
> its own. Keep the longest run of lines both versions share, in order. Everything else is the change. Myers's
> algorithm solves it quickly when the versions are alike, which they usually are. comando runs it on the file and
> its `HEAD` version, then again on the words inside each changed stretch.

## 7. Persistence

This section says what comando keeps on disk, where, and what comes back when you start it again.

### 7.1 The data root

comando keeps its state in one folder, the data root: `-Dcomando.home`, else `COMANDO_HOME`, else `~/.comando`. Each
instance has its own. `COMANDO_HOME=~/.comando_b CLAUDE_CONFIG_DIR=~/.claude_b comando` runs a second instance on
its own data root and its own kit. Help ▸ **Reveal comando folder** opens the root.

**Your data.** Back these up, and delete one only when you mean to lose what it holds.

| Path | Holds |
|---|---|
| `connections.json`, `sessions.json`, `folders.json` | the resources you configured |
| `panels.json` | each panel's bindings, file name and whether it is closed |
| `panels/<title>.md` | each panel's text ([why](adr/0026-a-file-per-panel.md)) |
| `cdb/` | the databases of connections whose host is `cdb`, which comando opens itself |
| `machine-cdb/` | only in an instance started with `-Dcomando.metrics=false`: the data it would else keep in the machine's cdb |
| `themes/` | your own themes ([§1.3](#13-themes)) |
| `settings.json` | the window's kept state: theme, layout, session order, checkpoint threshold and the last choices of its dialogs |
| `agents.json` | written by you: the actions each agent is granted, `{"grants": {"<agent>": ["destructive"]}}` |
| `instance.json` | written by whoever creates the instance: its name, `{"name": "…"}`. `-Dcomando.name` and `COMANDO_NAME` come before it; without any, the folder names the instance |

**comando's own records.** Safe to delete while comando is stopped; the last column says what goes with them.

| Path | Holds | Deleting it loses |
|---|---|---|
| `audit/audit-<UTC date>.jsonl` | every MCP tool call and approval decision, a file a day, readable by you alone | the record of those days |
| `logs/comando-<n>.log` | the log, 10 files of 1 MiB, readable by you alone; Help ▸ **Show the log** opens it | the log |
| `logs/intents-<millis>.jsonl` | the intent log, with `-Dcomando.recordIntents=true`: all you did in that run, prompts included | that recording |
| `delivered/<session>` | when comando delivered each prompt from another session, and a hash of its text, at most 1,000 a session; with it a reloaded transcript tells such a prompt from a `[from …]` line you typed | the senders of those prompts, in a reloaded transcript |
| `opened-files` | the paths of the files opened in comando, at most 20,000 | which new files you have opened: their • mark returns |
| `kit-folders` | the kits whose folders comando added to `folders.json`, and where the kit last put each folder | which of those folders you removed: they may be added again; and the former places, so a folder of a kit or brain that moved is not followed |
| `run/` | the MCP configuration of each running session, and a file per session process that lets the next comando find what a crash left running; readable by you alone | the trace of what a crash left running |
| `help/tutorial.md` | the tutorial | nothing: it is written again |
| `cache/mermaid/`, `cache/images/` | drawn diagrams and pictures | nothing: they are drawn again |
| `comando.lock` | held while comando runs; a second start on the same root refuses | nothing |

**Outside the root.** The machine's cdb keeps its data under `~/.comando-cdb/`, one server for every instance, with its
process id, ports and token in `server.json`. The data of the **local cdb** connection is there, so it is your data
too.

**Passwords.** On macOS the login keychain holds connection passwords for the default data root; any other data root
keeps them in `connections.json`, in plain text. The switch that overrides this, and what else guards a secret, is in
[Claude Code §4.3](claude-code.md#43-secrets).

### 7.2 Store files

Resources are written at once; a panel's text 800 ms after the first unsaved change. A save whose bytes did not change
writes nothing. comando writes each stored file as a whole, through a temporary file beside it, so a crash leaves the
old file or the new one.

Every stored file names its schema's version, as in `{"version": 1, "connections": […]}`
([why](adr/0133-every-stored-file-has-a-schema-and-a-version.md)). What comando does with one it cannot use:

| The file | comando |
|---|---|
| Cannot be parsed | Renames it `<name>.corrupt-<millis>` and starts without it. `settings.json` becomes `settings.json.unreadable-<yyyyMMdd-HHmmss-SSS>` instead, beside earlier ones, the window starts with its defaults, and a notice says so. |
| Cannot be read, for want of a permission | Keeps it, and does not write it in that run. |
| Was written by a newer comando | Keeps it as it is, never writes it, and names it in a notice. |

A new data root starts with one connection, **local cdb**, and one panel, **scratch**, bound to it.

> **Learn: an atomic write.** Suppose the power fails while a program is halfway through saving a file. The file
> is now half old, half new, and useless. The cure is never to write over the good file. Write the new content to
> a second file beside it, then rename the second file onto the first. A rename is one step for the file system:
> it happens fully or not at all. At every instant the name points at a whole file. comando saves every stored
> file this way.

### 7.3 After a restart

**Quitting** (⌘Q) asks first when it would stop work: a running query, a session's turn or background work, a shell's
job, a Gradle run. The main window stays, titled "closing…", until everything has closed. On a disk
that does not answer that takes up to about 9 s, as comando waits for your files. When the comparison window's edits
([§6.1](#61-changes)) cannot be saved, or not within 2 s, a dialog, **Edits not saved**, says why; its one button is
**Quit**.

| Comes back | As |
|---|---|
| Connections, sessions | closed; sessions with their stored transcripts and their To read marks |
| Panels | with bindings and text; a binding to a name that no longer exists is dropped |
| Floating panels | in the main window; the floating windows themselves are not kept |
| Panels on the right side, the Search and Changes views | where they were |
| The main window | size, position, dividers, the sidebar's tab, the theme, the sessions' dragged order |
| Folders | as stored; none read until opened |
| Other views, results, terminals | not restored: they belong to one run |

### 7.4 Panel files

Each panel's text is a Markdown file of its own in `panels/`. A panel can be a spec other tools read, diff or keep
in git.

| Event | Effect on the file |
|---|---|
| New panel | Written at once, named after the title. Unsafe characters become `-`; a clash gets ` 2`, ` 3`. |
| Typing | Written 800 ms after the first unsaved change. |
| Rename | Moves to a free name for the new title. |
| Close | The text is written. A panel of comando's own stays in `panels.json` as closed. |
| Remove | The panel's own file is deleted. A document's file never is. |
| A write that fails | The text waits in `panels.json`, retried every 5 s and on every save. |
| ⌘O, or a double click in a folder tab | Opens the file in a panel titled after it, with its extension (`reviewer.md`). |
| Edited outside comando | Checked once a second. It reloads when the panel has no unsaved edits; ⌘Z restores the text replaced. Otherwise the next save moves the outside version aside under a dated name. |
| Deleted outside comando | The panel is removed, unless it has unsaved edits, which its save writes back. A session's own panel is kept and written again. |
| A file of `panels/` no panel names, at start | Becomes a closed panel without a session, with a notice. |

## Where next

- [Tutorial](tutorial.md): the same window as a guided first hour.
- [Claude Code in comando](claude-code.md): what a session may do in the window, its tools, and what it must ask.
- [Databases](databases.md): the bonus: connections, results, plots and the machine's cdb.
- [The kit and the brain](kit-and-brain.md): what the Kit and Brain tabs show, and why.
- [The `ui` module](modules/ui.md): how the window is built, for the reader who wants to change it.
