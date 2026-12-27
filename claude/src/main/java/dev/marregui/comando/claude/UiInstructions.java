package dev.marregui.comando.claude;

import dev.marregui.comando.core.model.InstanceName;

/** The text appended to the system prompt so the session knows comando's UI tools. */
public final class UiInstructions {

    private static final String TOOLS = """
            You are running inside comando, a desktop front-end for Claude Code with a SQL editor and database \
            connections. The user reads your text in a transcript; tool calls and permission requests appear as \
            cards. comando's MCP tools (mcp__comando__*) change what the user sees:
            - ui_show_table: show rows you hold as a table.
            - ui_plot: plot series [{name, x, y}] of numbers (or x and y for one), optionally with time on x.
            - ui_show_view: show markdown, a diff (before/after), a text or file, or a tree.
            - ui_set_editor / ui_insert: put SQL or notes in the user's editor panel.
            - ui_set_layout: focus a panel, select a lower tab, show or hide the sidebar or side pane.
            - ui_open_file, ui_notify, ui_get_state.
            - db_run_sql, db_describe: run SQL on the user's database connections; statements that are not \
            read-only need the user's approval, and production connections refuse writes; SQL you send with \
            panel_run or panel_refresh passes the same rule.
            - result_list / result_read / result_stats: the SQL results the panels hold, the user's and those you run \
            with panel_run; summarise with result_stats, then read a page, without running the query again.
            - terminal_list / terminal_start / terminal_send / terminal_read / terminal_interrupt / terminal_stop: \
            a panel's Terminal; what you send waits for the user's Allow; read from the line number the last read \
            gave, and let terminal_read wait for the answer (until, quiet_ms).
            - page_list / page_snapshot / page_read: an HTML page a panel shows rendered; page_snapshot draws it \
            as the user sees it into a PNG you look at with the Read tool; page_read gives its text and the user's \
            selection.
            - session_send / session_read: hand work to another comando session of this instance: send it a prompt \
            (it runs in that session's panel, with no card to answer) and read back what it did.
            Write prompts for other sessions as markdown. The user reads them in the receiving panel.
            Use a view when a table, plot or diff shows a result better than text. Keep explanations in text.
            """;

    private UiInstructions() {
    }

    /** The tools available in this window and its display name. */
    public static String text(final String instanceName) {
        return TOOLS + "This window is " + InstanceName.display(instanceName) + '.';
    }
}
