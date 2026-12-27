package dev.marregui.comando.claude;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

import dev.marregui.comando.core.loop.Processes;

/** The processes a session's program started, that program included or not: what its shutdown waits for. */
public final class ChildTree {

    /**
     * Whether a signal reaches a process: any here, the system itself refusing those it must, another user's for one.
     * A test puts one in its place that keeps a process from every signal.
     */
    public static final Predicate<ProcessHandle> ANY = _ -> true;
    /**
     * How often a wait looks at the processes: a choice. {@link ProcessHandle#onExit} would tell sooner of a child of
     * comando only; for any other process the JDK polls too, first after 300 ms.
     */
    private static final long LOOK_MILLIS = 20;

    private ChildTree() {
    }

    /**
     * Adds to {@code tree} what its processes that still live have started and it does not hold yet: what a program
     * starts while it ends, and what a child of it starts, also once the program itself has exited. Not found: a
     * process whose parent has already exited, as nothing says any more who started it.
     */
    public static void addStarted(final List<ProcessHandle> tree) {
        final Set<ProcessHandle> held = new HashSet<>(tree);
        // listing one's descendants reads the system's whole process table: none for a process another's list held
        final Set<ProcessHandle> listed = new HashSet<>();
        for (final ProcessHandle parent : List.copyOf(tree)) {
            if (listed.contains(parent)) {
                continue;
            }
            for (final ProcessHandle started : Processes.descendants(parent)) {
                listed.add(started);
                if (held.add(started)) {
                    tree.add(started);
                }
            }
        }
    }

    /**
     * Waits until all of {@code tree}, asked for again at each look so that it can grow, ended or
     * {@code deadlineNanos} ({@link System#nanoTime}); true when they did. What a process started less than
     * {@link #LOOK_MILLIS} and the time of a look before its own exit can be missed.
     */
    public static boolean awaitEnd(final Supplier<? extends Collection<ProcessHandle>> tree, final long deadlineNanos)
            throws InterruptedException {
        while (tree.get().stream().anyMatch(ProcessHandle::isAlive)) {
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(leftNanos, TimeUnit.MILLISECONDS.toNanos(LOOK_MILLIS)));
        }
        return true;
    }
}
