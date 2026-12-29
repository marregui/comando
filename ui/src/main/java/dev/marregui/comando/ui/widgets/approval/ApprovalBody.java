package dev.marregui.comando.ui.widgets.approval;

import java.awt.Dimension;
import javax.swing.JComponent;
import javax.swing.JScrollPane;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;

import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.format.Json;
import dev.marregui.comando.ui.kit.text.DiffPane;
import dev.marregui.comando.ui.kit.text.Diffs;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.MarkdownPage;

/** What a card shows of its request, by the request's kind: a plan rendered, a statement, a command, an edit's diff. */
final class ApprovalBody {

    private ApprovalBody() {
    }

    /** What {@code a} asks to do, read from its input {@code in}; a question's body is a {@link QuestionsBody}. */
    static JComponent of(final Approval a, final JsonNode in) {
        return switch (a.kind()) {
            case QUESTION -> throw new IllegalArgumentException(
                    "a question has a body of its own [id=" + a.id() + ']');
            case PLAN -> plan(in);
            case SQL_WRITE -> code(in.path("sql").asString(""), "sql", 8);
            // what the agent would weaken, then the connection as it would be saved
            case CONNECTION -> code(Json.pretty(in), "json", 10);
            // what would be typed, as the shell would read it
            case TERMINAL -> code(in.path("text").asString(""), "sh", 8);
            case TOOL -> tool(a, in);
        };
    }

    static boolean isWrite(final Approval a) {
        return a.kind() == ApprovalKind.TOOL && a.toolName().equals("Write");
    }

    private static JComponent plan(final JsonNode in) {
        final HtmlPane plan = new HtmlPane();
        final String text = in.path("plan").asString("");
        // the text as written until its page is rendered: a card that can be approved says what it asks
        plan.setHtml("<pre>" + MarkdownHtml.escape(text) + "</pre>");
        plan.setCaretPosition(0);
        UiErrands.start("plan-render", () -> {
            final MarkdownPage page =
                    MarkdownPage.render(text, null, MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE);
            Edt.later(() -> plan.prepare(page, ready -> {
                plan.show(ready);
                plan.setCaretPosition(0);
            }));
        });
        final JScrollPane sp = new JScrollPane(plan);
        sp.setPreferredSize(new Dimension(400, 260));
        return sp;
    }

    private static JComponent tool(final Approval a, final JsonNode in) {
        if (isWrite(a)) {
            // sixteen lines stand as tall as the tallest diff, so a Write's card keeps its height
            return code(Diffs.writtenText(in), extension(in.path("file_path").asString("")), 16);
        }
        final Diffs.Edit edit = Diffs.edit(a.toolName(), in);
        if (edit != null) {
            return diff(edit.path(), edit.before(), edit.after());
        }
        return a.toolName().equals("Bash") ? code(in.path("command").asString("") + describe(in), "sh", 10)
                : code(Json.pretty(in), "json", 12);
    }

    private static String describe(final JsonNode in) {
        final String d = in.path("description").asString("");
        return d.isEmpty() ? "" : "\n# " + d;
    }

    /** What follows the last dot of {@code path}'s file name, or the whole name: what {@link #code} colours by. */
    private static String extension(final String path) {
        final String name = path.substring(path.lastIndexOf('/') + 1);
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static JComponent code(final String text, final String syntax, final int maxLines) {
        final RSyntaxTextArea area = Editors.viewer(syntax);
        area.setText(text);
        area.setCaretPosition(0);
        area.setLineWrap(true);
        final int lines = Math.min(maxLines, Math.max(1, area.getLineCount()));
        final JScrollPane sp = new JScrollPane(area);
        sp.setPreferredSize(new Dimension(400, lines * area.getLineHeight() + 12));
        return sp;
    }

    private static JComponent diff(final String path, final String before, final String after) {
        final DiffPane d = new DiffPane();
        d.show(path, before, after);
        final JComponent c = d.component();
        c.setPreferredSize(new Dimension(400, Math.min(320, d.area().getLineCount() * d.area().getLineHeight() + 12)));
        return c;
    }
}
