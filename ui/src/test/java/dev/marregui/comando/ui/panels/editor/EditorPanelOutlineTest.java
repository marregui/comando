package dev.marregui.comando.ui.panels.editor;

import java.awt.Component;
import java.awt.Container;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.schema.SchemaRegistry;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.theme.SidebarLook;
import dev.marregui.comando.ui.kit.theme.Theme;

import static org.assertj.core.api.Assertions.assertThat;

/// The outline pane of [EditorPanel]: a Markdown document's headings at the right of its panel.
/// - lists the headings with the ids the rendered page gives them, skipping fenced code and front matter
/// - re-reads the headings after typing pauses
/// - the Outline button toggles the pane and reports the choice for the next panel
/// - the pane takes room only while the text has headings: the first one brings it, the last one's end takes it away
/// - a double click on a heading puts its line at the top; a single click does nothing; Enter goes to the one selected
/// - the pane uses the sidebar's colours
/// - text that does not render as a page has no outline
class EditorPanelOutlineTest {

    private static final String DOC = """
            ---
            name: plan
            ---
            # Plan

            Intro.

            ## Scope

            ```
            # not a heading
            ```

            ## Scope
            ### Detail
            """;

    /// The outline of a document with front matter, a fenced `#` line and a repeated heading lists four sections whose
    /// ids (`scope`, `scope-1`) match those [MarkdownHtml#render] writes; typing a heading adds it, and each click on
    /// the button toggles the pane and reports the new choice.
    @Test
    void theOutlineListsTheHeadingsWithTheRenderedPagesIdsAndItsButtonRemembersTheChoice() throws Exception {
        final List<Boolean> kept = new CopyOnWriteArrayList<>();
        final EditorPanel p = panel("plan.md", Path.of("/d/plan.md"), DOC);
        SwingUtilities.invokeAndWait(() -> p.outline(false, kept::add));
        assertThat(button(p).isVisible()).as("a Markdown document has the button").isTrue();
        assertThat(p.outlineShows()).isFalse();

        SwingUtilities.invokeAndWait(() -> button(p).doClick());
        assertThat(kept).as("the next panel opens the same way").containsExactly(true);
        Awaitility.await("the headings read").atMost(Duration.ofSeconds(5))
                .until(() -> p.outlinePane().sections().size() == 4);
        assertThat(p.outlinePane().sections()).containsExactly(
                new MarkdownHtml.Section(1, "Plan", "plan", 3),
                new MarkdownHtml.Section(2, "Scope", "scope", 7),
                new MarkdownHtml.Section(2, "Scope", "scope-1", 13),
                new MarkdownHtml.Section(3, "Detail", "detail", 14));
        final String html = MarkdownHtml.render(DOC);
        assertThat(html).as("the ids the rendered page gives")
                .contains("id=\"plan\"", "id=\"scope\"", "id=\"scope-1\"", "id=\"detail\"");

        // typing changes the headings: read again once it pauses
        SwingUtilities.invokeAndWait(() -> p.editor().area().append("## Added\n"));
        Awaitility.await("read again").atMost(Duration.ofSeconds(5))
                .until(() -> p.outlinePane().sections().stream().anyMatch(s -> s.text().equals("Added")));
        assertThat(onEdt(p::outlineShows)).isTrue();

        SwingUtilities.invokeAndWait(() -> button(p).doClick());
        assertThat(p.outlineShows()).isFalse();
        assertThat(kept).containsExactly(true, false);
    }

    /// A double click on the last heading of a long document moves the caret to that heading's line; a single click
    /// leaves the caret at line 0.
    @Test
    void aDoubleClickOnAHeadingPutsItsLineAtTheTopOfTheText() throws Exception {
        final EditorPanel p = panel("plan.md", Path.of("/d/plan.md"), DOC + "\nfiller\n".repeat(200) + "## Far\n");
        SwingUtilities.invokeAndWait(() -> {
            p.outline(true, _ -> { });
            p.edit();
            p.setSize(900, 300);
            p.validate();
        });
        Awaitility.await("the headings read").atMost(Duration.ofSeconds(5))
                .until(() -> p.outlinePane().sections().stream().anyMatch(s -> s.text().equals("Far")));
        final int far = p.outlinePane().sections().size() - 1;
        final int line = p.outlinePane().sections().get(far).line();
        SwingUtilities.invokeAndWait(() -> {
            final JList<MarkdownHtml.Section> list = p.outlinePane().list();
            list.setSize(200, 400);
            final Rectangle r = list.getCellBounds(far, far);
            list.dispatchEvent(new MouseEvent(list, MouseEvent.MOUSE_CLICKED, 0, 0, r.x + 5, r.y + 2, 1, false,
                    MouseEvent.BUTTON1));
        });
        assertThat(p.editor().area().getCaretLineNumber()).as("a single click goes nowhere").isZero();
        SwingUtilities.invokeAndWait(() -> {
            final JList<MarkdownHtml.Section> list = p.outlinePane().list();
            final Rectangle r = list.getCellBounds(far, far);
            list.dispatchEvent(new MouseEvent(list, MouseEvent.MOUSE_CLICKED, 0, 0, r.x + 5, r.y + 2, 2, false,
                    MouseEvent.BUTTON1));
        });
        assertThat(p.editor().area().getCaretLineNumber()).isEqualTo(line);
    }

