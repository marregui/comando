package dev.marregui.comando.core.action;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import dev.marregui.comando.core.action.Action.Arg;
import dev.marregui.comando.core.action.Action.Kind;
import dev.marregui.comando.core.action.Action.Type;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.SessionSpec;

/**
 * The registry of user actions (record 121): every action a person has in the window, as an agent's MCP tool, and every
 * kind of {@link Intent} classified as sent by an action, an event (sent by an adapter, never by a person), or not yet
 * offered, with the reason. {@code ActionParityTest} keeps the classification whole and checks that every intent the
 * window sends is offered.
 */
public final class Actions {

    /** Intents sent by adapters, the store or the loop, never on a person's gesture: no action sends them. */
    public static final Set<Class<? extends Intent>> EVENTS = Set.of(
            Intent.SqlStarted.class, Intent.SqlRows.class, Intent.SqlCompleted.class, Intent.SqlFailed.class,
            Intent.SqlCancelled.class, Intent.SqlWarning.class, Intent.FoldersRead.class,
            Intent.ConnectionOpened.class, Intent.ConnectionClosed.class, Intent.ConnectionFailed.class,
            Intent.SchemaChanged.class, Intent.ConnectionLost.class, Intent.ConnectionTested.class,
            Intent.SessionStarted.class, Intent.SessionRanAt.class, Intent.SessionInit.class,
            Intent.SessionActivity.class, Intent.SessionTasksChanged.class, Intent.SessionTurnRunning.class,
            Intent.SessionTurnEnded.class, Intent.SessionExited.class, Intent.SessionBranch.class,
            Intent.SessionSubjectRead.class, Intent.SessionContext.class, Intent.CommandFinished.class,
            Intent.FolderLoaded.class, Intent.ReposLoaded.class, Intent.ChangeRead.class, Intent.PlanUsageRead.class,
            Intent.EffectFailed.class);

    /** Intents the window sends by itself, not on a gesture, with the reason. */
    public static final Map<Class<? extends Intent>, String> WINDOW = Map.of(
            Intent.RefreshView.class,
            "a live plot redraws itself as its result grows; an agent shows a plot with ui_plot",
            Intent.ReloadView.class, "a file view reads its file again when it changes on disk; an agent opens a file"
                    + " with ui_open_file");

    /**
     * User intents not offered to agents, each with the reason (record 121 §3): most take a git change or a folder
     * entry the window holds and comando's state does not, so the action needs the repository status read first.
     */
    public static final Map<Class<? extends Intent>, String> NOT_YET = notYet();
    private static final Arg SESSION = Arg.required("session", Type.STRING, "the session's name");
    private static final Arg PANEL = Arg.required("panel", Type.STRING, "the panel's title or id");
    private static final Arg SERVER = Arg.required("server", Type.STRING,
            "cdb: the machine's cdb").among(List.of("cdb"));

