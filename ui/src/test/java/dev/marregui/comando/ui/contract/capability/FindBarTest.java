package dev.marregui.comando.ui.contract.capability;

import javax.swing.JLabel;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.testkit.Swing;

import static org.assertj.core.api.Assertions.assertThat;

/// [FindBar] says beside its field how many matches the view it searches has.
/// - a view that searched only a part of its content has that part named after the count
class FindBarTest {

    /// The count alone for a view that searches everything, the count and the part for one that does not.
    @Test
    void theCountNamesThePartSearched() throws Exception {
        assertThat(said(3, "")).isEqualTo("3 matches");
        assertThat(said(1, "in the first 10 rows")).isEqualTo("1 match in the first 10 rows");
        assertThat(said(0, "in the first 10 rows")).isEqualTo("no matches in the first 10 rows");
    }

    private static String said(final int matches, final String scope) throws Exception {
        return Swing.onEdt(() -> {
            final FindBar bar = new FindBar();
            bar.open(new Searchable() {
                @Override
                public int find(final String text, final boolean forward) {
                    return matches;
                }

                @Override
                public String findScope() {
                    return scope;
                }

                @Override
                public void clearFind() {
                }
            }, "x");
            return Swing.<JLabel>find(bar, JLabel.class, _ -> true).getText();
        });
    }
}
