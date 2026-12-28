package dev.marregui.comando.ui.panels;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.kit.text.Tooltips;

import static org.assertj.core.api.Assertions.assertThat;

/// The words [StatusBar] shows for notices.
/// - a notice in the history carries its time and is cut at 160 characters; its tooltip is whole and wraps when long
class PanelTextsTest {

    /// A history line prefixes the notice's time, in UTC, when it has one, cuts a 400-character text to 160, and the
    /// full line keeps all 400.
    @Test
    void aNoticeInTheHistoryCarriesItsTime() {
        assertThat(StatusBar.historyLine(new Notice(Notice.Level.INFO, "Saved one", 0L))).isEqualTo("Saved one");
        assertThat(StatusBar.historyLine(new Notice(Notice.Level.INFO, "Saved one", 1_000L)))
                .isEqualTo("00:00:01 UTC  Saved one");
        assertThat(StatusBar.fullLine(new Notice(Notice.Level.INFO, "Saved one", 1_000L)))
                .isEqualTo("00:00:01 UTC  Saved one");
        final String long400 = "x".repeat(400);
        assertThat(StatusBar.historyLine(new Notice(Notice.Level.ERROR, long400, 0L))).hasSize(160);
        assertThat(StatusBar.fullLine(new Notice(Notice.Level.ERROR, long400, 0L))).as("the tooltip has the whole text")
                .hasSize(400);
    }

    /// A short notice keeps a tooltip as wide as its text, with HTML escaped and newlines as breaks; long prose wraps
    /// at a fixed width, and a word longer than a line breaks every 70 characters.
    @Test
    void theTooltipWrapsOnlyALongNotice() {
        assertThat(Tooltips.wrapped("Query finished")).isEqualTo("<html>Query finished</html>");
        assertThat(Tooltips.wrapped("a <b>\nc")).isEqualTo("<html>a &lt;b&gt;<br>c</html>");
        final String prose = "word ".repeat(30).strip();
        assertThat(Tooltips.wrapped(prose)).startsWith("<html><div style='width:520px'>");
        final String path = "/" + "p".repeat(150);
        assertThat(Tooltips.wrapped(path)).doesNotContain("width")
                .isEqualTo("<html>/" + "p".repeat(69) + "<br>" + "p".repeat(70)
                + "<br>" + "p".repeat(11) + "</html>");
    }
}
