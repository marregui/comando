package dev.marregui.comando.ui.kit.text;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// [MarkdownPage#render] of a text nested deeply, on a virtual thread as the errands that call it run.
class MarkdownDeepNestingTest {

    /// Quotes nested this deep give a page: an `Error` here ends the errand and leaves the pane blank, nothing said.
    @ParameterizedTest
    @ValueSource(ints = {100, 1_000, 10_000})
    void deepQuotesGiveAPage(final int depth) throws Exception {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread render = Thread.ofVirtual().name("markdown-render-deep-quotes").start(() -> {
            try {
                MarkdownPage.render(">".repeat(depth) + " x\n", null, MarkdownHtml.Marks.NONE,
                        MarkdownHtml.Anchors.NONE);
            } catch (final Throwable e) {
                thrown.set(e);
            }
        });
        assertThat(render.join(Duration.ofSeconds(20))).as("rendered in time").isTrue();
        assertThat(thrown.get()).isNull();
    }
}
