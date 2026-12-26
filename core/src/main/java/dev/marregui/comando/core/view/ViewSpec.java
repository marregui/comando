package dev.marregui.comando.core.view;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Data for one view, validated before it reaches the reducer. Each record is one view type; the UI's
 * widget registry maps the type to the widget that renders it.
 */
public sealed interface ViewSpec {

    /** The view type name used by the MCP tools and the widget registry. */
    String type();

    /** Rows Claude holds, as text; a null cell is SQL NULL. */
    record Table(List<String> columns, List<List<String>> rows) implements ViewSpec {
        public Table {
            columns = List.copyOf(columns);
            // a null cell is SQL NULL, told apart from the text "null"
            rows = rows.stream().map(r -> Collections.unmodifiableList(new ArrayList<>(r))).toList();
            for (final List<String> row : rows) {
                if (row.size() != columns.size()) {
                    throw new IllegalArgumentException("row width differs from column count [width=" + row.size()
                            + ", columns=" + columns.size() + ']');
                }
            }
        }

        @Override
        public String type() {
            return "table";
        }
    }

    /** One plotted series: points sorted or not, x and y of equal length. */
    record Series(String name, double[] x, double[] y) {
        public Series {
            Objects.requireNonNull(name, "name");
            if (x.length != y.length) {
                throw new IllegalArgumentException("x and y differ in length [series=" + name + ", x=" + x.length
                        + ", y=" + y.length + ']');
            }
            x = x.clone();
            y = y.clone();
        }

        @Override
        public boolean equals(final Object o) {
            return o instanceof Series s && name.equals(s.name) && Arrays.equals(x, s.x) && Arrays.equals(y, s.y);
        }

        @Override
        public int hashCode() {
            return 31 * name.hashCode() + Arrays.hashCode(x) * 17 + Arrays.hashCode(y);
        }

        @Override
        public String toString() {
            return "Series[" + name + ", points=" + x.length + ']';
        }
    }

    /** Series over shared axes; {@code timeX} formats x as epoch milliseconds. */
    record Plot(String xLabel, String yLabel, boolean timeX, List<Series> series) implements ViewSpec {
        public Plot {
            Objects.requireNonNull(xLabel, "xLabel");
            Objects.requireNonNull(yLabel, "yLabel");
            series = List.copyOf(series);
            if (series.isEmpty()) {
                throw new IllegalArgumentException("plot has no series");
            }
        }

        @Override
        public String type() {
            return "plot";
        }
    }

    /** Two versions of a text, rendered as a diff. */
    record Diff(String path, String before, String after) implements ViewSpec {
        public Diff {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }

        @Override
        public String type() {
            return "diff";
        }
    }

    /**
     * Markdown rendered.
     *
     * @param file the file the Markdown was read from, which the view follows as it changes on disk; empty for none
     */
    record Markdown(String markdown, String file) implements ViewSpec {
        public Markdown {
            Objects.requireNonNull(markdown, "markdown");
            file = file == null ? "" : file;
        }

        /** Markdown of no file. */
        public Markdown(final String markdown) {
            this(markdown, "");
        }

        @Override
        public String type() {
            return "markdown";
        }
    }

    /**
     * A text or file shown read-only, scrolled to {@code line} (1-based, 0 for none).
     *
     * @param file   true when {@code text} is the file at {@code path} as read, which the view follows as it changes on
     *               disk; false for a text that only names a path
     * @param reread true when the file was read again because it changed on disk: the view keeps the reader where it
     *               was, where a text opened anew, the same file at the same line again included, goes to its line
     */
    record Text(String path, String text, String syntax, int line, boolean file, boolean reread) implements ViewSpec {
        public Text {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(syntax, "syntax");
        }

        /** A text opened anew: it goes to its line. */
        public Text(final String path, final String text, final String syntax, final int line, final boolean file) {
            this(path, text, syntax, line, file, false);
        }

        /** A text that only names its path: the view does not follow the file. */
        public Text(final String path, final String text, final String syntax, final int line) {
            this(path, text, syntax, line, false);
        }

        @Override
        public String type() {
            return "text";
        }
    }

    /**
     * A video file played in the view: an MP4 holding H.264 video and AAC audio, the format JavaFX's player decodes on
     * every platform comando runs on. The view reads the file while it shows; it carries only the path.
     */
    record Video(String path) implements ViewSpec {
        public Video {
            Objects.requireNonNull(path, "path");
        }

        @Override
        public String type() {
            return "video";
        }
    }

    /**
     * A tree node; {@code link} is what activating the node opens ({@link #fileLink} path and line), empty for none.
     */
    record TreeNode(String label, String detail, String link, List<TreeNode> children) {

