# 200. The scratchpad joins the Brain tab

| Date | Status | Decided by |
|---|---|---|
| 2026-12-09 | accepted; changed in part by [record 201](0201-connections-are-managed-in-a-dialog.md); changes [record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md) | Miguel and Claude |

Status history: accepted; built; supersedes the Scratchpad tab of [record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md); its tab list amended by [record 201](0201-connections-are-managed-in-a-dialog.md).

## 1. Context

[Record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md) split the Files tab into three tabs, Kit, Brain
and Scratchpad, each the same component. The scratchpad is a folder of the brain: the brain's own work in progress,
beside its memory and its knowledge base, backed up with them. A tab of its own held one row, SCRATCHPAD, and put the
brain's folders in two places of the tab row. Since [record 198](0198-the-logbook-tab-is-removed.md) the scratchpad's
`INDEX.md` is where the open tasks are read, so it is the folder most often opened, and opening it meant leaving the
Brain tab. Miguel, 2026-12-09: the Scratchpad tab goes; the Brain tab shows the scratchpad after the brain's folders.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| the tabs | the sidebar's tabs, in order: Sessions, Connections, Kit, Brain. The Scratchpad tab, its icon and its entries in the tab row and the rail are gone | the brain's folders are in one place |
| which tab holds a folder | `folders.json` keeps its format. The Brain tab holds the folders of the group `Brain` and the folders whose icon is `scratchpad`; the Kit tab, every other folder | the placement follows from what the file already says; no new key, no migration of the file |
| the Brain tab's rows | two groups: BRAIN, with KB and Memory, first; then SCRATCHPAD, the scratchpad's own row, under a hairline as any next group is | the brain's settled folders first, its work in progress after them |
| the scratchpad's row | keeps everything its tab had: git's marks and trails, a double click for its changes, its menu, the Trash for its entries, its index file | nothing learnt in the old tab is unlearnt |
| a tab kept by name | a settings file whose `sidebar.shown` is `scratchpad` opens on Brain. The tab was only ever kept by name: the older index keys predate it, so no index maps to it | a settings file written by an earlier version opens on the tab that now shows the scratchpad |
| a file shown from elsewhere | a file link, Locate and Search's Show in sidebar bring a scratchpad file to the front in the Brain tab | the file is shown where it lives |

Miguel decided the removal and the order of the Brain tab's groups; Claude decided how old settings read.

## 3. Consequences

This supersedes the Scratchpad tab of [record 152](0152-the-files-tab-splits-into-kit-brain-scratchpad.md): its rows
"the tabs" and "which tab holds a folder" for the scratchpad, and `scratchpad` among the names the sidebar keeps.
Record 152's rule that a group's row holds only what `folders.json` configures, the Jobs row and the menus stand. The
sidebar's tab row shrinks from five tabs to four, and the tab menus offer the folders window on Kit and Brain only.
[Workbench §6](../workbench.md#6-the-kit-and-brain-tabs), [the kit](../kit.md#6-what-comando-shows-and-does),
[the brain](../brain.md), the tutorial's sidebar table and the window pictures no longer show the tab.
