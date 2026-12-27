package dev.marregui.comando.ui.widgets.markdown;

import java.time.Duration;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.text.HtmlPane;

import static org.assertj.core.api.Assertions.assertThat;

/// [MarkdownWidget] shows a text whose rendering fails as it was written.
class MarkdownWidgetTest {

    /// The renderer ends in an error, as on a text nested too deeply: the view is not left blank, it says that the text
    /// is not rendered and shows it, its markup as text.
    @Test
    void aTextThatCannotBeRenderedIsShownAsWritten() throws Exception {
        final MarkdownWidget[] widget = new MarkdownWidget[1];
        SwingUtilities.invokeAndWait(() -> {
            widget[0] = new MarkdownWidget();
            widget[0].renderer = _ -> {
                throw new StackOverflowError("nested too deeply");
            };
            widget[0].render(new ViewSpec.Markdown("# Title <b>", ""));
        });
        final HtmlPane pane = (HtmlPane) ((JScrollPane) widget[0].component()).getViewport().getView();
        final String[] shown = {""};
        // the widget throws the error again on its own thread once the text shows: not a failure of this wait
        Awaitility.await("the text as written").dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> {
                    SwingUtilities.invokeAndWait(() -> shown[0] = text(pane));
                    assertThat(shown[0]).contains("Not rendered").contains("# Title <b>");
                });
    }

    private static String text(final HtmlPane pane) {
        try {
            return pane.getDocument().getText(0, pane.getDocument().getLength());
        } catch (final BadLocationException e) {
            throw new IllegalStateException(e);
        }
    }
}
