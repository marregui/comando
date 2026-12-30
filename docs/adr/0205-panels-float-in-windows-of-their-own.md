# 205. Panels float in windows of their own

| Date | Status | Decided by |
|---|---|---|
| 2026-12-30 | accepted; built; adds to [record 141](0141-the-right-side-is-a-partition-of-the-workspace.md) | Miguel and Claude |

## 1. Context

One window showed one session at a time, with its conversation, approvals and terminal in the lower panel. Miguel,
2026-12-30: a session's panel floats in a window of its own with all of that, as another comando without the sidebar,
the status bar and the menus; documents float too.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| the window | an independent frame of the same process | a child dialog stays above its owner, and the user moves between windows; a process per window would have to share the state, the approvals, the transcript and the shell |
| where a panel is | `PanelState.window` names its floating window, empty in the main one | the reducer stays the only writer of where a panel is |
| what a float draws | the state as if its front panel were focused | the lower tab of each panel is already kept, so nothing is held twice |
| the main window meanwhile | its lower panel and session bar follow its own front tab | two windows show two sessions |
| the main tabs | keep one panel, which neither floats nor closes | as for the right side |
| links | open in the window they were followed in; a file already open comes forward where it is | reading stays in one window; a file has one editor |
| closing | a closed panel opens again in the main window; floats are not saved | a plain open starts at the sidebar, which the main window holds |
| placed views | stay in the main window | one widget shows a view |

Miguel decided the independent window, the menus, the links and the return to the main window on a close; Claude decided
the rest.

## 3. Consequences

- `FloatWindow` holds a window's lower panel and session bar; `Workspace` holds its tabs, a strip like the main one's.
- One `TerminalTabs` owns every shell and a terminal's component moves between windows, so a move never restarts it.
- The window the user is in keeps the focus: an agent that focuses a panel in another one changes nothing there. What a
  user asks for from a floating window and only the main one shows, a plot or the side pane, takes them to it.
- Agents have no action that floats a panel; `panel_place` brings one back.
- On macOS the menu bar is the main window's: over a floating window only the application menu shows, and the keys work.
- A floating window has no "transcript above the prompt".
