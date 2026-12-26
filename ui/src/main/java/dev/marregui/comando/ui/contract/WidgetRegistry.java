package dev.marregui.comando.ui.contract;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import javax.swing.JComponent;

import dev.marregui.comando.core.view.ViewSpec;

/**
 * A view's kind to its widget factory. A view placed by Claude or the user resolves here; adding a widget adds one
 * registration and one kind of {@link ViewSpec}.
 */
public final class WidgetRegistry {

    private final Map<Class<? extends ViewSpec>, Entry<?>> entries = new HashMap<>();

    public <V extends ViewSpec> void register(final Class<V> type, final Function<WidgetContext, Widget<V>> factory) {
        if (entries.putIfAbsent(type, new Entry<>(type, factory)) != null) {
            throw new IllegalArgumentException("view type registered twice [type=" + type.getSimpleName() + ']');
        }
    }

    /** A new widget for views of {@code view}'s kind; the caller renders the view in it. */
    public Widget<ViewSpec> create(final ViewSpec view, final WidgetContext ctx) {
        final Entry<?> e = entries.get(view.getClass());
        if (e == null) {
            throw new IllegalArgumentException("no widget for view type [type=" + view.type() + ']');
        }
        return e.create(ctx);
    }

    private record Entry<V extends ViewSpec>(Class<V> type, Function<WidgetContext, Widget<V>> factory) {
        Widget<ViewSpec> create(final WidgetContext ctx) {
            final Widget<V> w = factory.apply(ctx);
            return new Widget<>() {
                @Override
                public JComponent component() {
                    return w.component();
                }

                @Override
                public void render(final ViewSpec view) {
                    w.render(type.cast(view));
                }

                @Override
                public void unmount() {
                    w.unmount();
                }
            };
        }
    }
}