    /// Enter on the heading selected goes to it, as a double click does, and as Enter opens what the folder tabs' and
    /// the Changes view's lists select; with nothing selected it goes nowhere.
    @Test
    void enterOnTheHeadingSelectedGoesToIt() throws Exception {
        final List<MarkdownHtml.Section> opened = new CopyOnWriteArrayList<>();
        SwingUtilities.invokeAndWait(() -> {
            final OutlinePane o = new OutlinePane();
            o.onOpen(opened::add);
            o.show(List.of(new MarkdownHtml.Section(1, "Plan", "plan", 3),
                    new MarkdownHtml.Section(2, "Scope", "scope", 7)));
            final JList<MarkdownHtml.Section> list = o.list();
            final Object key = list.getInputMap(JComponent.WHEN_FOCUSED)
                    .get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0));
            list.clearSelection();
            list.getActionMap().get(key).actionPerformed(null);
            list.setSelectedIndex(1);
            list.getActionMap().get(key).actionPerformed(null);
        });
        assertThat(opened).extracting(MarkdownHtml.Section::text).containsExactly("Scope");
    }

    /// [OutlinePane]'s list and pane use the theme ground, the sidebar text colour and the tint's selection colours.
    @Test
    void theOutlineIsInTheSidebarsLook() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final OutlinePane o = new OutlinePane();
            final JList<?> l = o.list();
            assertThat(l.getBackground()).as("the theme's ground").isEqualTo(Theme.ground());
            assertThat(l.getForeground()).as("ivory names").isEqualTo(SidebarLook.TEXT);
            assertThat(l.getSelectionBackground()).as("a band of the tint").isEqualTo(Theme.tint().tableHeadGround());
            assertThat(l.getSelectionForeground()).as("the name in its highlight").isEqualTo(Theme.tint().highlight);
            assertThat(o.component().getBackground()).as("the pane's ground").isEqualTo(Theme.ground());
        });
    }

    /// With the outline on, text with no heading gives the panel's whole width to the text and the button says why;
    /// typing the first heading brings the pane, removing it takes the pane away, and the choice stays on throughout.
    @Test
    void thePaneTakesRoomOnlyWhileTheTextHasHeadings() throws Exception {
        final List<Boolean> kept = new CopyOnWriteArrayList<>();
        final EditorPanel p = panel("notes.md", Path.of("/d/notes.md"), "Just a line.\n");
        SwingUtilities.invokeAndWait(() -> p.outline(false, kept::add));
        SwingUtilities.invokeAndWait(() -> button(p).doClick());
        Awaitility.await("the button says so").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> EditorPanel.NO_HEADINGS.equals(button(p).getToolTipText())));
        assertThat(onEdt(p::outlineShows)).as("no heading: nothing to show").isFalse();

        SwingUtilities.invokeAndWait(() -> p.editor().area().append("# First\n"));
        Awaitility.await("the first heading").atMost(Duration.ofSeconds(5)).until(() -> onEdt(p::outlineShows));
        assertThat(onEdt(() -> button(p).getToolTipText())).isEqualTo("Hide the outline");

        SwingUtilities.invokeAndWait(() -> p.editor().area().setText("Just a line.\n"));
        Awaitility.await("the last heading gone").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> !p.outlineShows()));
        assertThat(kept).as("the choice is the user's, not the text's").containsExactly(true);
    }

    /// A `.sql` file hides the Outline button and shows no outline even when the outline is wanted.
    @Test
    void textThatDoesNotRenderAsAPageHasNoOutline() throws Exception {
        final EditorPanel p = panel("query.sql", Path.of("/d/query.sql"), "select 1;\n");
        SwingUtilities.invokeAndWait(() -> p.outline(true, _ -> { }));
        assertThat(button(p).isVisible()).isFalse();
        assertThat(p.outlineShows()).as("wanted, but a SQL file is no page").isFalse();
    }

    private static EditorPanel panel(final String title, final Path file, final String text) throws Exception {
        final EditorPanel[] p = new EditorPanel[1];
        SwingUtilities.invokeAndWait(() -> {
            p[0] = new EditorPanel(new PanelState(new PanelId(title), title, "", ""), _ -> { }, new SchemaRegistry());
            p[0].editor().load(text);
            p[0].file(file, true);
            p[0].setSize(900, 600);
            p[0].doLayout();
        });
        return p[0];
    }

    private static JButton button(final EditorPanel p) {
        return find(p, "Outline");
    }

    private static JButton find(final Container c, final String name) {
        for (final Component k : c.getComponents()) {
            if (k instanceof JButton b && name.equals(b.getAccessibleContext().getAccessibleName())) {
                return b;
            }
            if (k instanceof Container sub) {
                final JButton f = find(sub, name);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }

    private static <T> T onEdt(final Supplier<T> read) throws Exception {
        final AtomicReference<T> value = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> value.set(read.get()));
        return value.get();
    }
}
