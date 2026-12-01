package dev.marregui.comando.app;

import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.swing.AbstractButton;
import javax.swing.JRadioButton;
import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.StateLoop;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.ui.kit.theme.Ground;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.theme.Tint;

import static org.assertj.core.api.Assertions.assertThat;

/// A question card nobody answers before the approval timeout, in the real window. Opens the window, so this runs in
/// `./gradlew :app:uiTest`.
/// - while it waits, its card is in the Approvals tab and the tab's title counts it
/// - withdrawn at the deadline, as the MCP server does, its card goes, nothing of it is kept and the title has no
///   later count
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class QuestionUnansweredUiTest {

    private static final String QUESTIONS = "{\"questions\":[{\"question\":\"Which theme?\",\"header\":\"Theme\","
            + "\"options\":[{\"label\":\"Graphite\"},{\"label\":\"Gold\"}],\"multiSelect\":false}]}";

    @TempDir
    Path home;

    /// A question of `work` shows its card and `Approvals (1)`; withdrawn with no answer, the card leaves, the inbox
    /// holds nothing and the tab reads `Approvals`.
    @Test
    void anUnansweredQuestionLeavesNothingBehindAtItsDeadline() throws Exception {
        final AppConfig config = new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false);
        try (final App app = new App(config, "question-unanswered", () -> {
        })) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20))
                    .until(() -> loop.state().focused() != null && onEdt(() -> first(Frame.class, f -> true)) != null);
            loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("work", home.toString())));
            Awaitility.await("the session").atMost(Duration.ofSeconds(10))
                    .until(() -> loop.state().session("work").isPresent());
            loop.dispatch(new Intent.ApprovalRequested(new Approval(41, "work", ApprovalKind.QUESTION,
                    "AskUserQuestion", QUESTIONS, "Which theme?", System.currentTimeMillis())));
            Awaitility.await("its card").atMost(Duration.ofSeconds(10))
                    .until(() -> onEdt(() -> first(Component.class, c -> "approval-41".equals(c.getName()))) != null);
            assertThat(onEdt(QuestionUnansweredUiTest::approvalsTitle)).isEqualTo("Approvals (1)");

            loop.dispatch(new Intent.ApprovalWithdrawn(41, "no answer within 24 h"));
            Awaitility.await("its card gone").atMost(Duration.ofSeconds(10))
                    .until(() -> onEdt(() -> first(Component.class, c -> "approval-41".equals(c.getName()))) == null);
            assertThat(loop.state().approvals()).as("nothing kept").isEmpty();
            assertThat(onEdt(QuestionUnansweredUiTest::approvalsTitle)).as("no later count").isEqualTo("Approvals");
            final Predicate<Component> anyCard = c -> c.getName() != null && c.getName().startsWith("approval-");
            assertThat(onEdt(() -> first(Component.class, anyCard))).as("no card in its place").isNull();
        }
    }

    /// A Codex session's MCP question reaches the real Approvals tab and returns a deferral and feedback to its caller.
    @Test
    void aCodexQuestionRoundTripsThroughApprovalsInDarkAndLightThemes() throws Exception {
        final AppConfig config = new AppConfig(home.resolve("data"), home.resolve("no-claude").toString(),
                home.resolve("projects"), false);
        try (final App app = new App(config, "codex-question", () -> {
        }); final HttpClient client = HttpClient.newHttpClient()) {
            app.start();
            final StateLoop loop = app.loop();
            Awaitility.await("the window").atMost(Duration.ofSeconds(20))
                    .until(() -> loop.state().focused() != null && onEdt(() -> first(Frame.class, f -> true)) != null);
            loop.dispatch(new Intent.SaveSession("", SessionSpec.fresh("work", home.toString()).withModel("sol")));
            Awaitility.await("the Codex session").atMost(Duration.ofSeconds(10))
                    .until(() -> loop.state().homePanel("work").isPresent());
            final McpGateway.Ticket ticket = app.mcp().register("work");
            try {
                answerQuestion(loop, client, ticket, Ground.GRAPHITE);
                answerQuestion(loop, client, ticket, Ground.PAPER);
            } finally {
                app.mcp().unregister("work", ticket);
                onEdt(() -> {
                    Theme.choose(Ground.GRAPHITE, Tint.TREASURE);
                    return null;
                });
            }
        }
    }

    private static void answerQuestion(
            final StateLoop loop, final HttpClient client, final McpGateway.Ticket ticket, final Ground ground
    ) throws Exception {
        onEdt(() -> {
            Theme.choose(ground, Tint.TREASURE);
            return null;
        });
        final HttpRequest request = HttpRequest.newBuilder(URI.create(ticket.url()))
                .header("Authorization", "Bearer " + ticket.token())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ask_user","arguments":{
                          "questions":[{"question":"Which artefacts should stay?","options":[
                            {"label":"Keep report"},{"label":"Keep both"},{"label":"Archive both"},
                            {"label":"Retire both"},{"label":"Do later"}]}]}}}"""))
                .build();
        final var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        Awaitility.await("the card in Approvals").atMost(Duration.ofSeconds(10)).until(() ->
                LowerTab.APPROVALS.equals(loop.state().lowerTab())
                        && onEdt(() -> first(JRadioButton.class, b -> "Do later".equals(b.getText()))) != null);
        assertThat(pending).isNotDone();
        final String cardName = "approval-" + loop.state().approvals().getFirst().id();
        onEdt(() -> {
            final Component card = first(Component.class, c -> cardName.equals(c.getName()));
            assertThat(card).isNotNull();
            assertThat(card.getBackground().getRGB()).isEqualTo(Theme.CARD.getRGB());
            first(JRadioButton.class, b -> "Do later".equals(b.getText())).doClick(0);
            first(JTextComponent.class, t -> "other".equals(t.getName())).setText("After touring the reports");
            first(AbstractButton.class, b -> b.getText() != null && b.getText().startsWith("Answer")).doClick(0);
            return null;
        });
        final HttpResponse<String> reply = pending.get(15, TimeUnit.SECONDS);
        assertThat(reply.statusCode()).isEqualTo(200);
        final JsonNode envelope = Json.readTree(reply.body()).path("result");
        assertThat(envelope.path("isError").asBoolean()).isFalse();
        final JsonNode result = Json.readTree(envelope.path("content").path(0).path("text").asString(""));
        assertThat(result.path("answers").path("Which artefacts should stay?").asString()).isEqualTo("Do later");
        assertThat(result.path("feedback").path("Which artefacts should stay?").asString())
                .isEqualTo("After touring the reports");
        assertThat(loop.state().lowerTab()).isEqualTo(LowerTab.SESSION);
        assertThat(loop.state().approvals()).isEmpty();
    }

    /// The Approvals tab's title in the lower panel's tabs.
    private static String approvalsTitle() {
        final List<JTabbedPane> panes = new ArrayList<>();
        for (final Frame f : Frame.getFrames()) {
            if (f.isVisible()) {
                collect(f, JTabbedPane.class, t -> true, panes);
            }
        }
        for (final JTabbedPane t : panes) {
            for (int i = 0; i < t.getTabCount(); i++) {
                if (t.getTitleAt(i).startsWith("Approvals")) {
                    return t.getTitleAt(i);
                }
            }
        }
        return null;
    }

    private static <T extends Component> T first(final Class<T> type, final Predicate<T> which) {
        final List<T> out = new ArrayList<>();
        for (final Frame f : Frame.getFrames()) {
            if (f.isVisible()) {
                collect(f, type, which, out);
            }
        }
        return out.isEmpty() ? null : out.getFirst();
    }

    private static <T extends Component> void collect(
            final Component c,
            final Class<T> type,
            final Predicate<T> which,
            final List<T> out
    ) {
        if (type.isInstance(c) && which.test(type.cast(c))) {
            out.add(type.cast(c));
        }
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                collect(child, type, which, out);
            }
        }
    }

    private static <T> T onEdt(final EdtCall<T> call) throws Exception {
        final AtomicReference<T> out = new AtomicReference<>();
        final AtomicReference<Exception> failed = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                out.set(call.call());
            } catch (final Exception e) {
                failed.set(e);
            }
        });
        if (failed.get() != null) {
            throw failed.get();
        }
        return out.get();
    }

    @FunctionalInterface
    private interface EdtCall<T> {
        T call() throws Exception;
    }
}