        /** The scheme of a link that opens a file at a line, read by every view that opens files. */
        public static final String FILE_SCHEME = "comando-file:";
        /** The label of the entry that ends a folder read only in part. */
        public static final String MORE = "…";
        /**
         * The detail of the {@link #MORE} entry that is all a folder holds when it was not read: the folder holding it
         * is closed in the folder tabs (Kit, Brain). It goes once that folder is open and read.
         */
        public static final String NOT_READ = "not read while the folder holding it is closed";

        public static final TreeNode NONE = new TreeNode("", "", "", List.of());

        public TreeNode {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(detail, "detail");
            Objects.requireNonNull(link, "link");
            children = List.copyOf(children);
        }

        public TreeNode(final String label, final String detail, final List<TreeNode> children) {
            this(label, detail, "", children);
        }

        /** The link that opens {@code path} at {@code line} (0 for none). */
        public static String fileLink(final String path, final int line) {
            return FILE_SCHEME + path + "#" + line;
        }
    }

    /** A labelled tree: test results, a schema, a call tree. */
    record Tree(TreeNode root) implements ViewSpec {
        public Tree {
            Objects.requireNonNull(root, "root");
        }

        @Override
        public String type() {
            return "tree";
        }
    }

    /**
     * What the git repositories of the folder tabs' folders hold that their last commits do not. The view carries no
     * data: the repositories are read while it is open, and its widget shows them as they arrive.
     *
     * @param root   the top folder of the one repository shown; empty for every repository
     * @param folder a folder inside {@code root}, relative to it, whose changes alone are shown; empty for all of them
     * @param name   what the repository's row is called; empty for its folder's name
     */
    record Changes(String root, String folder, String name) implements ViewSpec {

        /** Every Changes view's title, as IntelliJ's commit view: one view, whichever repository or folder it shows. */
        public static final String TITLE = "Uncommitted changes";

        public Changes {
            root = root == null ? "" : root;
            folder = folder == null ? "" : folder;
            name = name == null ? "" : name;
        }

        /** Every repository, whole. */
        public Changes() {
            this("", "", "");
        }

        /** The repository at {@code root}, whole, its row called {@code name}. */
        public static Changes of(final String root, final String name) {
            return new Changes(root, "", name);
        }

        @Override
        public String type() {
            return "changes";
        }
    }

    /**
     * Find in files and conversations (record 139): the side pane's view of a search, its hits by where they are. The
     * view carries no data: the query and the hits are the widget's, kept while comando runs.
     */
    record Search() implements ViewSpec {

        /** Every Search view's title: one view, whatever it finds. */
        public static final String TITLE = "Find in files";

        @Override
        public String type() {
            return "search";
        }
    }

    /**
     * The files the session that has the keyboard wrote (record 143), in the order it first wrote each, gold until
     * opened as the sidebar opens a file. The view carries no data: the widget reads the session's transcript.
     */
    record Deliverables() implements ViewSpec {

        /** Every Deliverables view's title: one view, whichever session has the keyboard. */
        public static final String TITLE = "Files written";

        @Override
        public String type() {
            return "deliverables";
        }
    }

    enum RunState { RUNNING, PASSED, FAILED, CANCELLED }

    /**
     * A command run: its output lives in the console store under {@code runId}. When it ends, {@code tests}
     * holds the test results found (root {@link TreeNode#NONE} when none) and {@code failures} the text of
     * each failed test by its name.
     *
     * @param panel the id of the panel the run was started from, "" when none; failures go to its session
     */
    record Console(long runId, String command, RunState state, int exitCode, long millis, TreeNode tests,
                   Map<String, String> failures, String panel) implements ViewSpec {
        public Console {
            Objects.requireNonNull(command, "command");
            panel = panel == null ? "" : panel;
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(tests, "tests");
            failures = Map.copyOf(failures);
        }

        public static Console running(final long runId, final String command) {
            return running(runId, command, "");
        }

        public static Console running(final long runId, final String command, final String panel) {
            return new Console(runId, command, RunState.RUNNING, -1, 0L, TreeNode.NONE, Map.of(), panel);
        }

        @Override
        public String type() {
            return "console";
        }
    }

    /**
     * A sub-agent's conversation as a session of its own (record 109): its blocks live in the transcript store under
     * {@link dev.marregui.comando.core.transcript.TranscriptRegistry#subagentKey}; {@code session} is the session that
     * started it, whose folder its links are read from; {@code state} says whether it is followed, or why no longer.
     */
    record Agent(String session, String toolUseId, String description, String state) implements ViewSpec {
        public Agent {
            Objects.requireNonNull(session, "session");
            Objects.requireNonNull(toolUseId, "toolUseId");
            description = description == null ? "" : description;
            state = state == null ? "" : state;
        }

        @Override
        public String type() {
            return "agent";
        }
    }
}
