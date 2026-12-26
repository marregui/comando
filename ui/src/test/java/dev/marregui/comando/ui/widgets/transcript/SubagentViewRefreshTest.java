package dev.marregui.comando.ui.widgets.transcript;

import java.awt.Component;
import java.awt.Container;
import java.awt.Point;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.text.Document;
import javax.swing.text.JTextComponent;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.Await;
import dev.marregui.comando.testkit.Swing;
import dev.marregui.comando.ui.widgets.markdown.MarkdownWidget;

import static org.assertj.core.api.Assertions.assertThat;

/// [MarkdownWidget] replaced by another document starts at its top; the same document refreshed keeps its place. Runs
/// off the EDT and steps it with `invokeAndWait`, so the widget's `invokeLater` runs between steps as in the
/// application.
/// - another document in the same view starts at its top
/// - the same document grown keeps the reader's place
/// - the page is rendered off the event thread, and only the newest shows
class SubagentViewRefreshTest {

    /// Two renders in one event leave the page as it was when the event ends; then the second shows, and the first,
    /// longer to render, never does.
    @Test
    void aPageIsRenderedOffTheEventThreadAndOnlyTheNewestShows() throws Exception {
        final MarkdownWidget w = Swing.onEdt(MarkdownWidget::new);
        final String inTheEvent = Swing.onEdt(() -> {
            w.render(new ViewSpec.Markdown(doc("first").repeat(20)));
            w.render(new ViewSpec.Markdown("# Newest\n"));
            return text(w);
        });
        assertThat(inTheEvent).as("no page yet when the event ends").doesNotContain("Newest");
        Await.until("a page", () -> Swing.onEdt(() -> !text(w).isBlank()));
        assertThat(Swing.onEdt(() -> text(w))).as("the first page to show").contains("Newest");
        Await.until("the older render ended", () -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> t.getName().contains("markdown-render")));
        Swing.onEdt(() -> null);
        assertThat(Swing.onEdt(() -> text(w))).contains("Newest").doesNotContain("Paragraph");
    }

    /// A different document rendered into the widget while the reader is at y 2000 scrolls to y 0.
    @Test
    void anotherDocumentInTheSameViewStartsAtItsTop() throws Exception {
        final AtomicReference<MarkdownWidget> w = new AtomicReference<>();
        final AtomicInteger before = new AtomicInteger();
        SwingUtilities.invokeAndWait(() -> {
            final MarkdownWidget widget = new MarkdownWidget();
            w.set(widget);
            widget.render(new ViewSpec.Markdown(doc("first")));
            final JScrollPane scroll = (JScrollPane) widget.component();
            scroll.setSize(600, 300);
            layoutTree(scroll);
        });
        pageShown(w.get(), "Paragraph 199 of first");
        SwingUtilities.invokeAndWait(() -> {
            final JScrollPane scroll = (JScrollPane) w.get().component();
            scroll.getViewport().setViewPosition(new Point(0, 2000)); // the reader is in the middle of the first
            before.set(scroll.getViewport().getViewPosition().y);
        });
        assertThat(before.get()).isEqualTo(2000);

        // a ShowView with the same title replaces an unpinned view of the same type: ViewTabs renders the same widget
        SwingUtilities.invokeAndWait(() -> {
            w.get().render(new ViewSpec.Markdown(doc("second, another document")));
            layoutTree(w.get().component());
        });
        pageShown(w.get(), "Paragraph 199 of second");

        final AtomicInteger y = new AtomicInteger();
        SwingUtilities.invokeAndWait(
                () -> y.set(((JScrollPane) w.get().component()).getViewport().getViewPosition().y));
        assertThat(y.get()).as("another document is read from its start").isZero();
    }

    /// The same document with a line appended keeps the reader at y 2000.
    @Test
    void theSameDocumentGrownKeepsTheReadersPlace() throws Exception {
        final AtomicReference<MarkdownWidget> w = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            final MarkdownWidget widget = new MarkdownWidget();
            w.set(widget);
            widget.render(new ViewSpec.Markdown(doc("first")));
            final JScrollPane scroll = (JScrollPane) widget.component();
            scroll.setSize(600, 300);
            layoutTree(scroll);
        });
        pageShown(w.get(), "Paragraph 199 of first");
        SwingUtilities.invokeAndWait(
                () -> ((JScrollPane) w.get().component()).getViewport().setViewPosition(new Point(0, 2000)));

        // a refresh of a followed sub-agent: the same start, more at the end
        SwingUtilities.invokeAndWait(() -> {
            w.get().render(new ViewSpec.Markdown(doc("first") + "One more step.\n"));
            layoutTree(w.get().component());
        });
        pageShown(w.get(), "One more step.");

        final AtomicInteger y = new AtomicInteger();
        SwingUtilities.invokeAndWait(
                () -> y.set(((JScrollPane) w.get().component()).getViewport().getViewPosition().y));
        assertThat(y.get()).as("the reader stays where it was").isEqualTo(2000);
    }

    private static void layoutTree(final Component c) {
        if (c instanceof Container k) {
            k.doLayout();
            for (final Component child : k.getComponents()) {
                layoutTree(child);
            }
        }
    }

    private static String doc(final String name) {
        final StringBuilder sb = new StringBuilder("# " + name + "\n\n");
        for (int i = 0; i < 200; i++) {
            sb.append("Paragraph ").append(i).append(" of ").append(name).append(".\n\n");
        }
        return sb.toString();
    }

    private static String text(final MarkdownWidget w) throws Exception {
        final Document page = ((JTextComponent) ((JScrollPane) w.component()).getViewport().getView()).getDocument();
        return page.getText(0, page.getLength());
    }

    /// Waits for the page that holds `text`, lays it out and lets the scrolls it queued run.
    private static void pageShown(final MarkdownWidget w, final String text) throws Exception {
        Await.until("the page with " + text, () -> Swing.onEdt(() -> text(w).contains(text)));
        SwingUtilities.invokeAndWait(() -> layoutTree(w.component()));
        SwingUtilities.invokeAndWait(() -> { });
    }
}
