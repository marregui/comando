package dev.marregui.comando.ui.panels.editor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [EditorPanel]'s reading of a driver's error text.
/// - the error position is read from the driver's text
class EditorPanelTextsTest {

    /// [EditorPanel#errorPosition] reads the number after `Position:`, and returns 0 for text without one and for null.
    @Test
    void theErrorPositionIsReadFromTheDriversText() {
        assertThat(EditorPanel.errorPosition("ERROR: table does not exist [table=nope]\n  Position: 38")).isEqualTo(38);
        assertThat(EditorPanel.errorPosition("ERROR: boom")).isZero();
        assertThat(EditorPanel.errorPosition(null)).isZero();
    }
}
