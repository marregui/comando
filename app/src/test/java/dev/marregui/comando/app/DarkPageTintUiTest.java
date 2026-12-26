package dev.marregui.comando.app;

import java.awt.Color;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.text.Element;
import javax.swing.text.ElementIterator;
import javax.swing.text.StyleConstants;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLDocument;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

import static org.assertj.core.api.Assertions.assertThat;

/// A rendered Markdown page in a window takes another tint at once, as the transcript does. It listens only while it is
/// in a window, which needs a display, so this runs in `./gradlew :app:uiTest`.
/// - a page shown in a window is drawn again in a newly chosen tint
/// - a page taken out of its window no longer follows the tint
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class DarkPageTintUiTest {

    /// Choosing another tint redraws a page shown in a window in that tint; once the page is removed from the window, a
    /// further tint change leaves it as it was.
    @Test
    void aShownPageIsDrawnAgainInTheTintChosenAndOneTakenOutOfItsWindowNoMore() throws Exception {
        final AtomicReference<JFrame> frame = new AtomicReference<>();
        final HtmlPane pane = new HtmlPane();
        try {
            SwingUtilities.invokeAndWait(() -> {
                pane.setMarkdown("# Result\n\nDone.");
                final JFrame f = new JFrame("dark page");
                f.setUndecorated(true);
                f.setAutoRequestFocus(false);
                f.add(pane);
                f.setBounds(-5_000, 0, 400, 200);
                f.setVisible(true);
                frame.set(f);
            });
            assertThat(headingColour(pane)).isEqualTo(Tint.TREASURE.body);
            SwingUtilities.invokeAndWait(() -> Theme.tint(Tint.CHAMPAGNE));
            assertThat(headingColour(pane)).as("drawn again at once").isEqualTo(Tint.CHAMPAGNE.body);

            SwingUtilities.invokeAndWait(() -> frame.get().remove(pane));
            SwingUtilities.invokeAndWait(() -> Theme.tint(Tint.YELLOW));
            assertThat(headingColour(pane)).as("out of its window, it no longer listens")
                    .isEqualTo(Tint.CHAMPAGNE.body);
        } finally {
            SwingUtilities.invokeAndWait(() -> {
                Theme.tint(Tint.TREASURE);
                if (frame.get() != null) {
                    frame.get().dispose();
                }
            });
        }
    }

    /** The colour the page's first heading is drawn in, as its style sheet resolves it. */
    private static Color headingColour(final HtmlPane pane) throws Exception {
        final AtomicReference<Color> out = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            final HTMLDocument doc = (HTMLDocument) pane.getDocument();
            final ElementIterator it = new ElementIterator(doc);
            for (Element e = it.next(); e != null; e = it.next()) {
                if (e.getAttributes().getAttribute(StyleConstants.NameAttribute) == HTML.Tag.H1) {
                    out.set(doc.getStyleSheet().getForeground(doc.getStyleSheet().getRule(HTML.Tag.H1, e)));
                    return;
                }
            }
        });
        return out.get();
    }
}
