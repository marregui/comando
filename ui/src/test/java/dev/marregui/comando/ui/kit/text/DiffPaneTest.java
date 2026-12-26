package dev.marregui.comando.ui.kit.text;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [DiffPane] shows two texts as a unified diff.
/// - Texts too different to match line by line in the time the EDT can give are shown as one replaced by the other,
///   and the pane says so.
class DiffPaneTest {

    /// Two texts of 10,000 lines that share only the middle one: matching them takes some 200 million steps, far past
    /// the time given, so the shared line is shown removed and added rather than kept, and the last line says why.
    @Test
    void longTextsWithLittleInCommonAreShownAsReplaced() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            final DiffPane pane = new DiffPane();
            pane.show("notes.txt", lines("old"), lines("new"));
            assertThat(pane.area().getText()).contains("\n-shared\n", "\n+shared\n").doesNotContain("\n shared\n")
                    .endsWith("\n(too many differences to match line by line: compared as a whole)\n");
        });
    }

    private static String lines(final String word) {
        return IntStream.range(0, 10_000).mapToObj(i -> i == 5_000 ? "shared" : word + ' ' + i)
                .collect(Collectors.joining("\n"));
    }
}
