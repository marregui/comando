package dev.marregui.comando.core.state;

import java.util.List;
import java.util.Objects;

import dev.marregui.comando.core.model.PanelId;

/**
 * The panels, and which one has the focus: at least one is open, and {@code focused} names an open one.
 *
 * @param open    the open panels, in the window's order
 * @param closed  comando's own panels that are closed, most recently closed last: each keeps its file, title and
 *                bindings until it is removed; documents are not kept here
 * @param focused the open panel that has the focus
 */
public record PanelSet(List<PanelState> open, List<PanelState> closed, PanelId focused) {

    public PanelSet {
        open = List.copyOf(open);
        closed = closed == null ? List.of() : List.copyOf(closed);
        Objects.requireNonNull(focused, "focused");
        if (open.isEmpty()) {
            throw new IllegalArgumentException("state needs at least one panel");
        }
        if (open.stream().noneMatch(p -> p.id().equals(focused))) {
            throw new IllegalArgumentException("focused panel is not in the panel list [focused=" + focused + ']');
        }
    }

    /** The open panels and the focus together, since a focus on a panel that is not open is refused. */
    public PanelSet withOpen(final List<PanelState> newOpen, final PanelId newFocused) {
        return new PanelSet(newOpen, closed, newFocused);
    }

    public PanelSet withClosed(final List<PanelState> newClosed) {
        return new PanelSet(open, newClosed, focused);
    }
}
