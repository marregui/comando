# 198. The Logbook tab is removed

| Date | Status | Decided by |
|---|---|---|
| 2026-12-09 | accepted; changes [record 150](0150-a-card-only-when-a-session-cannot-go-on.md), [record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md) | Miguel and Claude |

Status history: accepted; built; supersedes the Logbook tab of [record 150](0150-a-card-only-when-a-session-cannot-go-on.md) and the Logbook in [record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md)'s tab order.

## 1. Context

[Record 150](0150-a-card-only-when-a-session-cannot-go-on.md) gave the sidebar a Logbook tab over the newest day
folder's `INDEX.md`: **Needs you (N)** first, then the open tasks by topic, each with a menu to resume it or have a
session ask its decisions. [Record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md) kept it in the tab
row, between Scratchpad and Instances. Since then the scratchpad's `INDEX.md` has come to carry the same view itself:
a **Needs you** section, a **Moved today** section, then one card per task. The tab parsed that file into a second
form of what the file already shows, and every change to the index's layout had to be followed in its parser.
Miguel, 2026-12-09: the Logbook tab goes.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| the tabs | the sidebar's tabs, in order: Sessions, Connections, Kit, Brain, Scratchpad, Instances. The Logbook tab, its icon and its menu are gone | the index shows the open tasks; the Scratchpad tab opens it |
| the open tasks | read in the scratchpad's `INDEX.md`: **Needs you**, **Moved today**, then the task cards. comando no longer parses the file | one place says what waits on the user, in the form the brain writes it |
| the state | `AppState` has no `logbook` component and `Intent` no `LogbookRead`; the tools adapter no longer reads the newest day folder's index on its folder poll | nothing is left that only the tab read |
| a tab kept by name | a settings file whose `sidebar.shown` is `logbook` opens on Sessions, as any name no tab has does; the older index key's fifth tab, the Logbook, reads as Sessions too | a settings file written by an earlier version still opens, and on a tab that exists |
| an intent log | a state written while `AppState` had a `logbook` still reads: the unknown property is ignored. A `LogbookRead` line no longer reads, as its type is gone | intent logs serve tests and replay only; a log is not kept across versions |

Miguel decided the removal and where the open tasks are read; Claude decided how old settings read.

## 3. Consequences

This supersedes the Logbook tab of [record 150](0150-a-card-only-when-a-session-cannot-go-on.md) (its rows "how it
is asked" and "the Logbook tab", and the state and intent its Consequences name) and the Logbook in
[record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md)'s tab order. Record 150's rule that a card
appears only when a session cannot go on, and its `**Needs you:**` lines, stand. The sidebar's tab row shrinks from
seven tabs to six. [Workbench §1.4](../workbench.md#14-the-sidebar), the tutorial's sidebar table and
[the brain](../brain.md) no longer describe the tab.
