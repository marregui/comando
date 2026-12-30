# The `ui` module: the window

![The ui module: the state comes in from the state loop, intents go out, and six layers stand in between](../images/mod-ui-overview.svg)

## In one paragraph

`ui` is comando's window: everything you see and touch, built with Java Swing. Read this page if
you want to change how comando looks, add a view, or learn how a desktop program stays smooth. The module exists to
keep drawing apart from deciding: the window shows the state and reports what you ask, and decides nothing else. What
the window does for its user is in [the workbench](../workbench.md). This page is the engineering view.

## 1. The idea: a window that shows and asks

comando keeps one `AppState`, in [`core`](core.md). The window holds no second copy of the truth.

- **State in.** After each change the window reads the newest `AppState` and draws it.
- **Intents out.** A key, a click or a menu entry becomes an `Intent`: a small record of what you want.
- **Nothing sideways.** No class here opens a database or starts Claude. The only files it keeps in the data root are
  its own: `settings.json`, `opened-files`, the tutorial's copy in `help/` and drawn pictures under `cache/`.

`ui` implements three ports of `core`:

| Port | Class | What it carries |
|---|---|---|
| `UiPort` | `ComandoUi` | The few effects only a window can perform: `editPanel`, `showFile`, `showFolder`, `showRepos`, `showChange`, `arrange`, `notifyDesktop`, `showPlanUsage`, `forgetPanel` and `deletePanel` |
| `TerminalPort` | `TerminalAccess` | A session reads a panel's terminal and types in it |
| `PagePort` | `PageAccess` | A session reads the page its panel shows |

> **Learn: one-way data flow.** Picture the scoreboard at a match. Players do not climb up and change the numbers.
> They play, the referee decides, and the board shows the result. A program built this way is easy to reason about: to
> learn why the screen shows something, you look at one state, not at a hundred widgets. In comando the window is the
> board and the buttons, and the reducer in `core` is the referee.

## 2. The window and its panels

![The main window as its classes: sidebar, workspace, side pane, lower panel and three bars, divided by three split panes](../images/mod-ui-window.svg)

