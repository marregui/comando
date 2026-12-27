package dev.marregui.comando.mcp;

import java.util.concurrent.atomic.AtomicReference;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.testkit.FakeClock;
import dev.marregui.comando.testkit.States;

/// The user's statements in panel two that the tests of an agent's SQL start from.
final class PanelRuns {

    private PanelRuns() {
    }

    /// Panel two's last statement becomes `sql`, run by the user and finished.
    static void ranInPanelTwo(final AtomicReference<AppState> state, final String sql) {
        state.updateAndGet(s -> ended(reduced(s, new Intent.RunText(States.P2, sql, Target.SQL))));
    }

    /// `s` once panel two's running statement completes.
    static AppState ended(final AppState s) {
        return reduced(s, new Intent.SqlCompleted(s.runOf(States.P2).orElseThrow().requestId(), 1, -1L, false, 1, 1,
                2));
    }

    private static AppState reduced(final AppState s, final Intent i) {
        return new Reducer(new FakeClock()).apply(s, i).state();
    }
}