    /** Every action, in the order the tools are listed. */
    public static final List<Action> ALL = List.of(
            // ---- sessions: the Sessions tab, its menus, the session bar and the session dialog
            new Action("session_new", Kind.ACT,
                    "Creates a session, as Sessions ▸ New session… does, opens it in a panel of its own and, with "
                            + "prompt, starts it with that prompt. "
                            + "The new session records this caller as its creator; it runs under the kit's "
                            + "settings.json permission rules, as every "
                            + "session does.",
                    List.of(Arg.required("name", Type.STRING, "unique; also the CLI's --name"),
                            Arg.required("work_dir", Type.STRING, "the folder the session runs in; ~/ expands"),
                            Arg.optional("model", Type.STRING,
                                            "empty: the CLI's default; sol, astra or luna: a Codex session (ADR 0197)")
                                    .among(withDefault(Engine.sessionModels())),
                            Arg.optional("effort", Type.STRING, "empty: the CLI's default")
                                    .among(withDefault(SessionSpec.EFFORTS)),
                            Arg.optional("checkpoint", Type.STRING, "the prompt Reflect sends; default /reflect"),
                            Arg.optional("prompt", Type.STRING, "a first prompt: the session starts and runs it")),
                    Set.of(Intent.SaveSession.class, Intent.PromptSession.class)),
            new Action("session_edit", Kind.ACT,
                    "Changes a session's settings, as its Edit… dialog does; new_name renames it and its panel. Takes "
                            + "effect at its next start.",
                    List.of(SESSION, Arg.optional("new_name", Type.STRING, ""), Arg.optional("work_dir", Type.STRING,
                            ""),
                            Arg.optional("model", Type.STRING, ""), Arg.optional("effort", Type.STRING, ""),
                            Arg.optional("checkpoint", Type.STRING, "")),
                    Set.of(Intent.SaveSession.class)),
            new Action("session_open", Kind.ACT, "Opens a session in a panel of its own, or focuses the panel it has, "
                    + "as a double click on its row does.",
                    List.of(SESSION), Set.of(Intent.OpenSession.class)),
            new Action("session_start", Kind.ACT,
                    "Starts a session's process, as Start does. A session the user stopped is started again only by "
                            + "the user or by the session's creator (record 44's circuit breaker).",
                    List.of(SESSION), Set.of(Intent.StartSession.class)),
            new Action("session_stop", Kind.ACT, "Stops a session's process, as Stop does; its conversation stays and "
                    + "its next start resumes it.",
                    List.of(SESSION), Set.of(Intent.StopSession.class)),
            new Action("session_interrupt", Kind.ACT, "Interrupts a session's running turn, as Esc in its panel does.",
                    List.of(SESSION), Set.of(Intent.InterruptSession.class)),
            new Action("session_fresh", Kind.ACT,
                    "Restarts a session on a new conversation, as Start fresh does; the old conversation stays on "
                            + "disk. Same rule as session_start.",
                    List.of(SESSION), Set.of(Intent.StartFresh.class)),
            new Action("session_checkpoint", Kind.ACT,
                    "Sends a session its checkpoint command and, once its turn has finished, /compact, as the "
                            + "automatic checkpoint does.",
                    List.of(SESSION), Set.of(Intent.Checkpoint.class)),
            new Action("session_command", Kind.ACT,
                    "Sends a session a slash command, as the palette and the session bar's Compact and Clear do "
                            + "(/compact, /clear, …).",
                    List.of(SESSION, Arg.required("command", Type.STRING, "the command, with its slash")),
                    Set.of(Intent.SessionCommand.class)),
            new Action("session_model", Kind.ACT,
                    "Sets a session's model, as its model chip does; a running session switches at its next turn. "
                    + "A session with a conversation takes only models of the agent it runs, Claude Code or Codex.",
                    List.of(SESSION, Arg.required("model", Type.STRING, "")
                            .among(withDefault(Engine.sessionModels()))), Set.of(Intent.SetSessionModel.class)),
            new Action("session_effort", Kind.ACT, "Sets a session's effort, as its effort chip does.",
                    List.of(SESSION, Arg.required("effort", Type.STRING, "").among(withDefault(SessionSpec.EFFORTS))),
                    Set.of(Intent.SetSessionEffort.class)),
            new Action("session_eta", Kind.ACT,
                    "Updates the delivery estimate shown on the session bar. Give the step under way and the task's "
                            + "goal, each in minutes from now, and the user's timebox with when it was given. "
                            + "Call it when a step or plan starts and whenever the estimate changes. "
                            + "Zero minutes or empty text clears that part. A percentage of 100 ends the run.",
                    List.of(SESSION, Arg.optional("step", Type.STRING, "the step under way, a few words"),
                            Arg.optional("step_minutes", Type.INTEGER, "minutes until the step ends; 0 clears it"),
                            Arg.optional("goal", Type.STRING, "the task's end state, a few words"),
                            Arg.optional("goal_minutes", Type.INTEGER,
                                    "minutes until the goal is reached; 0 clears it"),
                            Arg.optional("box_minutes", Type.INTEGER,
                                    "the timebox the user gave the task, in minutes; 0 for none"),
                            Arg.optional("box_given_utc", Type.STRING,
                                    "when the user gave it, in UTC: HH:mm or an ISO-8601 instant; empty is now"),
                            Arg.optional("percent", Type.INTEGER,
                                    "how far the task is, 0 to 100, the session's own reading; 100 ends the run")),
                    Set.of(Intent.SessionEta.class)),
            new Action("session_order", Kind.ACT, "Puts the Sessions tab in this order, as dragging the rows does; "
                    + "names left out keep their places after these.",
                    List.of(Arg.required("names", Type.STRINGS, "session names, first to last")),
                    Set.of(Intent.OrderSessions.class)),
            new Action("session_import", Kind.ACT, "Adds a stored Claude Code conversation as a session, as Sessions ▸ "
                    + "Import… does; its first start forks it.",
                    List.of(Arg.required("name", Type.STRING, ""), Arg.required("work_dir", Type.STRING, ""),
                            Arg.required("conversation", Type.STRING, "the stored conversation's session id")),
                    Set.of(Intent.ImportSessions.class)),
            new Action("session_clear", Kind.DESTRUCTIVE, "Clears a session's transcript in the window, as Clear does. "
                    + "Also runs for the session's creator.",
                    List.of(SESSION), Set.of(Intent.ClearTranscript.class)),
            new Action("session_remove", Kind.DESTRUCTIVE,
                    "Removes a session from comando, as Remove does; its stored conversation stays on disk. Also runs "
                            + "for the session's creator, "
                            + "so a caller cleans up the sessions it made.",
                    List.of(SESSION), Set.of(Intent.RemoveSession.class)),
            new Action("session_send", Kind.ACT, "Prompts another session through its open panel (record 44).",
                    List.of(SESSION, Arg.required("text", Type.STRING, "")),
                    Set.of(Intent.EditPanel.class, Intent.RunText.class)),
            new Action("session_read", Kind.READ, "Reads another session's transcript as numbered blocks.",
                    List.of(SESSION), Set.of()),
            new Action("session_subagent", Kind.READ, "Follows a sub-agent's stored conversation in a view, as the "
                    + "transcript link on its Agent card does.",
                    List.of(SESSION, Arg.required("tool_use_id", Type.STRING, "the Agent call's id")),
                    Set.of(Intent.OpenSubagent.class)),

            // ---- panels: the workspace's tabs and their menus
            new Action("panel_add", Kind.ACT, "Adds a panel, as + does: an editor, or a document panel with document.",
                    List.of(Arg.optional("title", Type.STRING, "default: the next free name"),
                            Arg.optional("document", Type.BOOLEAN, "")),
                    Set.of(Intent.AddPanel.class)),
            new Action("panel_close", Kind.ACT, "Closes a panel; it can be reopened, as its tab's ✕ does.",
                    List.of(PANEL), Set.of(Intent.ClosePanel.class)),
            new Action("panel_reopen", Kind.ACT, "Reopens a closed panel, as the closed panels' menu does.",
                    List.of(PANEL), Set.of(Intent.ReopenPanel.class)),
            new Action("panel_remove", Kind.DESTRUCTIVE, "Removes a panel and its text, as Remove on its tab does.",
                    List.of(PANEL), Set.of(Intent.RemovePanel.class)),
            new Action("panel_rename", Kind.ACT, "Renames a panel, as Rename on its tab does.",
                    List.of(PANEL, Arg.required("title", Type.STRING, "")), Set.of(Intent.RenamePanel.class)),
            new Action("panel_move", Kind.ACT, "Moves a panel's tab to a position, as dragging it does.",
                    List.of(PANEL, Arg.required("index", Type.INTEGER, "0 is the first tab")),
                    Set.of(Intent.MovePanel.class)),
            new Action("panel_place", Kind.ACT,
                    "Moves a panel's tab to the end of the right-hand side of the workspace, or back to the main "
                            + "tabs, and focuses it, as Move to the right side and Move to the main tabs on its tab's "
                            + "menu do; the main tabs keep one panel at least.",
                    List.of(PANEL, Arg.optional("side", Type.BOOLEAN, "default true; false: the main tabs")),
                    Set.of(Intent.PlacePanel.class)),
            new Action("panel_pin", Kind.ACT,
                    "Keeps the preview tab, the file shown for a search's hit, as a double click on its tab does: "
                            + "the next file shown opens a preview of its own.",
                    List.of(PANEL), Set.of(Intent.PinPanel.class)),
            new Action("panel_focus", Kind.ACT, "Focuses a panel, as clicking its tab does.", List.of(PANEL),
                    Set.of(Intent.FocusPanel.class)),
            new Action("panel_bind_session", Kind.ACT, "Binds a panel to a session, as choosing one in its session "
                    + "chooser does; empty unbinds.",
                    List.of(PANEL, Arg.required("session", Type.STRING, "")), Set.of(Intent.BindSession.class)),
            new Action("panel_bind_connection", Kind.ACT, "Binds a panel to a database connection, as its connection "
                    + "toggle does; empty unbinds.",
                    List.of(PANEL, Arg.required("connection", Type.STRING, "")), Set.of(Intent.BindConnection.class)),
            new Action("panel_run", Kind.ACT, "Runs text in a panel as ⌘⏎ does: SQL on its connection, or a prompt to "
                    + "its session. Read-only SQL runs at once; other SQL asks the user first and is refused on a "
                    + "production connection. SQL runs only while the panel stays on the connection it has now, and "
                    + "is refused while a statement someone else started runs in the panel.",
                    List.of(PANEL, Arg.required("text", Type.STRING, ""),
                            Arg.optional("target", Type.STRING, "default: from the text, SQL or a prompt")
                            .among(List.of("", "sql", "claude"))),
                    Set.of(Intent.RunText.class)),
            new Action("panel_cancel", Kind.ACT, "Cancels the SQL running in a panel, as Cancel does.", List.of(PANEL),
                    Set.of(Intent.CancelRun.class)),
            new Action("panel_refresh", Kind.ACT, "Runs a panel's last SQL again, as Refresh on its result does; "
                    + "refused when sql is not its last statement or still runs, or the panel has run none. Read-only "
                    + "SQL runs at once; other SQL asks the user first and is refused on a production connection.",
                    List.of(PANEL, Arg.required("sql", Type.STRING, "")), Set.of(Intent.RefreshSql.class)),
            new Action("ui_set_editor", Kind.ACT, "Replaces a panel's text.", List.of(),
                    Set.of(Intent.EditPanel.class)),
            new Action("ui_insert", Kind.ACT, "Adds text to a panel as its own block.", List.of(),
                    Set.of(Intent.EditPanel.class)),

            // ---- approvals: the Approvals tab's cards
            new Action("approval_answer", Kind.ACT,
                    "Answers an approval card, as its buttons do. Refused for a card raised by this caller's "
                            + "creation family: itself, its creators and every session it or they made "
                            + "(record 121, rule 1). decision: allow (scope once, session or always), deny with a "
                            + "message, or answer with the chosen options.",
                    List.of(Arg.required("id", Type.INTEGER, "the card's id, from ui_get_state"),
                            Arg.required("decision", Type.STRING, "").among(List.of("allow", "deny", "answer")),
                            Arg.optional("scope", Type.STRING, "for allow; default once")
                                    .among(List.of("once", "session", "always")),
                            Arg.optional("message", Type.STRING, "for deny"),
                            Arg.optional("answers", Type.OBJECT,
                                    "for answer: question text to the chosen option label")),
                    Set.of(Intent.ApprovalAnswered.class)),

            // ---- connections: the connections' dialog
            new Action("connection_save", Kind.ACT,
                    "Adds or changes a database connection, as its dialog does; previous_name renames one. A change "
                            + "keeps the fields it does not name.",
                    List.of(Arg.required("name", Type.STRING, ""), Arg.optional("previous_name", Type.STRING, ""),
                            Arg.optional("host", Type.STRING, "required for a new connection; kept when omitted"),
                            Arg.optional("port", Type.INTEGER, "default 8812 for a new connection; kept when omitted"),
                            Arg.optional("database", Type.STRING, "required for a new connection; kept when omitted"),
                            Arg.optional("user", Type.STRING, ""),
                            Arg.optional("password", Type.STRING, "never shown"),
                            Arg.optional("production", Type.BOOLEAN, "a production connection refuses writes"),
                            Arg.optional("ssl_mode", Type.STRING,
                                    "default prefer for a new connection; kept when omitted").among(List.of("",
                                    "prefer", "disable", "allow", "require", "verify-ca", "verify-full"))),
                    Set.of(Intent.SaveConnection.class)),
            new Action("connection_test", Kind.READ, "Tests a connection's settings without saving them, as Test in "
                    + "its dialog does.",
                    List.of(Arg.required("name", Type.STRING, "a saved connection")),
                    Set.of(Intent.TestConnection.class)),
            new Action("connection_open", Kind.ACT, "Connects, as the connection's toggle does.",
                    List.of(Arg.required("name", Type.STRING, "")), Set.of(Intent.OpenConnection.class)),
            new Action("connection_close", Kind.ACT, "Disconnects, as the connection's toggle does.",
                    List.of(Arg.required("name", Type.STRING, "")), Set.of(Intent.CloseConnection.class)),
            new Action("connection_schema", Kind.READ, "Opens a connection's schema explorer, as Explore does.",
                    List.of(Arg.required("name", Type.STRING, "")), Set.of(Intent.ExploreSchema.class)),
            new Action("connection_remove", Kind.DESTRUCTIVE, "Removes a connection, as Remove does.",
                    List.of(Arg.required("name", Type.STRING, "")), Set.of(Intent.RemoveConnection.class)),

            // ---- views and the window
            new Action("ui_show_table", Kind.READ, "Shows rows as a table view.", List.of(),
                    Set.of(Intent.ShowView.class)),
            new Action("ui_plot", Kind.READ, "Plots series in a view.", List.of(), Set.of(Intent.ShowView.class)),
            new Action("ui_show_view", Kind.READ, "Shows a markdown, diff, text, tree, table or plot view.", List.of(),
                    Set.of(Intent.ShowView.class)),
            new Action("ui_open_file", Kind.READ, "Shows a file in the side pane, a video in the lower panel.",
                    List.of(), Set.of(Intent.OpenFile.class)),
            new Action("ui_close_view", Kind.ACT, "Closes a view this session placed.", List.of(),
                    Set.of(Intent.CloseView.class)),
            new Action("view_pin", Kind.ACT, "Pins or unpins a view, as its pin does; a pinned view is never replaced "
                    + "or closed by a session.",
                    List.of(Arg.required("id", Type.INTEGER, "the view's id, from ui_get_state"),
                            Arg.optional("pinned", Type.BOOLEAN, "default true")),
                    Set.of(Intent.PinView.class)),
            new Action("view_place", Kind.ACT,
                    "Moves a view to the right-hand side of the workspace or to the lower panel, as Move to the right "
                            + "side and Move to the lower panel on its tab's menu do; a session's update of the view "
                            + "still reaches it there.",
                    List.of(Arg.required("id", Type.INTEGER, "the view's id, from ui_get_state"),
                            Arg.required("placement", Type.STRING, "").among(List.of("side", "lower"))),
                    Set.of(Intent.PlaceView.class)),
            new Action("view_close", Kind.ACT, "Closes any view the user could close, as its ✕ does; a pinned view is "
                    + "unpinned first by view_pin.",
                    List.of(Arg.required("id", Type.INTEGER, "")), Set.of(Intent.CloseView.class)),
            new Action("ui_set_layout", Kind.ACT,
                    "Arranges the window: focus, lower tab, sidebar, side pane, lower share, transcript above or "
                            + "below.",
                    List.of(),
                    Set.of(Intent.SessionLayout.class, Intent.Arrange.class, Intent.SelectLowerTab.class,
                            Intent.SessionFocus.class)),
            new Action("ui_get_state", Kind.READ, "What the window shows: panels, sessions, approvals, connections, "
                    + "folders, views.", List.of(), Set.of()),
            new Action("ui_notify", Kind.READ, "A status-bar message and a desktop notification.", List.of(),
                    Set.of(Intent.Notify.class)),
            new Action("notice_dismiss", Kind.ACT, "Dismisses the status bar's notice, as its ✕ does.", List.of(),
                    Set.of(Intent.DismissNotice.class)),

            // ---- databases
            new Action("db_run_sql", Kind.ACT, "Runs SQL on a connection under the SQL policy.", List.of(),
                    Set.of(Intent.RunText.class)),
            new Action("db_describe", Kind.READ, "A table's columns and types.", List.of(), Set.of()),
            new Action("result_list", Kind.READ, "The SQL results the panels hold, with their columns.", List.of(),
                    Set.of()),
            new Action("result_read", Kind.READ, "A page of a held result's rows.", List.of(), Set.of()),
            new Action("result_stats", Kind.READ, "A held result summarised per column.", List.of(), Set.of()),

            // ---- cdb: the workspace toggle calls the server and sends no intent
            new Action("server_start", Kind.ACT,
                    "Starts the machine's cdb, as its toggle at the top of the workspace does. "
                            + "Answers at once; the outcome comes as a notice, and ui_get_state's servers show it.",
                    List.of(SERVER), Set.of()),
            new Action("server_stop", Kind.ACT,
                    "Stops the machine's cdb when this instance started it, as its toggle does.",
                    List.of(SERVER), Set.of()),

            // ---- commands and folders
            new Action("gradle_run", Kind.ACT, "Runs Gradle tasks for a panel's folder, as Run Gradle does; the run "
                    + "shows in its own log panel.",
                    List.of(PANEL, Arg.required("tasks", Type.STRING, "e.g. :app:test")),
                    Set.of(Intent.RunGradle.class)),
            new Action("command_cancel", Kind.ACT, "Cancels a running command, as its Cancel does.",
                    List.of(Arg.required("run_id", Type.INTEGER, "")), Set.of(Intent.CancelCommand.class)),
            new Action("folders_browse", Kind.READ, "Reads the folder tabs' folders again, as Refresh does.",
                    List.of(Arg.optional("names", Type.STRINGS, "default: every folder")),
                    Set.of(Intent.BrowseFolders.class, Intent.WatchFolders.class)),

            // ---- terminals: each editor panel's Terminal in the lower panel, reached through the terminal port, which
            // sends no intent (record 148)
            new Action("terminal_list", Kind.READ,
                    "Lists every editor panel's Terminal: its panel's title and id, whether its shell started and "
                            + "still runs, the shell's pid, the foreground job (empty at the prompt), its folder, the "
                            + "number its next line carries, and whether a full-screen program holds the screen. "
                            + "Answers JSON.",
                    List.of(), Set.of()),
            new Action("terminal_start", Kind.ACT,
                    "Starts a panel's shell, as the Terminal's start does, without bringing the Terminal to the "
                            + "front. A shell that runs is left as it is, and the answer says so with its folder.",
                    List.of(PANEL, Arg.optional("directory", Type.STRING,
                            "an absolute folder that exists; default: the panel's folder")),
                    Set.of()),
            new Action("terminal_send", Kind.ACT,
                    "Types text into a panel's running shell, then Enter, as typing in its Terminal does: what it "
                            + "types runs with the user's rights. A card asks the user first, unless the user granted "
                            + "this caller \"terminal\" in agents.json; a denied card is refused. Refused when the "
                            + "shell does not run (terminal_start starts it). Answers what the terminal took; read the "
                            + "output with terminal_read.",
                    List.of(PANEL,
                            Arg.required("text", Type.STRING,
                                    "at most 4096 characters; no control characters but tab and newline"),
                            Arg.optional("enter", Type.BOOLEAN, "default true: Enter after the text")),
                    Set.of()),
            new Action("terminal_read", Kind.READ,
                    "Reads a panel's Terminal: the lines from since, or the last lines, at most 65536 characters, "
                            + "then one closing line [first, next, oldest, skipped, more, job, alternate, waited, "
                            + "matched]. Pass next as the following read's since; lines trimmed or cleared meanwhile "
                            + "are counted as skipped. With wait_seconds it waits until until matches a line, the "
                            + "output is quiet for quiet_ms, or the shell ends.",
                    List.of(PANEL,
                            Arg.optional("since", Type.INTEGER,
                                    "the first line's number, from a closing line's next; default: the last lines"),
                            Arg.optional("lines", Type.INTEGER,
                                    "without since: how many of the last lines; default 200, at most 2000"),
                            Arg.optional("until", Type.STRING,
                                    "a Java regular expression a line at or after since must match"),
                            Arg.optional("quiet_ms", Type.INTEGER,
                                    "end the wait after this long without output, 100 to 10000"),
                            Arg.optional("wait_seconds", Type.INTEGER,
                                    "how long to wait at most; default 0, at most 120")),
                    Set.of()),
            new Action("terminal_interrupt", Kind.ACT,
                    "Sends Ctrl-C to a panel's foreground job, as Ctrl-C in its Terminal does; the shell stays. "
                            + "Refused when no job runs.",
                    List.of(PANEL), Set.of()),
            new Action("terminal_stop", Kind.DESTRUCTIVE,
                    "Ends a panel's shell and what runs under it, as the Terminal's stop does. Its scrollback is "
                            + "lost: read what you need with terminal_read first.",
                    List.of(PANEL), Set.of()),

            // ---- pages: the HTML pages the editor panels show, reached through the page port, which sends no intent
            new Action("page_list", Kind.READ,
                    "Lists every editor panel holding an HTML page: its panel's title and id, the page's file, and "
                            + "whether the panel shows it rendered rather than as text. Answers JSON.",
                    List.of(), Set.of()),
            new Action("page_snapshot", Kind.READ,
                    "Draws the panel's rendered HTML page as the user sees it into a PNG and answers its path; look "
                            + "at it with the Read tool. Refused when the panel shows no rendered page.",
                    List.of(PANEL), Set.of()),
            new Action("page_read", Kind.READ,
                    "Reads a panel's rendered HTML page: its title, its file, the text the user selected on it, then "
                            + "its visible text, at most max_chars characters, then one closing line [chars, "
                            + "max_chars, more] saying whether the text was cut. Refused when the panel shows no "
                            + "rendered page.",
                    List.of(PANEL, Arg.optional("max_chars", Type.INTEGER,
                            "the most characters of the page's text to answer; default 65536, at most 262144")),
                    Set.of()),

            // ---- questions and the approval prompt Claude Code calls
            new Action(ApprovalKind.ASK_USER, Kind.READ,
                    "Asks the user questions through the Approvals tab and waits for their answers.",
                    List.of(), Set.of(Intent.ApprovalRequested.class, Intent.ApprovalWithdrawn.class)),
            new Action("approve", Kind.READ, "Claude Code's permission prompt: a card, and a wait for the answer. "
                    + "Claude Code calls it; do not call it yourself.",
                    List.of(), Set.of(Intent.ApprovalRequested.class, Intent.ApprovalWithdrawn.class)));

