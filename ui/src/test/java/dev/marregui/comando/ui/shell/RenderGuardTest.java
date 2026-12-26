package dev.marregui.comando.ui.shell;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The parts of the window render apart:
/// - a part that throws does not stop the next one
/// - its failure is logged once, and again only after it rendered
class RenderGuardTest {

    /// Two failures in a row log one record with the exception; a render in between makes the next one news.
    @Test
    void aPartThatThrowsIsLoggedOnceAndTheNextStillRenders() {
        final List<LogRecord> logged = new ArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord r) {
                logged.add(r);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final Logger logger = Logger.getLogger(RenderGuard.class.getName());
        logger.addHandler(handler);
        try {
            final RenderGuard guard = new RenderGuard();
            final List<String> rendered = new ArrayList<>();
            final IllegalStateException failure = new IllegalStateException("broken");
            final Runnable broken = () -> {
                throw failure;
            };
            guard.run("sidebar", broken);
            guard.run("workspace", () -> rendered.add("workspace"));
            guard.run("sidebar", broken);
            assertThat(rendered).containsExactly("workspace");
            assertThat(logged).extracting(LogRecord::getThrown).containsExactly(failure);
            guard.run("sidebar", () -> rendered.add("sidebar"));
            guard.run("sidebar", broken);
            assertThat(logged).extracting(LogRecord::getThrown).containsExactly(failure, failure);
        } finally {
            logger.removeHandler(handler);
        }
    }
}
