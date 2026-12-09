package dev.marregui.comando.claude;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Each session sees the local UI tools and the window's display name.
class UiInstructionsTest {

    /// Named and unnamed windows identify themselves by their display names.
    @Test
    void theWindowNameFollowsTheLocalInstance() {
        final String text = UiInstructions.text("");
        assertThat(text).endsWith("This window is comando.");
        assertThat(UiInstructions.text("  ")).isEqualTo(text);
        assertThat(UiInstructions.text(null)).isEqualTo(text);
        assertThat(UiInstructions.text("b")).endsWith("This window is comando · b.");
    }

    /// The prompt advertises local session tools and grants no authority to another instance.
    @Test
    void sessionsCanStillWorkWithEachOtherInThisWindow() {
        assertThat(UiInstructions.text("b")).contains("session_send", "session_read", "in the receiving panel")
                .doesNotContain("instance_ask", "frontear_read", "carries the user's authority");
    }
}