`ComandoUi` opens the main window, a `JFrame`; `WindowParts` builds its parts and wires them to each other. Each part
is a class in `ui.panels` or one of its subpackages, except `FindBar`, which lives in `ui.contract.capability`. A panel
can also float in a window of its own: see [Floating windows](#floating-windows).

| Region | Class | What it holds |
|---|---|---|
| Left column | `SessionsSidebar` | Three tabs: Sessions, Kit, Brain. It collapses to a rail. Connections are listed in the connection dialog, a `ResourceDialog` with a list. |
| Centre | `Workspace` | The open panels as tabs. Each is an `EditorPanel`: a header, a `CommandEditor` and an `OutlinePane`. |
| Right | `SidePane` | The panels and views you place beside the editor. |
| Below | `LowerPanel` | The tabs Session, Approvals, Terminal and Results, then one tab per view. |
| Under the lower panel | `SessionBar` | The session of the panel in front: model, effort, context and its buttons. |
| Bottom | `FindBar`, `StatusBar` | Find in the focused view; then a notice, plan usage and running work. |

These classes of `ui.shell` hold the windows together:

| Class | Job |
|---|---|
| `WindowParts` | Builds the parts once, on the EDT, wires each to the others, and registers the widgets. |
| `TranscriptFollower` | Draws the transcript in front again as its session writes. |
| `ShellParts` | The record of the parts: frame, workspace, lower panel, side pane, sidebar and bars. |
| `FloatWindow` | One floating window. Its `All` makes, draws and disposes them. |
| `LayoutKeeper` | Owns the main window's three `JSplitPane`s and where you drag their dividers. |
| `FocusRouter` | Decides which part holds the keyboard, before and after each render. |
| `Renderer` | Holds the parts drawn from the state, in order, and runs each through `RenderGuard`. |
| `RenderGuard` | Renders each part on its own: a part that throws keeps its last picture, is logged once, and the others still draw. |
| `WindowLayout`, `Settings` | Keep the arrangement in `settings.json` in the data root. `Settings` writes it on a strand of its own, `settings`, off the EDT. Quitting makes a failed write once more and waits up to 2 s, 4 s when the newest values wait behind a write under way. Past that the write is given up and the log says so; a disk that answers later can still change the file. |

### Floating windows

Each floating window is a `FloatWindow`, with a `JFrame` that is no child of the main one. It holds a strip of tabs, a
`LowerPanel`, a `SessionBar` and a `FindBar` of its own. The sidebar, the side pane and the status bar stay in the main
window.

`PanelState.window` in the state names the window a panel is in. At each render `FloatWindow.All` opens the windows
the state names, disposes those it no longer names, and draws each as if its front panel had the focus. What you can
do with them is in [Workbench §1.2](../workbench.md#12-panels); the reasons are in
[record 205](../adr/0205-panels-float-in-windows-of-their-own.md).

## 3. The render loop: the EDT and the reducer

![The render loop across two threads: the reducer decides, a coalescer asks for one render, the EDT draws, your next key becomes the next intent](../images/mod-ui-render.svg)

Two threads share the work, and each has one job.

1. The **reducer thread**, `comando-reducer`, takes an intent and makes the next `AppState`.
2. A listener of `ComandoUi` hears the change and calls `render.request()` on a `Coalescer`.
3. The `Coalescer` queues one run on the EDT, unless one already waits.
4. On the **EDT**, `ComandoUi.render()` reads the newest state and hands each part its share.
5. You act. A `Command` runs on the EDT and dispatches the next intent.

The whole `Coalescer` is one atomic flag:

```java
public void request() {
    if (pending.compareAndSet(false, true)) {
        SwingUtilities.invokeLater(() -> { pending.set(false); task.run(); });
    }
}
```

A hundred state changes in a burst cost one render, and that render draws the last state. That one `Coalescer` draws
every window; each window also has its own, for its transcript alone.

Slow work never runs on the EDT. The package `ui.kit.async` holds the tools for that:

| Class | Job |
|---|---|
| `Edt` | Runs a task on the EDT (`run`, `runAndWait`). |
| `Coalescer` | Many requests, at most one pending run. |
| `Debouncer` | Waits until the requests stop, then runs once. |
| `UiErrands` | Blocking calls on virtual threads, interrupted and waited for when the window closes. |
| `SharedClock`, `ShownTimer` | The shared timer of the looping animations, such as spinners: full rate in front, one beat in six behind, none minimised. |
| `EdtWatchdog` | Pings the EDT every 100 ms. An answer later than 200 ms counts as a stall. |

Swing is an event loop too; [Architecture §3](../architecture.md#3-one-command-start-to-end) explains the idea. Its one
thread is the Event Dispatch Thread, the EDT: while one key, click or repaint takes a second, the whole window freezes
for a second. So comando keeps each handler short, sends slow work to other threads, and lets `EdtWatchdog` time the
loop.

> **Learn: coalescing.** If ten friends text you "look at the board", you look once. Coalescing merges requests that
> ask for the same thing into one piece of work. It is safe when the work reads the latest state and not the request
> itself. comando's render does exactly that, so a burst of changes costs one repaint.

Why the reducer gets the same watchdog as the EDT:
[the reducer is watched as the EDT is](../adr/0066-the-reducer-is-watched-as-the-edt-is.md).

## 4. Layers and the kit of widgets

![The kit of widgets: the state names a view by type, the WidgetRegistry maps twelve types to the widget classes that draw them](../images/mod-ui-widgets.svg)

The module is six layers of packages. A layer uses only the layers below it, as the first picture shows.

| Layer | Package | Main classes |
|---|---|---|
| shell | `ui.shell` | `ComandoUi`, `WindowParts`, `FloatWindow`, `TranscriptFollower`, `Commands`, `Menus`, `Keys`, `LayoutKeeper`, `FocusRouter`, `QuitFlow`, `Notifier`, `HelpFiles` |
| dialogs | `ui.dialogs` | `ResourceDialog` (sessions and connections; `Hooks` holds what it says for each kind), `FoldersDialog` and `JobsDialog` (each a `ListEditor`: a list beside the selected row's fields), `ImportSessionsDialog` |
| panels | `ui.panels`, `ui.panels.*` | `Workspace`, `SidePane`, `PanelStrip` (the tabs of panels both of them show), `StatusBar`, `CommandButton`, which compose one subpackage per region: `sessions` (the sidebar, session rows, bar and cards), `files` (the Kit and Brain tabs), `editor`, `lower` (lower panel, results, terminals, plan), `views` (the view tabs), `theme`. The subpackages form no cycle and never use `ui.panels` itself |
| widgets | `ui.widgets.*` | One folder per widget, and `RowSort`, the stable sort of row numbers the grid and the plot share. In `changes`, `PendingWrites` holds a `ChangeEditor`'s edits on their way to disk: only the newest write's answer counts |
| contract | `ui.contract` | `Widget<V>`, `WidgetRegistry`, `WidgetContext`, `Unmountable`, the capabilities |
| kit | `ui.kit.*` | `theme`, `action`, `async`, `text`, `icon`, `tabs`, `tree`, `overlay`, `desktop`, `format`, `layout`, `vcs`, `web`, `media`. In `text`, `MarkdownPage` renders Markdown off the EDT, `HtmlPane` shows it, a long one once `PageStage` has laid it out in slices, and `ViewKeeper` keeps the pane's view |

### The contract

A widget is a small machine with one input:

```java
public interface Widget<V> extends Unmountable {
    JComponent component();
    void render(V view);
    default void unmount() {}
}
```

A widget keeps only what you are doing in it, such as a zoom or an unsaved edit. It calls no adapter, starts no
thread and imports no other widget. It receives a `WidgetContext`: an `IntentSink` to speak with,
and an `ActionRegistry` to offer commands through.

A view in the state is a `ViewSpec` record of `core`. `WindowParts` registers one factory per type in `WidgetRegistry`,
and the picture lists all twelve. Panels place five more parts themselves, and the registry never looks them up:

| Part | Where you meet it | Built on | Implements `Widget<V>` |
|---|---|---|---|
| `TranscriptWidget` | The Session tab | Java2D (`TranscriptCanvas`) | yes |
| `ApprovalInbox` | The Approvals tab | Swing | yes |
| `CommandEditor` | The editor of a panel | RSyntaxTextArea | no, capabilities only |
| `GridTable` | The Results tab | Java2D | no, capabilities only |
| `TerminalWidget` | The Terminal tab | JediTerm on pty4j | no, capabilities only |

### Capabilities

A part adds a capability by implementing an interface of `ui.contract.capability`. The command acts on the part that
holds the focus, and stays disabled when that part lacks the capability.

| Capability | Key | Offered by |
|---|---|---|
| `Searchable` | ⌘F | `AgentWidget`, `CommandEditor`, `ConsoleWidget`, `DiffWidget`, `GridTable`, `TerminalWidget`, `TextWidget`, `TranscriptWidget` |
| `Copyable` | ⌘⇧C | `AgentWidget`, `ChangesWidget`, `ConsoleWidget`, `DeliverablesWidget`, `DiffWidget`, `GridTable`, `MarkdownWidget`, `ResultsView`, `SearchWidget`, `TextWidget`, `TranscriptWidget`, `TreeWidget` |
| `Exportable` | ⌘⇧S | `DiffWidget`, `GridTable`, `MarkdownWidget`, `PlotWidget` |
| `Zoomable` | ⌘= ⌘- ⌘0 | `AgentWidget`, `CommandEditor`, `PlotWidget`, `TerminalWidget`, `TextWidget`, `TranscriptWidget` |

### Limits

Work that grows with the data stops at a bound, so the window keeps answering. The grid's sort has its own, in
[Databases §3](../databases.md#3-results).

| What | Bound | Past it |
|---|---|---|
| Find in the grid | the first rows that fit 200,000 rows and 2,000,000 cells; 100,000 matches | The find says how many it took |
| Copy from the grid | 200,000 rows | The copy says how many it took |
| The name filter of the Kit and Brain tabs | 2,000 rows | A last row asks you to type more of the name |
| Markdown preview | 200,000 characters | The file shows as its text until you ask for the preview |
| The diff of an edit card or of a diff view | 50 ms | The text shows as replaced whole |
| Drawing a Mermaid diagram | 30 s | It is not drawn; it is tried again when asked for after 60 s |

### Commands, keys and the palette

Everything you can do is a `Command(id, label, icon, key, group, run, enabled)`. `Commands` registers the table once.
`ActionRegistry` builds the menus, the key bindings and the command palette (⌘⇧P) from it. `KeyPriority` claims a
command's key before the focused component sees it, because an editor or a terminal swallows keys.

## 5. The painted transcript

![The painted transcript: a column of items, a window of them laid out around the view, and the path from a block to pixels](../images/mod-ui-transcript.svg)

Three widgets draw their own pixels with Java2D: the transcript, the grid (`GridTable`) and the plot (`PlotCanvas`).
The transcript is the hardest of the three. A day of work reaches thousands of blocks, and the last block changes
with every word Claude streams.

### From a block to pixels

| Step | Type | What it does |
|---|---|---|
| Data | `Transcript`, in `core` | The session's blocks: `UserPrompt`, `AssistantText`, `Thinking`, `ToolCall`, `Note`, `TurnEnd`. A block with a `parent` belongs to a sub-agent, started by an Agent or a Skill call. |
| Paragraphs | `MarkdownDoc.parse` | Markdown to a list of `Para`, each a run of `Span`s. A `path:line` reference becomes a link. |
| Lines | `TextBox` | Breaks the lines at the width with `LineBreakMeasurer`. |
| Item | `Item`, made by `Items` | The painter of one block. It keeps its layout until the block, the width or the style changes. |
| Canvas | `TranscriptCanvas` | One item per block. It lays out the window and paints the clip. |

### What keeps it fast

- **A window, not the whole.** The canvas lays out two view heights above and below the view, at least 1 600 px.
- **Far away costs nothing.** An item far from the view drops its layout and keeps its height.
- **Idle work in slices.** After a change of width, an idle pass lays items out in slices of 8 ms.
- **Paint the clip.** Painting visits only the items that cross the clip.
- **Find without layout.** `Finder` reads the blocks' text, so a find over the whole conversation lays out nothing.
- **Many cores.** `Forks` spreads an exact layout, a find or a copy of a long conversation over the cores.

> **Learn: paint only what you see.** A long conversation holds a hundred thousand lines, and your screen shows fifty.
> A naive program builds an object for every line and asks the toolkit to manage them all. A virtualised view keeps
> the data as plain records and draws just the rows inside the visible rectangle. Scrolling then costs the same for a
> hundred lines as for a million. comando's transcript, grid and plot all work this way.

### The widget around the canvas

| Class | Job |
|---|---|
| `TranscriptWidget` | Holds the conversation. It follows the end while you are at the end, and a "↓ Latest" button brings you back. |
| `TranscriptWidget.Move` | Six commands, `transcript.<id>`: Home, End, ⌥↑ and ⌥↓ (previous and next prompt), PgUp, PgDn. |
| `ToolCallItem` | A tool card: open or closed, with the call's input and result. |
| `Fold` | Whether a card is open and who opened it. Your click wins over every automatic rule. |
| `AgentTracker` | The running cards, the running sub-agents and the cards that wait for an approval. |
| `AgentStrip` | One line above the transcript while sub-agents run: a chip for each. |
| `AgentWidget` | A sub-agent's own tab: the same transcript, read from the sub-agent's file as it grows. |

While you read further up, the block at the top of the view keeps its place as new blocks arrive.

### The frame-time gate

A screen at 60 frames a second leaves 16 ms for each frame. Three programs in the `ui` test sources measure that
budget. Each paints off screen and prints percentiles.

| Gate | What it paints | Verdict |
|---|---|---|
| `./gradlew :ui:transcriptGate` | `SyntheticSession` of `testkit` (8 turns, 41 tool calls), one delta per frame, in 1200 × 800. Then a long thinking block, and a turn of 224 calls folding, opening and closing. | Exits 1 when a p99 exceeds 16 ms. |
| `./gradlew :ui:gridGate` | A `GridTable` of 100 000 rows × 12 columns in 1600 × 900, a fling and a slow scroll. | Prints `HOT` above 4 ms and `OVER BUDGET` above 16 ms. |
| `./gradlew :ui:plotGate` | A `PlotCanvas` of 4 series × 200 000 points in 1600 × 900. | Prints `HOT` above 4 ms and `OVER BUDGET` above 16 ms. |

The plot is kept as an image, and the crosshair and the zoom box are painted over it. A zoom, a pan, or a change of size,
data, font or colours draws the image again.

A gate that is still alive 10 s after its measurement exits 2. A leftover Swing timer would otherwise hang it.
`TranscriptShot`, beside the gate, paints the synthetic session at a scroll offset to a PNG.

The gates look at the 99th percentile, p99, not the average: [Development §6](../development.md#6-quality) says why.

The reasons: [painted transcript](../adr/0021-painted-transcript.md) and
[own table and plot on Java2D](../adr/0010-own-table-and-plot-on-java2d.md).

## 6. Themes

![A theme is four tiers of tokens: palette, roles, components and derived content colours; a theme file passes ThemeRules before it becomes the Theme](../images/mod-ui-theme.svg)

A theme is two choices made together: a **ground** and a **tint** of three steps. Everything else follows.

| Tier | What it holds | Example |
|---|---|---|
| 1. Palette | The ground, surfaces, ink, the tint, status colours, Claude's orange | Graphite `#121212`, Treasure gold `#E7C55A` |
| 2. Roles | What a colour means | `Theme.LINK`, `Theme.ATTENTION`, `Theme.DANGER`; the tint for structure, selection and focus |
| 3. Components | Each part names a role | The tab in front uses the tint |
| 4. Content | Palettes derived from tiers 1 and 2 | `ContentPalette`: syntax, terminal, diff, plots |

The rules that keep a theme whole:

- **One source.** Widgets take colours, fonts and spacing from `Theme`. `ColourRulesTest` fails any class outside
  `ui.kit.theme` that makes or names a `Color`.
- **Dark and light.** A colour that a light ground cannot take has a second value, read at each paint (`ByMode`,
  `OnGround`).
- **Readable by rule.** `ThemeRules` checks contrast floors. A theme file that fails them is refused.
- **One icon set.** `Icons` loads SVGs from `/icons`, and the theme recolours them.

A theme is a JSON file. Its keys, the themes that ship and their twins are in
[Workbench §1.3](../workbench.md#13-themes). `ThemeFiles` loads the built-in ones, from the jar, and those of the data
root; `ThemeSpec` parses one; `ThemeRules` refuses one that reads badly; and a change cross-fades (`ThemeFade`).

> **Learn: design tokens.** A big program names its colours instead of writing them. Code says "the colour for
> danger", never "red number 220, 50, 47". The names are tokens, and one table maps them to real values. Change the
> table and the whole program changes, with no line of drawing code touched. comando's `Theme` is that table, in four
> tiers, and a test forbids colour values anywhere else.

> **Learn: perceptual colour.** Screens store a colour as red, green and blue. Equal steps in those numbers do not
> look like equal steps to your eye: a yellow looks far brighter than a blue of the same strength. OKLCH describes a
> colour by lightness, chroma (how vivid) and hue, tuned to how people see. Keep the lightness, turn the hue, and you
> get a family of colours that look equally strong. comando derives its syntax, terminal, diff and plot colours this
> way (`Oklch`), so they suit any ground and tint you choose.

The reasons: [a theme is four tiers of tokens](../adr/0100-a-theme-is-four-tiers-of-tokens.md),
[content colours derived from the theme](../adr/0101-content-colours-derived-from-the-theme.md),
[themes are JSON files](../adr/0126-themes-are-json-files.md) and [light themes](../adr/0127-light-themes.md).

## 7. What `ui` may depend on

| `ui` uses | For |
|---|---|
| `core` (as `api`) | State, intents, ports, the `ViewSpec` records |
| FlatLaf | The look and feel |
| jsvg | SVG icons |
| RSyntaxTextArea | The editor |
| commonmark, with tables | Markdown to HTML |
| JediTerm, pty4j | The terminal |
| OpenJFX 25 (`javafx-web`, `javafx-media`, `javafx-swing`), per platform | HTML pages in a panel (`kit.web`, [record 190](../adr/0190-html-pages-render-in-a-panel-through-javafx-webview.md)); MP4 videos in the lower panel, one playing at a time (`kit.media`, [record 196](../adr/0196-mp4-videos-play-in-the-side-pane-through-javafx-media.md)); JavaFX started once by `kit.web.FxToolkit` |

`ui` sees no adapter module and no JDBC. Where the window needs something from outside, it declares an interface and
[`app`](app.md) implements it: `PanelTexts`, `ServerToggle` and `Setup`. `app` also hands over `SearchPort`,
`TopicPort`, `DayIndex` and where a new checkpoint threshold goes, in the `ComandoUi.Options` it gives to
`start`. Only `app` constructs `ComandoUi`, through `ComandoUi.Dependencies`.

`UiArchitectureTest` holds these rules with ArchUnit: no widget imports another widget, a widget uses only the kit,
the contract and `core`, the kit knows no layer above it, panels know no dialog and no shell, dialogs know no shell,
the subpackages of `ui.panels` form no cycle, and nothing calls an adapter or JDBC.

The layer rules are a test, so the picture at the top of this page stays true:
[Development §5](../development.md#5-code-rules) explains architecture tests.

Why Swing: [Swing and FlatLaf as the UI toolkit](../adr/0002-swing-and-flatlaf-as-the-ui-toolkit.md).

## 8. Tests

| What | Where | Run it |
|---|---|---|
| Unit tests of widgets, panels and kit; `OnEdt` runs a test on the EDT | `ui/src/test` | `./gradlew :ui:test` |
| The layer rules | `UiArchitectureTest` | part of `:ui:test` |
| Every test of every module carries its doc comment | `TestDocsTest` | `./gradlew :ui:testDocs` |
| Frame times of the transcript, the grid and the plot | `TranscriptGate`, `GridGate`, `PlotGate` | [the frame-time gate](#the-frame-time-gate) |
| The real window: keys, focus, layout, themes, replay | `app` | `./gradlew :app:uiTest` |

The window tests live in `app`, because only `app` can build the whole window:
see [the tests of app](app.md#8-tests).

## Where next

- [The workbench](../workbench.md): what the window does for you.
- [The `app` module](app.md): who builds the window and what stands behind it.
- [The `core` module](core.md): the state, the intents and the reducer.
- [Architecture](../architecture.md): the whole picture, and the thread rules.
- [Development](../development.md): build, run and test.
