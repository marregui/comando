package dev.marregui.comando.ui.kit.text;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import javax.swing.text.BadLocationException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

import static org.assertj.core.api.Assertions.assertThat;

/// [MarkdownPage] is Markdown rendered on any thread and shown on the EDT.
/// - Shown, it is the page the pane renders itself, its pictures sized for the pane that shows it.
/// - Text that reads like a picture's stand-in stays text.
/// - A page rendered under another theme than the one chosen when it is shown takes the theme chosen.
class MarkdownPageTest {

    private static final String TEXT = """
            # Report \\<stand-in:0>

            See `<stand-in:1>` and https://example.org/guide today.

            ![wide](wide.png)

            ```java
            int x = 1; // <stand-in:0>
            ```

            ```mermaid
            graph TD; A-->B
            ```
            """;

    /// A page rendered on the test's thread and shown by [RenderedMarkdown] has the HTML, shading and line anchors of
    /// the same text rendered on the EDT, its 2000 px picture no wider than the pane, and starts at the top.
    @Test
    void aPageRenderedOffTheEdtShowsAsOneThePaneRenders(@TempDir final Path dir) throws Exception {
        final Path wide = dir.resolve("wide.png");
        ImageIO.write(new BufferedImage(2000, 100, BufferedImage.TYPE_INT_RGB), "png", wide.toFile());
        final MarkdownHtml.Marks marks = new MarkdownHtml.Marks(Set.of(2), List.of(new int[]{2, 8}), true);
        final MarkdownHtml.Anchors anchors = MarkdownHtml.Anchors.gaps(Map.of(4, 30));
        LocalImages.install(dir.resolve("cache"));
        try {
            final CountDownLatch read = new CountDownLatch(1);
            if (LocalImages.current().picture(wide, read::countDown) instanceof LocalImages.Picture.Pending) {
                assertThat(read.await(10, TimeUnit.SECONDS)).isTrue();
            }
            final MarkdownPage page = MarkdownPage.render(TEXT, dir, marks, anchors);
            SwingUtilities.invokeAndWait(() -> {
                final RenderedMarkdown shown = new RenderedMarkdown();
                final HtmlPane own = new HtmlPane();
                own.setBorder(shown.pane().getBorder());
                own.setSize(500, 300);
                own.showPage(MarkdownPage.render(TEXT, dir, marks, anchors));
                shown.pane().setSize(500, 300);
                shown.pane().prepare(page, shown::show);
                assertThat(shown.pane().getText()).isEqualTo(own.getText())
                        .containsSubsequence("wide.png\"", "graph TD; A--&gt;B").doesNotContain("width=\"2000\"");
                assertThat(textOf(shown.pane())).as("text like a stand-in stays text")
                        .contains("Report <stand-in:0>").contains("<stand-in:1>").contains("// <stand-in:0>");
                assertThat(shown.pane().getCaretPosition()).isZero();
            });
        } finally {
            LocalImages.install(null);
        }
    }

    /// Code coloured under one theme, shown once another is chosen, is in the colours of the one chosen.
    @Test
    void aPageRenderedBeforeAnotherThemeWasChosenTakesTheThemeChosen() throws Exception {
        final String code = "```java\nint x = 1;\n```\n";
        SwingUtilities.invokeAndWait(() -> {
            Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            try {
                final MarkdownPage page =
                        MarkdownPage.render(code, null, MarkdownHtml.Marks.NONE, MarkdownHtml.Anchors.NONE);
                final HtmlPane before = new HtmlPane();
                before.showPage(page);
                Theme.choose(Ground.FOG, Tint.SLATE_INK);
                final HtmlPane shown = new HtmlPane();
                shown.showPage(page);
                final HtmlPane own = new HtmlPane();
                own.setMarkdown(code);
                assertThat(own.getText()).as("the two themes' colours differ").isNotEqualTo(before.getText());
                assertThat(shown.getText()).isEqualTo(own.getText());
            } finally {
                Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
            }
        });
    }

    private static String textOf(final HtmlPane pane) {
        try {
            return pane.getDocument().getText(0, pane.getDocument().getLength());
        } catch (final BadLocationException e) {
            throw new IllegalStateException(e);
        }
    }
}
