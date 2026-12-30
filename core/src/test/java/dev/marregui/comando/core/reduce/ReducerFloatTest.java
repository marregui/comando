package dev.marregui.comando.core.reduce;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

import static dev.marregui.comando.testkit.States.P1;
import static dev.marregui.comando.testkit.States.P2;
import static org.assertj.core.api.Assertions.assertThat;

/// [Reducer] keeps which floating window holds a panel's tab.
///
/// - a panel floats alone or beside others in one window, and returns to the main tabs by itself
/// - a panel added, or opened again, in a window is there at once
/// - the last panel of the main tabs does not float
/// - a floating panel closed reopens in the main tabs, and the focus goes there after the window's last tab
/// - a preview that floats is a tab that stays
/// - a session opens in a window, its own panel open, closed or not there yet
class ReducerFloatTest {

    private static final PanelId P3 = new PanelId("p3");
    private static final PanelId HIT = new PanelId("hit-1");
    private static final PanelId NEXT_HIT = new PanelId("hit-2");
    private static final String WINDOW = "w1";
    private static final String OTHER_WINDOW = "w2";

    private final Reducer reducer = new Reducer(new FakeClock());
    private AppState state = States.twoPanels();
    private List<Effect> effects = List.of();

    /// A panel floated leaves the main tabs for its window, focused, and the panels are saved.
    @Test
    void aPanelFloatsFocusedAndSaved() {
        apply(new Intent.FocusPanel(P2));
        apply(new Intent.FloatPanel(P1, WINDOW));

        assertThat(tabs("")).containsExactly(P2);
        assertThat(tabs(WINDOW)).containsExactly(P1);
        assertThat(state.focused()).isEqualTo(P1);
        assertThat(effects).singleElement().isInstanceOf(Effect.SavePanels.class);
    }

    /// A panel added in a window, and a closed one floated, are never among the main tabs on the way.
    @Test
    void aPanelOpensInAWindowInOneStep() {
        apply(new Intent.AddPanel(P3, "three", true, false, WINDOW));
        apply(new Intent.ClosePanel(P1));
        apply(new Intent.FloatPanel(P1, WINDOW));

        assertThat(tabs("")).containsExactly(P2);
        assertThat(tabs(WINDOW)).containsExactly(P3, P1);
        assertThat(state.closed()).isEmpty();
        assertThat(state.focused()).isEqualTo(P1);
    }

    /// Two panels share a window in the order they came; one moves on to a window of its own and the other stays.
    @Test
    void panelsShareAWindowAndOneLeavesItForItsOwn() {
        apply(new Intent.AddPanel(P3, "three"));
        apply(new Intent.FloatPanel(P3, WINDOW));
        apply(new Intent.FloatPanel(P1, WINDOW));
        assertThat(tabs(WINDOW)).containsExactly(P3, P1);

        apply(new Intent.FloatPanel(P3, OTHER_WINDOW));
        assertThat(tabs(WINDOW)).containsExactly(P1);
        assertThat(tabs(OTHER_WINDOW)).containsExactly(P3);
    }

    /// A panel returned goes to the end of the main tabs, focused; the one that shared its window keeps floating.
    @Test
    void aPanelReturnsToTheMainTabsAlone() {
        apply(new Intent.AddPanel(P3, "three"));
        apply(new Intent.FloatPanel(P1, WINDOW));
        apply(new Intent.FloatPanel(P3, WINDOW));
        apply(new Intent.PlacePanel(P1, false));

        assertThat(tabs("")).containsExactly(P2, P1);
        assertThat(tabs(WINDOW)).containsExactly(P3);
        assertThat(state.focused()).isEqualTo(P1);
        assertThat(effects).singleElement().isInstanceOf(Effect.SavePanels.class);
    }

    /// The last panel of the main tabs stays there: a notice says why, nothing is saved, and the menus are told the
    /// same reason before they offer it.
    @Test
    void theLastPanelOfTheMainTabsDoesNotFloat() {
        apply(new Intent.FloatPanel(P1, WINDOW));
        final Intent.FloatPanel last = new Intent.FloatPanel(P2, WINDOW);
        apply(last);

        assertThat(tabs("")).containsExactly(P2);
        assertThat(state.notice().text()).isEqualTo("The last panel of the main tabs cannot float");
        assertThat(effects).isEmpty();
        assertThat(Reducer.refusal(state, last)).contains("The last panel of the main tabs cannot float");
        assertThat(Reducer.refusal(state, new Intent.FloatPanel(P1, OTHER_WINDOW))).as("floating already").isEmpty();
    }

