package dev.marregui.comando.ui.widgets.transcript;

import java.awt.Component;
import java.awt.Container;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.kit.action.ActionRegistry;

import static dev.marregui.comando.testkit.Swing.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/// [AgentWidget]: a sub-agent's tab, showing its transcript as it grows and whether it is followed.
/// - shows the sub-agent's transcript as it grows, and its state line
/// - stops listening once unmounted
/// - a session's sub-agent transcripts are forgotten with it
class AgentWidgetTest {

    /// The tab shows the state line it is given and each block appended to the sub-agent's own transcript, not the
    /// session's; once unmounted it ignores further blocks.
    @Test
    void showsTheSubagentsTranscriptAsItGrowsAndSaysWhetherItIsFollowed() throws Exception {
        final TranscriptRegistry transcripts = new TranscriptRegistry();
        final List<Intent> intents = new CopyOnWriteArrayList<>();
        final AgentWidget[] w = new AgentWidget[1];
        SwingUtilities.invokeAndWait(() -> {
            w[0] = new AgentWidget(new WidgetContext(intents::add, new ActionRegistry()), transcripts);
            w[0].render(new ViewSpec.Agent("work", "toolu_1", "review", "Updating while the sub-agent runs."));
        });
        final AgentWidget widget = w[0];
        final JLabel state = (JLabel) find(widget.component(), "agent-state");
        assertThat(state.getText()).isEqualTo("Updating while the sub-agent runs.");
        assertThat(onEdt(() -> widget.transcript().canvas().itemCount())).as("nothing written yet").isZero();

        final Transcript t = transcripts.of(TranscriptRegistry.subagentKey("work", "toolu_1"));
        t.append(new Block.AssistantText("m1", 0, "first step", false, ""));
        t.changed();
        Awaitility.await("the first block").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> widget.transcript().canvas().itemCount()) == 1);
        t.append(new Block.ToolCall("c1", "Read", "{\"file_path\":\"/w/a.md\"}", "ok", Block.ToolStatus.DONE, ""));
        t.changed();
        Awaitility.await("followed as it grows").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> widget.transcript().canvas().itemCount()) == 2);

        SwingUtilities.invokeAndWait(
                () -> widget.render(new ViewSpec.Agent("work", "toolu_1", "review", "The sub-agent ended.")));
        assertThat(state.getText()).isEqualTo("The sub-agent ended.");
        assertThat(transcripts.of("work").size()).as("the session's own transcript is another").isZero();

        // a second tab, listening since after the first: once it shows a block, the first would have shown it too
        final AgentWidget[] later = new AgentWidget[1];
        SwingUtilities.invokeAndWait(() -> {
            later[0] = new AgentWidget(new WidgetContext(intents::add, new ActionRegistry()), transcripts);
            later[0].render(new ViewSpec.Agent("work", "toolu_1", "review", "The sub-agent ended."));
        });
        Awaitility.await("the second tab shows what is there").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> later[0].transcript().canvas().itemCount()) == 2);
        SwingUtilities.invokeAndWait(widget::unmount);
        t.append(new Block.AssistantText("m2", 0, "after", false, ""));
        t.changed();
        Awaitility.await("the second tab shows the block").atMost(Duration.ofSeconds(5))
                .until(() -> onEdt(() -> later[0].transcript().canvas().itemCount()) == 3);
        assertThat(onEdt(() -> widget.transcript().canvas().itemCount())).as("closed: it listens no more").isEqualTo(2);
        SwingUtilities.invokeAndWait(later[0]::unmount);
    }

    /// [TranscriptRegistry#forget] drops the session's sub-agent transcripts and keeps those of a session whose name
    /// only starts the same.
    @Test
    void aSessionsSubagentsGoWithIt() {
        final TranscriptRegistry transcripts = new TranscriptRegistry();
        final Transcript sub = transcripts.of(TranscriptRegistry.subagentKey("work", "toolu_1"));
        sub.append(new Block.AssistantText("m", 0, "x", false, ""));
        transcripts.of(TranscriptRegistry.subagentKey("workshop", "toolu_2"))
                .append(new Block.AssistantText("m", 0, "y", false, ""));
        transcripts.forget("work");
        assertThat(transcripts.of(TranscriptRegistry.subagentKey("work", "toolu_1")).size()).isZero();
        assertThat(transcripts.of(TranscriptRegistry.subagentKey("workshop", "toolu_2")).size())
                .as("another session's, by a longer name").isEqualTo(1);
    }

    private static Component find(final Component c, final String name) {
        if (name.equals(c.getName())) {
            return c;
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                final Component f = find(child, name);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }
}
