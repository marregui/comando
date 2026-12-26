package dev.marregui.comando.testkit;

import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.awt.Window;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;

/**
 * What a test of a Swing component or of comando's window needs: work on the EDT, and the component wanted out of a
 * tree. Every method that takes or returns a component is called on the EDT, except those that await, which are called
 * off it.
 */
public final class Swing {

    private Swing() {
    }

    /** Runs {@code call} on the EDT and returns its value; what it throws, this throws. */
    public static <T> T onEdt(final Callable<T> call) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        final AtomicReference<Exception> failure = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                out.set(call.call());
            } catch (final Exception e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
        return out.get();
    }

    /** The first component of the tree under {@code root}, itself included, that matches; null when none does. */
    @SuppressWarnings("unchecked") // the test is made only on an instance of the type
    public static <T extends Component> T find(final Component root, final Class<? super T> type,
            final Predicate<T> which) {
        if (type.isInstance(root) && which.test((T) root)) {
            return (T) root;
        }
        if (root instanceof final Container k) {
            for (final Component child : k.getComponents()) {
                final T found = find(child, type, which);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** Adds to {@code out} every component of the tree under {@code root}, itself included, that matches. */
    public static <T extends Component> void collect(final Component root, final Class<T> type,
            final Predicate<T> which, final List<T> out) {
        if (type.isInstance(root) && which.test(type.cast(root))) {
            out.add(type.cast(root));
        }
        if (root instanceof final Container k) {
            for (final Component child : k.getComponents()) {
                collect(child, type, which, out);
            }
        }
    }

    /** The first match in the visible frames; null when there is none. */
    public static <T extends Component> T first(final Class<T> type, final Predicate<T> which) {
        final List<T> out = new ArrayList<>();
        for (final Frame f : Frame.getFrames()) {
            if (f.isVisible()) {
                collect(f, type, which, out);
            }
        }
        return out.isEmpty() ? null : out.getFirst();
    }

    /** comando's window; null while there is none. */
    public static JFrame frame() {
        for (final Frame f : Frame.getFrames()) {
            if (f instanceof final JFrame j && f.isDisplayable() && f.getTitle().startsWith("comando")) {
                return j;
            }
        }
        return null;
    }

    /** Looks {@code lookup} up on the EDT until it finds something, and returns that. */
    public static <T> T await(final String what, final Callable<T> lookup) {
        final AtomicReference<T> out = new AtomicReference<>();
        Await.until(what, () -> {
            out.set(onEdt(lookup));
            return out.get() != null;
        });
        return out.get();
    }

    /** Awaits a match that is showing in any window, dialogs and popups included. */
    public static <T extends Component> T await(final Class<T> type, final Predicate<T> which) {
        return await(type.getSimpleName(), () -> {
            for (final Window w : Window.getWindows()) {
                final T found = find(w, type, (final T c) -> c.isShowing() && which.test(c));
                if (found != null) {
                    return found;
                }
            }
            return null;
        });
    }

    /** Awaits a match that is showing in comando's own window, {@link #frame()}. */
    public static <T extends Component> T awaitInFrame(final Class<T> type, final Predicate<T> which) {
        return await(type.getSimpleName(), () -> find(frame(), type, (final T c) -> c.isShowing() && which.test(c)));
    }
}
