package dev.marregui.comando.ui.panels.editor;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Window;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.SwingUtilities;

import dev.marregui.comando.ui.kit.async.Debouncer;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;

/**
 * Lays out the panel's body with the document's outline (record 113): the text or the preview alone, or beside the
 * outline of its headings at the right while the user wants it and the text renders as a page; the headings are read
 * again as the text changes. Owns the header's Outline button. EDT only.
 */
final class OutlineSide {

    /** Shows or hides the document's outline at the right; shown where the text renders as a page. */
    private final JButton button = EditorPanel.iconButton();
    private final OutlinePane outline = new OutlinePane();
    /** The text or the preview at the left, the outline at the right, while the outline shows. */
    private final JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
    /** What the panel's body holds: the text or the preview, alone or beside the outline. */
    private final JPanel body = new JPanel(new BorderLayout());
    /** The text or the preview, as the panel's cards show them. */
    private final JPanel center;
    /** Whether the text renders as Markdown, which has an outline of its headings. */
    private final BooleanSupplier rendersMarkdown;
    /** The panel's text now. */
    private final Supplier<String> text;
    /** Reads the headings again once typing pauses. */
    private final Debouncer outlineWait = new Debouncer(EditorPanel.OUTLINE_WAIT_MILLIS, this::readOutline);
    /** Whether the user wants the outline in this panel; it shows only where the text renders as a page. */
    private boolean outlineWanted;
    /** Hears the user show or hide the outline, so the next panel opens the same way. */
    private Consumer<Boolean> outlineKept = on -> { };
    /** The text read for the outline last, so a read already under way for older text is not shown. */
    private String outlineText;

    OutlineSide(
            final JPanel center,
            final BooleanSupplier rendersMarkdown,
            final Supplier<String> text,
            final Consumer<MarkdownHtml.Section> goTo
    ) {
        this.center = center;
        this.rendersMarkdown = rendersMarkdown;
        this.text = text;
        button.setIcon(Icons.get("outline"));
        button.getAccessibleContext().setAccessibleName("Outline");
        showButton();
        button.addActionListener(e -> {
            outlineWanted = !outlineWanted;
            outlineKept.accept(outlineWanted);
            layOut();
        });
        outline.onOpen(goTo);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setContinuousLayout(true);
        // the outline at the right, beside the tools' button that shows it; a wider panel widens the text
        split.setResizeWeight(1);
        body.add(center, BorderLayout.CENTER);
    }

    /** The header's Outline button. */
    JButton button() {
        return button;
    }

    /** The panel's body: the text or the preview, alone or beside the outline. */
    JPanel body() {
        return body;
    }

    OutlinePane pane() {
        return outline;
    }

    /** The outline as the user wants it, and {@code keep} hears each change of it in this panel. */
    void want(final boolean wanted, final Consumer<Boolean> keep) {
        outlineWanted = wanted;
        outlineKept = keep;
        layOut();
    }

    /** Whether the outline shows: wanted, the text renders as a page, and it has headings. */
    boolean shows() {
        return body.getComponentCount() > 0 && body.getComponent(0) == split;
    }

    /** Lays the body out as the outline stands, and reads the headings when it follows the text. */
    void layOut() {
        placeOutline();
        if (outlineReads()) {
            readOutline();
        }
    }

    /** The text changed: the outline reads its headings again once typing pauses, while it follows the text. */
    void soon() {
        if (outlineReads()) {
            outlineWait.request();
        }
    }

    /** Whether the outline follows the text: wanted, and the text renders as a page. */
    private boolean outlineReads() {
        return outlineWanted && rendersMarkdown.getAsBoolean();
    }

    /** Puts the outline beside the text or the preview while it follows a text that has headings, else removes it. */
    private void placeOutline() {
        final boolean on = outlineReads() && !outline.sections().isEmpty();
        showButton();
        if (on == shows()) {
            return;
        }
        final Component typing = keyboardInCenter();
        body.removeAll();
        if (on) {
            split.setLeftComponent(center);
            split.setRightComponent(outline.component());
            body.add(split, BorderLayout.CENTER);
            placeDivider();
        } else {
            body.add(center, BorderLayout.CENTER);
        }
        body.revalidate();
        body.repaint();
        if (typing != null) {
            typing.requestFocusInWindow();
        }
    }

    /** What has the window's keyboard in the text or the preview, which a move loses; null when it is elsewhere. */
    private Component keyboardInCenter() {
        final Window window = SwingUtilities.getWindowAncestor(body);
        final Component owner = window == null ? null : window.getMostRecentFocusOwner();
        return owner != null && SwingUtilities.isDescendingFrom(owner, center) ? owner : null;
    }

    /** The outline {@link EditorPanel#OUTLINE_WIDTH} wide at the split's right, once the split has a width. */
    private void placeDivider() {
        if (split.getWidth() > 0) {
            final int width = EditorPanel.OUTLINE_WIDTH;
            split.setDividerLocation(Math.max(0, split.getWidth() - width - split.getDividerSize()));
            return;
        }
        split.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                if (split.getWidth() > 0) {
                    split.removeComponentListener(this);
                    placeDivider();
                }
            }
        });
    }

    private void showButton() {
        button.setToolTipText(outlineReads() && outline.sections().isEmpty() ? EditorPanel.NO_HEADINGS
                : outlineWanted ? "Hide the outline"
                : "Show the document's outline: a double click on a heading goes to it");
    }

    /** Reads the headings off the EDT and lists them, unless the text changed again meanwhile. */
    private void readOutline() {
        final String now = text.get();
        outlineText = now;
        UiErrands.start("outline", () -> {
            final List<MarkdownHtml.Section> sections = MarkdownHtml.sections(now);
            Edt.later(() -> {
                if (now.equals(outlineText)) {
                    outline.show(sections);
                    placeOutline();
                }
            });
        });
    }
}
