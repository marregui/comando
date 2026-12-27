package dev.marregui.comando.ui.shell;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;

import static org.assertj.core.api.Assertions.assertThat;

/// The window's parts are drawn from one state, in the order they were added; one that throws stops no other.
class RendererTest {

    /// Three parts, the middle one broken: the first and the last still get the state, in order, at each render.
    @Test
    void aPartThatThrowsStopsNoOther() {
        final AppState state = AppState.initial(List.of(new PanelState(new PanelId("p"), "p", "", "")), List.of(),
                List.of());
        final List<String> drawn = new ArrayList<>();
        final Renderer renderer = new Renderer();
        renderer.add("first", s -> drawn.add("first " + s.focused().value()));
        renderer.add("broken", _ -> {
            throw new IllegalStateException("broken");
        });
        renderer.add("last", s -> drawn.add("last " + s.focused().value()));

        renderer.render(state);
        renderer.render(state);

        assertThat(drawn).containsExactly("first p", "last p", "first p", "last p");
    }
}