    private Actions() {
    }

    public static Optional<Action> byTool(final String tool) {
        return ALL.stream().filter(a -> a.tool().equals(tool)).findFirst();
    }

    /** Whether an action sends intents of this kind. */
    public static boolean offered(final Class<? extends Intent> kind) {
        return ALL.stream().anyMatch(a -> a.intents().contains(kind));
    }

    private static Map<Class<? extends Intent>, String> notYet() {
        final Map<Class<? extends Intent>, String> m = new LinkedHashMap<>();
        final String git = "a git change of a folder tab: needs the repository status, which the window reads and "
                + "comando's state does not hold (record 121, increment 2)";
        m.put(Intent.OpenChange.class, git);
        m.put(Intent.RollBack.class, git);
        m.put(Intent.RemoveFiles.class, git);
        m.put(Intent.Unstage.class, git);
        m.put(Intent.FloatPanel.class, "the windows on the user's screen are theirs to open (record 205); "
                + "panel_place brings a floating panel back");
        m.put(Intent.DeleteFiles.class, "a folder tab's entry: needs the folder tree the window holds (record 121, "
                + "increment 2)");
        m.put(Intent.AddFolder.class, "the folders window (record 121, increment 3, with the Setup actions)");
        m.put(Intent.SaveFolders.class, "the folders window (record 121, increment 3, with the Setup actions)");
        return Map.copyOf(m);
    }

    private static List<String> withDefault(final List<String> values) {
        return Stream.concat(Stream.of(""), values.stream()).toList();
    }
}
