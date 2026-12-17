# 201. Connections are managed in a dialog

| Date | Status | Decided by |
|---|---|---|
| 2026-12-09 | accepted; changes [record 28](0028-the-sidebar-has-three-tabs.md), [record 70](0070-the-sidebars-tabs-in-one-row-with-a-menu-each.md), [record 74](0074-the-sidebars-lists-have-no-bar-of-buttons.md), [record 200](0200-the-scratchpad-joins-the-brain-tab.md), [record 40](0040-one-resource-per-dialog-and-two-tab-rows.md), [record 92](0092-a-connection-row-is-its-icon-and-name.md), [record 116](0116-one-connection-toggle.md), [record 114](0114-help-menu-and-corner-buttons.md) | Miguel and Claude |

Status history: accepted; built; supersedes the Connections tab of [record 28](0028-the-sidebar-has-three-tabs.md), [record 70](0070-the-sidebars-tabs-in-one-row-with-a-menu-each.md), [record 74](0074-the-sidebars-lists-have-no-bar-of-buttons.md) and [record 200](0200-the-scratchpad-joins-the-brain-tab.md), the connection dialog without a list of [record 40](0040-one-resource-per-dialog-and-two-tab-rows.md), the connection row of [record 92](0092-a-connection-row-is-its-icon-and-name.md), the sidebar's icons that [record 116](0116-one-connection-toggle.md)'s toggle matched, and the Help menu of [record 114](0114-help-menu-and-corner-buttons.md), which gains Manage connections….

## 1. Context

Since [record 28](0028-the-sidebar-has-three-tabs.md) the sidebar has had a Connections tab: one row for every
connection, its state icon, which a click connected or disconnected, its name, its card and its menu
([record 92](0092-a-connection-row-is-its-icon-and-name.md)), and the tab's menu, with New connection… and the cdb
server's start and stop ([record 70](0070-the-sidebars-tabs-in-one-row-with-a-menu-each.md),
[record 74](0074-the-sidebars-lists-have-no-bar-of-buttons.md)). The connection dialog edited one connection, with no
list of its own ([record 40](0040-one-resource-per-dialog-and-two-tab-rows.md)). Connections are few and change
seldom; a tab held them where the sessions, the kit and the brain are read all day. What a panel runs against is
already in the panel's header: the connection's state icon, which a click connects or disconnects, its name, whose
"▾" opens the bind menu, and a red border for prod ([record 116](0116-one-connection-toggle.md)). Miguel, 2026-12-09:
the Connections tab goes; the connections are managed in a dialog reached from Help.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| the tabs | the sidebar's tabs, in order: Sessions, Kit, Brain. The Connections tab, its icon, its entry in the rail and its menu are gone | the sidebar holds what is read all day |
| where connections are managed | Help ▸ Manage connections… (⌘⇧O, `connection.dialog`, also in the palette) opens the connection dialog | one place for a task done seldom, found where help is |
| the dialog | a list of every connection left of the form, with Add, Clone and Remove under it | the dialog is whole: no other place is needed to pick, add, copy or drop a connection |
| a row picked | fills the form with that connection, after the dialog's question on unsaved changes | the form is the one editor; nothing typed is lost unasked |
| a row | the connection's state icon, its name in the accent colour while the focused panel uses it, and a red `prod` mark for a production connection; a click on the icon does nothing | the list is for choosing; the row tells what the connection is and whether it is open |
| connecting | the form's Connect and Disconnect, the panel header's toggle, or `connection.toggle` in the palette | one click from a row no longer connects, so a pick never opens a connection by accident |
| removing | Remove asks in the dialog's confirm row: Remove or Cancel, or for an open connection Disconnect and remove or Leave it | the question sits where the list is |
| the palette's clone and remove | open the dialog, on a copy or on the remove question of the focused panel's connection | the same dialog does them, whichever way they were asked for |
| a tab kept | a settings file whose `sidebar.shown` is `connections`, or whose older keys hold the Connections tab's index, opens on Sessions; the Files tab's old index still reads as Kit | a settings file written by an earlier version opens on a tab that exists |
| the cdb server | its start and stop stay on the corner button and in the palette | the tab's menu that held them is gone |
| a connection gone while edited | removed or renamed elsewhere (an agent's tool) while the form edits it, the form says so and offers Save as new; Save, Connect and Assign to panel meanwhile show the refusal, send nothing and keep the edit, as the reducer refuses a save of a connection that no longer exists. Save as new copies the form as Clone does: a session's conversation is forked, since a session renamed elsewhere still holds it | "Saved" over an edit the reducer drops loses it unseen; two sessions never write one conversation |

Miguel decided the removal, the dialog's place in Help and its list; Claude decided the row's look, how removing asks
and how old settings read.

## 3. Consequences

This supersedes the Connections tab of [record 28](0028-the-sidebar-has-three-tabs.md),
[record 70](0070-the-sidebars-tabs-in-one-row-with-a-menu-each.md),
[record 74](0074-the-sidebars-lists-have-no-bar-of-buttons.md) and
[record 200](0200-the-scratchpad-joins-the-brain-tab.md), whose tab list loses Connections; record 40's connection
dialog without a list; and [record 92](0092-a-connection-row-is-its-icon-and-name.md)'s row, card, double click and
menu, which leave with the tab. [Record 116](0116-one-connection-toggle.md)'s panel header toggle stands and is now the
one-click connect; only its reason "as the sidebar's icons" loses its counterpart.
[Record 114](0114-help-menu-and-corner-buttons.md)'s Help menu gains Manage connections…; its corner keeps the cdb
server's button. The sessions' dialog keeps its form and gains only the same notice and Save as new, on a fork of
the conversation, for a session gone while edited, whose save the reducer already refused.
A connection has no card any more, and the sidebar's band covers sessions and the panels without one.
`SessionsSidebarTest` checks the tabs are exactly Sessions, Kit and Brain, `MenusTest` that Help holds Manage
connections… and runs `connection.dialog`, `ResourceDialogTest` that the dialog lists, adds, clones and removes
connections, that a picked row fills the form, that a pick survives a render before its release (one that adds a row
too), that a connection gone while edited is refused on Save, Connect and Assign and offered as new, and that a
session gone while edited, renamed or removed, is saved as new on a fork of its conversation, `ReducerTest` that a
save of a gone connection is refused when asked first, and `WindowLayoutTest` that a saved Connections tab opens
Sessions. [Workbench](../workbench.md), the tutorial and the window pictures no longer show the tab.
