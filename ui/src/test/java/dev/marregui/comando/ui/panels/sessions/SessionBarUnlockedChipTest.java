package dev.marregui.comando.ui.panels.sessions;

import java.awt.Component;
import java.awt.Container;
import java.util.List;
import javax.swing.AbstractButton;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;

import static org.assertj.core.api.Assertions.assertThat;

/// The chip of [SessionBar] after a session's checkpoint locked it.
/// - a panel without a session offers its chip, whatever the panel shown before did
class SessionBarUnlockedChipTest {

    /// The focused panel's session runs its checkpoint, so the chip is off; the focus then goes to a panel without a
    /// session, whose chip binds one and so is on. The timeout, far above the test's run time, bounds the wait for the
    /// event thread.
    @Test
    @Timeout(60)
    void thePanelWithoutASessionBindsOneAfterALockedSessionWasShown() throws Exception {
        final PanelId own = new PanelId("own");
        final PanelId notes = new PanelId("notes");
        final SessionState locked = SessionState.closed(SessionSpec.fresh("work", "/w"))
                .withStatus(Status.OPEN, "").withTurns(1, 1L).withCheckpointTurns(1);
        final AppState state = AppState.initial(List.of(new PanelState(own, "work", "", "work"),
                new PanelState(notes, "notes", "", "")), List.of(), List.of(locked));
        SwingUtilities.invokeAndWait(() -> {
            final SessionBar bar = new SessionBar(_ -> { });
            bar.render(state.withFocused(notes));
            assertThat(chip(bar.component()).isEnabled()).as("before").isTrue();
            bar.render(state.withFocused(own));
            assertThat(chip(bar.component()).isEnabled()).as("the checkpoint runs").isFalse();
            bar.render(state.withFocused(notes));
            assertThat(chip(bar.component()).getText()).isEqualTo("no session ▾");
            assertThat(chip(bar.component()).isEnabled()).as("a panel without a session binds one").isTrue();
        });
    }

    private static AbstractButton chip(final Container root) {
        for (final Component c : root.getComponents()) {
            if (c instanceof AbstractButton b && "Session".equals(b.getAccessibleContext().getAccessibleName())) {
                return b;
            }
            if (c instanceof Container k) {
                final AbstractButton found = chip(k);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
