package dev.marregui.comando.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.swing.AbstractButton;
import javax.swing.SwingUtilities;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.dispatch.Target;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.testkit.FakeClaude;
import dev.marregui.comando.ui.kit.action.Command;
import dev.marregui.comando.ui.panels.editor.EditorPanel;

import static dev.marregui.comando.testkit.FakeClaude.init;
import static dev.marregui.comando.testkit.FakeClaude.result;
import static dev.marregui.comando.testkit.FakeClaude.text;
import static dev.marregui.comando.testkit.FakeClaude.waitFor;
import static dev.marregui.comando.testkit.Swing.first;
import static dev.marregui.comando.testkit.Swing.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/// The palette's Wrap up, in the real window against a stand-in for `claude -p` (`./gradlew :app:uiTest`).
/// - the palette lists Wrap up beside Clear, labelled as the session bar's button
/// - run from the palette on the focused panel's idle session, it does what the bar's button does: the panel's
///   editor emptied and `/clear` sent; once the clear has taken, the session stops and the panel closes
/// - the palette's entry is on and off exactly when the bar's button is
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class WrapUpPaletteUiTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @TempDir
    Path home;

    /// The stand-in answers each prompt with one turn on conversation `fake-1`, and holds `/clear` until `clear.go`
    /// exists, then answers it on a new conversation, `fake-2`, as `/clear` starts one. While the clear is held the
    /// palette's Wrap up and the bar's button are both off; once it is answered the session stops and its panel
    /// closes, with nothing sent after `/clear`.
    @Test
    void thePalettesWrapUpRunsTheSessionBarsWrapUp() throws Exception {
        final Path stdin = home.resolve("stdin.jsonl");
        final Path clearGo = home.resolve("clear.go");
        final Path claude = FakeClaude.at(home.resolve("fake-claude.sh")).keepingInput(stdin)
                .onPrompt("/clear", waitFor(clearGo), init("fake-2"), result("done"))
                .onAnyPrompt(init("fake-1"), text("m1", "done"), result("done"))
                .write();
        try (final App app = new App(new AppConfig(home.resolve("data"), claude.toString(), home.resolve("projects"),
                false), "wrap-up-palette", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(WAIT).until(() -> loop.state().focused() != null);
            loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("work", home.toString())));
            Awaitility.await("its own panel").atMost(WAIT).until(() -> loop.state().homePanel("work").isPresent());
            final PanelId panel = loop.state().homePanel("work").orElseThrow().id();
            loop.dispatch(new Intent.FocusPanel(panel));
            loop.dispatch(new Intent.StartSession("work"));
            Awaitility.await("running, its panel focused").atMost(WAIT)
                    .until(() -> session(loop).status() == Status.OPEN
                            && loop.state().focusedPanel().id().equals(panel));
            loop.dispatch(new Intent.RunText(panel, "hello", Target.CLAUDE));
            Awaitility.await("the first turn").atMost(WAIT)
                    .until(() -> !session(loop).isBusy() && session(loop).spec().claudeSessionId().equals("fake-1"));
            final EditorPanel view = Awaitility.await("its panel shown").atMost(WAIT)
                    .until(() -> onEdt(() -> editor(panel)), e -> e != null);
            onEdt(() -> {
                view.editor().area().setText("notes to wrap up");
                return null;
            });

            final Command wrapUp = onEdt(() -> app.ui().commands()).stream()
                    .filter(c -> "session.wrapUp".equals(c.id())).findFirst()
                    .orElseThrow(() -> new AssertionError("no Wrap up in the palette"));
            assertThat(wrapUp.label()).as("the bar's button's name").isEqualTo("Wrap up");
            Awaitility.await("on, as the bar's button").atMost(WAIT)
                    .untilAsserted(() -> assertThat(onEdt(() -> enablement(wrapUp))).containsExactly(true, true));

            SwingUtilities.invokeAndWait(wrapUp.run());
            Awaitility.await("/clear sent").atMost(WAIT)
                    .untilAsserted(() -> assertThat(sent(stdin)).containsExactly("hello", "/clear"));
            assertThat(onEdt(() -> view.editor().area().getText())).as("the panel's editor emptied").isEmpty();
            Awaitility.await("off while the clear runs, as the bar's button").atMost(WAIT)
                    .untilAsserted(() -> assertThat(onEdt(() -> enablement(wrapUp))).containsExactly(false, false));

            Files.writeString(clearGo, "");
            Awaitility.await("the session stopped, its panel closed").atMost(WAIT)
                    .until(() -> session(loop).status() == Status.CLOSED && loop.state().panel(panel).isEmpty());
            assertThat(sent(stdin)).as("nothing after /clear").containsExactly("hello", "/clear");
        }
    }

    private static SessionState session(final StateLoop loop) {
        return loop.state().session("work").orElseThrow();
    }

    /** The palette entry's enablement, then the session bar's Wrap up button's, shown and enabled. */
    private static List<Boolean> enablement(final Command wrapUp) {
        final AbstractButton b = first(AbstractButton.class,
                x -> "Wrap up".equals(x.getAccessibleContext().getAccessibleName()));
        assertThat(b).as("the bar's Wrap up button").isNotNull();
        return List.of(wrapUp.enabled().getAsBoolean(), b.isShowing() && b.isEnabled());
    }

    /// The text of every user line the stand-in received, in order.
    private static List<String> sent(final Path stdin) throws Exception {
        if (!Files.exists(stdin)) {
            return List.of();
        }
        return Files.readAllLines(stdin).stream().filter(l -> l.contains("\"type\":\"user\""))
                .map(l -> l.replaceAll(".*\"content\":\"([^\"]*)\".*", "$1")).toList();
    }

    /** The showing editor panel of {@code id}, or null. */
    private static EditorPanel editor(final PanelId id) {
        return first(EditorPanel.class, e -> e.isShowing() && e.panel().id().equals(id));
    }
}
