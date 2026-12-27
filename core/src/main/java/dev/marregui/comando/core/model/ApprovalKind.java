package dev.marregui.comando.core.model;

/** What an approval card asks the user. */
public enum ApprovalKind {
    /** Claude Code asks permission to run a tool (Bash, Edit, Write, an MCP tool). */
    TOOL,
    /** A session asks the user questions. */
    QUESTION,
    /** Claude presents a plan through ExitPlanMode. */
    PLAN,
    /**
     * An agent asks to run a statement that is not read-only, through {@code db_run_sql}, {@code panel_run} or
     * {@code panel_refresh}.
     */
    SQL_WRITE,
    /**
     * An agent asks, through {@code connection_save}, to clear a connection's production flag or to weaken its TLS
     * mode: guards the user set against the agent itself (records 20, 23).
     */
    CONNECTION,
    /**
     * An agent asks, through {@code terminal_send}, to type into a panel's Terminal: what it types runs with the user's
     * rights (record 148). Only the user answers it.
     */
    TERMINAL;

    public static final String ASK_USER = "ask_user";

    public static ApprovalKind ofTool(final String toolName) {
        return switch (toolName) {
            case "AskUserQuestion" -> QUESTION;
            case "ExitPlanMode" -> PLAN;
            default -> TOOL;
        };
    }
}