    /// A floating panel closed is kept without its window, so it reopens in the main tabs.
    @Test
    void aFloatingPanelClosedReopensInTheMainTabs() {
        apply(new Intent.FloatPanel(P1, WINDOW));
        apply(new Intent.ClosePanel(P1));
        assertThat(state.closedPanel(P1)).map(PanelState::window).contains("");

        apply(new Intent.ReopenPanel(P1));
        assertThat(tabs("")).containsExactly(P2, P1);
        assertThat(state.focused()).isEqualTo(P1);
    }

    /// A floating tab closed gives the focus to its neighbour in the window; the last one gives it to the main tabs,
    /// not to another window.
    @Test
    void theFocusGoesToTheMainTabsAfterTheLastTabOfAWindow() {
        apply(new Intent.AddPanel(P3, "three"));
        apply(new Intent.AddPanel(HIT, "four"));
        apply(new Intent.FloatPanel(P3, OTHER_WINDOW));
        apply(new Intent.FloatPanel(P1, WINDOW));
        apply(new Intent.FloatPanel(HIT, WINDOW));

        apply(new Intent.ClosePanel(HIT));
        assertThat(state.focused()).as("beside it in the window").isEqualTo(P1);
        apply(new Intent.ClosePanel(P1));
        assertThat(state.focused()).as("not the other window's").isEqualTo(P2);
        assertThat(tabs(OTHER_WINDOW)).containsExactly(P3);
    }

    /// A preview that floats is no longer the preview: the next file previewed opens a tab of its own.
    @Test
    void aPreviewFloatsAsATabThatStays() {
        apply(new Intent.AddPanel(HIT, "a.md", true, true));
        apply(new Intent.FloatPanel(HIT, WINDOW));
        assertThat(state.panel(HIT)).map(PanelState::preview).contains(false);

        apply(new Intent.AddPanel(NEXT_HIT, "b.md", true, true));
        assertThat(tabs(WINDOW)).containsExactly(HIT);
        assertThat(tabs("")).containsExactly(P1, P2, NEXT_HIT);
    }

    /// A session opened in a window moves its open panel there, and no panel is added.
    @Test
    void aSessionWhosePanelIsOpenMovesToTheWindow() {
        apply(new Intent.OpenSession("work", P2, P3, WINDOW));

        assertThat(tabs(WINDOW)).containsExactly(P1);
        assertThat(tabs("")).containsExactly(P2);
        assertThat(state.focused()).isEqualTo(P1);
    }

    /// A session opened in a window reopens its closed panel there.
    @Test
    void aSessionWhosePanelIsClosedReopensInTheWindow() {
        apply(new Intent.ClosePanel(P1));
        apply(new Intent.OpenSession("work", P2, P3, WINDOW));

        assertThat(tabs(WINDOW)).containsExactly(P1);
        assertThat(state.closed()).isEmpty();
        assertThat(state.focused()).isEqualTo(P1);
    }

    /// A session with no panel yet gets a new one in the window, bound to it.
    @Test
    void aSessionWithoutAPanelOpensANewOneInTheWindow() {
        state = AppState.initial(List.of(new PanelState(P2, "two", "local", "")), state.connections(),
                state.sessions());
        apply(new Intent.OpenSession("work", P2, P3, WINDOW));

        assertThat(tabs(WINDOW)).containsExactly(P3);
        assertThat(tabs("")).containsExactly(P2);
        assertThat(state.panel(P3)).map(PanelState::session).contains("work");
        assertThat(state.focused()).isEqualTo(P3);
    }

    private void apply(final Intent intent) {
        final Transition t = reducer.apply(state, intent);
        state = t.state();
        effects = t.effects();
    }

    /** The panels in {@code window}, in tab order; empty names the main window. */
    private List<PanelId> tabs(final String window) {
        return state.panels().stream().filter(p -> p.window().equals(window)).map(PanelState::id).toList();
    }
}
