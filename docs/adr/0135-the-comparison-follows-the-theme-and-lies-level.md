# 135. The comparison follows the theme and lies level, and cards say what they ask

| Date | Status | Decided by |
|---|---|---|
| 2026-11-06 | accepted; built | Miguel and Claude |

## 1. Context

Claude proposed eight changes from five screenshots of daily use; Miguel took all eight and added that the comparison
window must follow the theme. It stayed black on a light theme. Its body is built at startup, before the saved theme is
chosen, and the look reaches windows only, so a body waiting for its first open kept the default dark look while the
shading took the theme's light colours: the changed row was pale on pale. Amends [record 134](0134-the-window-says-who-works-and-gives-room-to-what-is-read.md):
its `Write` rule missed the approval card.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| a body waiting for its window | `Theme.followWithoutWindow`: what is built before its window opens follows the theme itself; the comparison, the connections and sessions dialogs, the import dialog | the look reaches windows only |
| a rendered page | a page styled under another theme restyles as it joins a window; the comparison's shading is drawn again when a theme is chosen | a page's rules are text, fixed when written |
| the rendered comparison | the two sides lie level: unchanged blocks are paired from the line comparison, scrolling maps between pairs, and a block one side lacks leaves a gap of its height | sharing the length put the same row 33 px apart |
| a `Write` to approve | the file's text and its line count, no diff | as its transcript card: a `Write` gives no text it replaces |
| a Bash card | in the transcript, titled by its `description` when it has one, the command on expanding it; an approval's head stays the command; a cut title ends in … | the description says why; what is approved is what runs, and the agent's words about it could be wrong |
| an approval's words | "wants to write ~/path", and the scope in plain words: any edit under a folder, commands starting a prefix | the rule's syntax is Claude Code's, not the reader's |
| the sidebar's lists | the band is the focused panel's session, connection or panel, none without one | the band said where a click had been |
| a rendered panel's tools | connection, Run and Clear hide while a panel shows rendered, Stop while nothing runs | a page has nothing to run |
| the status bar | Claude's usage is named as Codex's is, and its tooltip says when `/usage` gives no session window; only "waiting for approval" is gold | the gold marks what needs the user |

## 3. Consequences

`:app:uiTest` selects its classes by file, not by a filter: with `forkEvery` a filter still started a JVM for every test
class, and the run fell from 7 min 22 s to 3 min 44 s on the same 20 classes. A theme chosen with the comparison open
renders both sides again. Levelling takes one event per pass, so a long page does not hold the EDT past its budget, and a
file read again keeps the reader's place in the rendered sides as it does in the texts. A gap above a table row makes the row taller rather than leaving a band. For about 200 ms after
a switch to the rendered sides they can differ by some 28 px, until the scroll bar's width settles and levelling runs.
Tested in `DiffThemeUiTest`, `DiffWindowThemeTest`, `ScrollerGroundTest`, `ContentPaletteTest`, `HtmlPaneTest`, `ChangeEditorTest`,
`MarkdownHtmlTest`, `SplitDiffTest`, `ApprovalInboxWordsTest`, `ToolCallItemTest`, `SessionsSidebarTest`,
`EditorPanelHeaderTest`, `StatusBarUsageTest`, `StatusBarWorkTest` and `PlanUsageReaderTest`.

2026-12-27: the comparison keeps the reader's place at the page's end too, and while it is being drawn again. A change
of look renders a Markdown page again off the event thread; the page keeps its old colours until that is done. Sides
taken to a heading stay level at it when the window's width changes. One event per levelling pass keeps the EDT within
its budget for ordinary pages, not for sides of about 1 MB: laying such a page out alone takes over 400 ms.

2026-12-28: measured by size, the 200 ms are passed from about 200 KB of tables, lists and code and 500 KB of plain
text; at 1 MB one event takes 0.35 s to 1 s. Swing parses and lays a page out whole, and no change of a view alone
brings that under the budget. It takes pages built and laid out off screen in slices and then put in place, which
the keeping of the reader's place would have to wait for: left for later. A scroll or a key made while the sides are
read again now counts from where the reader was: a way to the top made in several turns ends at the top, and a key
that moves the caret within the view leaves the place.

2026-12-29: built. A page of more than 50,000 characters of Markdown (`HtmlPane.LONG_PAGE`) is read off the event
thread, its blocks are laid out beside the page shown in slices of about 10 ms (`PageStage`), and it takes the shown
page's place in one event; the shown page stays until then, and the newest page asked for wins. The comparison changes
both its sides in one event and levels them after it. A theme chosen meanwhile, a new width and the keeping of the
reader's place wait for the page being built. Three things made Swing lay a finished page out a second time, and are
prevented: the pane's font and colour added to the document's rules as the pane takes it, a width one pixel off for the
caret, and a change of look. What remains: a single code block, list or table is laid out in one event, 0.3 to
0.6 s of CPU for one of 100 KB. Swing's reader copied a whole code block for each of its lines, so one of 1 MB ran out
of memory; `PageDocument` gives each line itself. A new width, as the window or a splitter is dragged, lays the page shown
out again in one event, 0.2 to 0.3 s at 1 MB. Tested in `LongPageTest` and `ChangeEditorTest`.

2026-12-30: a long block is no longer one event. The paragraphs of a block longer than 2,000 characters (a line of
code, a list item's text, a cell's) are laid out in slices of their own (`PageStage.LONG_BLOCK`). The longest event of a
block of 100 KB, in processor time: code 10 ms (295 before), a list 10 ms (117 before), a table of three columns 51 to
57 ms (206 before). What remains: a table's columns need all its cells, so its last event grows with their number: 95 to
117 ms for 100 KB of four columns of short words or numbers, 250 ms (1.4 s before) when each cell is one character, and
0.5 s for a table of 1 MB. A paragraph is laid out whole: one of 100 KB takes 0.2 s.

## 4. Alternatives

The comparison's dialog made at startup, so the look would reach it: rejected, as the dialogs' tests run headless, where
no dialog can be made. A sideways bar under a preview was looked into: the page in the
screenshot holds a 192-character line in a code block, so the bar is true and stays.
