package dev.marregui.comando.ui.widgets.text;

import java.awt.BorderLayout;
import java.awt.Point;
import java.awt.Rectangle;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.fife.ui.rtextarea.RTextScrollPane;

import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.Widget;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Copyable;
import dev.marregui.comando.ui.contract.capability.Searchable;
import dev.marregui.comando.ui.contract.capability.Zoomable;
import dev.marregui.comando.ui.kit.action.ToolButton;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.TextSearch;
import dev.marregui.comando.ui.kit.theme.Theme;

/** A file or text, read-only, highlighted by type, scrolled to a line. */
public final class TextWidget implements Widget<ViewSpec.Text>, Searchable, Copyable, Zoomable {

    private final RSyntaxTextArea area = Editors.viewer("");
    private final RTextScrollPane scroll = Editors.scroll(area, true);
    private final TextSearch search = new TextSearch(area);
    private final JPanel root = new JPanel(new BorderLayout());
    private final JPanel header = new JPanel(new BorderLayout());
    private final JLabel pathLabel = new JLabel();
    private final JButton openInPanel;
    private Path file;
    private int line;

    /** A text view whose file {@code opener} opens in a panel at the line shown; null offers none. */
    public TextWidget(final Opener opener) {
        header.setBorder(BorderFactory.createEmptyBorder(2, Theme.GAP, 2, Theme.GAP));
        pathLabel.setForeground(Theme.MUTED);
        openInPanel = ToolButton.of("open-file", "Open in a panel", () -> {
            if (file != null) {
                opener.open(file, line);
            }
        });
        openInPanel.setVisible(opener != null);
        header.add(pathLabel, BorderLayout.CENTER);
        header.add(openInPanel, BorderLayout.EAST);
        root.add(header, BorderLayout.NORTH);
        root.add(scroll, BorderLayout.CENTER);
        Capabilities.mark(root, this);
    }

    @Override
    public JComponent component() {
        return root;
    }

    /** The view's path; null for none, or for text no file system can name, which then shows without its header. */
    private static Path path(final String path) {
        try {
            return path.isEmpty() ? null : Path.of(path);
        } catch (final InvalidPathException e) {
            return null;
        }
    }

    /**
     * Shows the text scrolled to its line, also when the same file at the same line is opened again. The file shown
     * read again after it changed on disk ({@link ViewSpec.Text#reread}) keeps the reader where it was.
     */
    @Override
    public void render(final ViewSpec.Text view) {
        final Path p = path(view.path());
        final Path before = file;
        final boolean reread = view.reread() && before != null && before.equals(p) && line == view.line();
        final Point at = scroll.getViewport().getViewPosition();
        final int caret = area.getCaretPosition();
        file = p != null && p.isAbsolute() ? p : null;
        line = view.line();
        header.setVisible(file != null);
        pathLabel.setText(file == null ? "" : Labels.shortPath(file.toString()) + (line > 0 ? ":" + line : ""));
        area.setSyntaxEditingStyle(Editors.styleFor(view.syntax()));
        area.setText(view.text());
        area.removeAllLineHighlights();
        final int line = view.line();
        if (reread) {
            if (line > 0 && line <= area.getLineCount()) {
                highlight(line);
            }
            area.setCaretPosition(Math.min(caret, area.getDocument().getLength()));
            SwingUtilities.invokeLater(() -> scroll.getViewport().setViewPosition(at));
            return;
        }
        if (line > 0 && line <= area.getLineCount()) {
            try {
                final int offset = area.getLineStartOffset(line - 1);
                area.setCaretPosition(offset);
                highlight(line);
                SwingUtilities.invokeLater(() -> {
                    try {
                        final Rectangle r = area.modelToView2D(offset).getBounds();
                        r.y = Math.max(0, r.y - scroll.getViewport().getHeight() / 3);
                        r.height = scroll.getViewport().getHeight();
                        area.scrollRectToVisible(r);
                    } catch (final BadLocationException ignore) {
                        // the text changed between render and scroll; the next render scrolls again
                    }
                });
            } catch (final BadLocationException e) {
                area.setCaretPosition(0);
            }
        } else {
            area.setCaretPosition(0);
        }
    }

    @Override
    public int find(final String text, final boolean forward) {
        return search.find(text, forward);
    }

    @Override
    public void clearFind() {
        search.clear();
    }

    @Override
    public void rewindFind() {
        search.rewind();
    }

    @Override
    public String copyText() {
        final String s = area.getSelectedText();
        return s != null ? s : area.getText();
    }

    /** A selection is part of the text, so there is something to copy when the text is not empty. */
    @Override
    public boolean canCopy() {
        return area.getDocument().getLength() > 0;
    }

    @Override
    public void zoom(final int steps) {
        area.setFont(area.getFont().deriveFont(Zoomable.clampSize(area.getFont().getSize2D() + steps)));
    }

    @Override
    public void resetZoom() {
        area.setFont(Theme.mono());
    }

    /** Marks {@code line} (1-based, within the text) as the line the view was opened at. */
    private void highlight(final int line) {
        try {
            area.addLineHighlight(line - 1, Theme.withAlpha(Theme.tint().body, 60));
        } catch (final BadLocationException _) {
            // the line was checked against the text just set; nothing to mark otherwise
        }
    }

    /** Opens a file in comando's editor, in a panel, the caret at {@code line}; 0 for its start. */
    @FunctionalInterface
    public interface Opener {

        void open(Path file, int line);
    }
}
