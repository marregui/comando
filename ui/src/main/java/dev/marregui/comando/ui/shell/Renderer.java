package dev.marregui.comando.ui.shell;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import dev.marregui.comando.core.state.AppState;

/** The parts of the window drawn from the state, in the order they were added, each guarded. EDT only. */
final class Renderer {

    private final RenderGuard guard = new RenderGuard();
    private final List<Part> parts = new ArrayList<>();

    /** Adds a part drawn after those added before it; {@code name} is what the log calls it when it fails. */
    void add(final String name, final Consumer<AppState> render) {
        parts.add(new Part(name, render));
    }

    void render(final AppState s) {
        for (final Part p : parts) {
            guard.run(p.name(), () -> p.render().accept(s));
        }
    }

    private record Part(String name, Consumer<AppState> render) {
    }
}
