package dev.marregui.comando.ui.panels;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.States;

import static org.assertj.core.api.Assertions.assertThat;

/// [StatusBar]'s notice label and the [Notice] target it goes to.
/// - a notice with a target goes there on click, and its tooltip says so
/// - a notice without a target opens the recent notices on click
/// - a notice's kind and key come from its target, and the key may hold a colon
/// - a state change draws only the part of the bar that reads what changed
class StatusBarNoticeTest {

    /// A notice with a log target runs the resolved action on click and its tooltip says "click to go there"; a notice
    /// without a target says only "click for recent notices".
    @Test
    void aClickOnANoticeGoesWhereItIsAboutAndItsTooltipSaysSo() throws Exception {
        final List<String> went = new CopyOnWriteArrayList<>();
        final StatusBar bar = new StatusBar(_ -> {
        }, n -> n.kind().equals("log") ? Optional.of(() -> went.add(n.key())) : Optional.empty());
        final Notice stall = new Notice(Notice.Level.WARN,
                "The window stopped responding for 1.2 s; click to see where in the log", 5L,
                Notice.log(1_234L));
        final AppState s = States.twoPanels().withNotices(stall, List.of(stall));
        SwingUtilities.invokeAndWait(() -> bar.render(s));
        assertThat(bar.noticeLabel().getToolTipText()).contains("click to go there, right-click for recent notices");

        SwingUtilities.invokeAndWait(() -> bar.goTo(stall));
        assertThat(went).containsExactly("1234");

        final Notice saved = new Notice(Notice.Level.INFO, "Saved notes", 6L);
        SwingUtilities.invokeAndWait(() -> bar.render(s.withNotices(saved, List.of(stall, saved))));
        assertThat(bar.noticeLabel().getToolTipText()).as("nothing to go to: the click opens the recent notices")
                .contains("click for recent notices").doesNotContain("go there");
    }

    /// A text put on the notice label stays when only the sessions change, and one put on the work label stays when
    /// only the notice changes; the change each reads draws it again.
    @Test
    void aStateChangeDrawsOnlyThePartThatReadsIt() throws Exception {
        final StatusBar bar = new StatusBar(_ -> {
        }, _ -> Optional.empty());
        final AppState s = States.twoPanels();
        final Notice saved = new Notice(Notice.Level.INFO, "Saved notes", 6L);
        SwingUtilities.invokeAndWait(() -> {
            bar.render(s);
            bar.noticeLabel().setText("mark");
            bar.workLabel().setText("mark");
            final AppState sessions = s.withSessions(new ArrayList<>(s.sessions()));
            bar.render(sessions);
            assertThat(bar.noticeLabel().getText()).as("the notice did not change").isEqualTo("mark");
            assertThat(bar.workLabel().getText()).as("the sessions changed").isNotEqualTo("mark");

            bar.workLabel().setText("mark");
            bar.render(sessions.withNotices(saved, List.of(saved)));
            assertThat(bar.noticeLabel().getText()).as("the notice changed").contains("Saved notes");
            assertThat(bar.workLabel().getText()).as("neither runs, sessions nor approvals changed").isEqualTo("mark");
        });
    }

    /// [Notice#log] gives kind `log` and the offset as key, [Notice#panel] keeps a colon in its key, and [Notice#NONE]
    /// has an empty kind and key.
    @Test
    void aNoticeNamesItsKindAndKey() {
        final Notice n = new Notice(Notice.Level.WARN, "x", 1L, Notice.log(42L));
        assertThat(n.kind()).isEqualTo("log");
        assertThat(n.key()).isEqualTo("42");
        assertThat(new Notice(Notice.Level.INFO, "x", 1L, Notice.panel("a:b")).key()).as("a key may hold a colon")
                .isEqualTo("a:b");
        assertThat(Notice.NONE.kind()).isEmpty();
        assertThat(Notice.NONE.key()).isEmpty();
    }
}
