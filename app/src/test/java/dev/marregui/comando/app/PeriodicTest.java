package dev.marregui.comando.app;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a run of a [Periodic] task lets out to the executor, which cancels the task on anything that escapes. That the
/// next runs come is in [FileViewReloadsTest] and [StoreTest], on the tasks themselves.
class PeriodicTest {

    /// An unchecked exception stays inside, however often it repeats.
    @Test
    void anUncheckedExceptionStaysInside() {
        final Runnable task = Periodic.guarded("test", () -> {
            throw new IllegalStateException("each run");
        });
        assertThatCode(() -> {
            task.run();
            task.run();
        }).doesNotThrowAnyException();
    }

    /// An error escapes, so the executor ends a task whose state it may have left half made.
    @Test
    void anErrorEscapes() {
        final Runnable task = Periodic.guarded("test", () -> {
            throw new AssertionError("broken");
        });
        assertThatThrownBy(task::run).isInstanceOf(AssertionError.class).hasMessage("broken");
    }
}
