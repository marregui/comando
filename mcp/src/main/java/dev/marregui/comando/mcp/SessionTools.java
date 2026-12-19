package dev.marregui.comando.mcp;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.reduce.Reducer;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * The tools one session uses on another: {@code session_send} prompts it through its panel, {@code session_read}
 * reads its transcript, and {@code slack_read_thread} has a Claude session read a Slack thread for the caller.
 */
final class SessionTools {

    private final IntentSink sink;
    private final Supplier<AppState> state;
    private final TranscriptRegistry transcripts;
    private final AuditLog audit;
    /** Panels that take no text: a log follows its program and is never written. */
    private final Predicate<PanelId> readOnly;

    SessionTools(
            final IntentSink sink,
            final Supplier<AppState> state,
            final TranscriptRegistry transcripts,
            final AuditLog audit,
            final Predicate<PanelId> readOnly
    ) {
        this.sink = sink;
        this.state = state;
        this.transcripts = transcripts;
        this.audit = audit;
        this.readOnly = readOnly;
    }

    /**
     * The first line of a prompt one session sends another: the receiving session and the user both see who sent it.
     */
    static String fromLine(final String session) {
        return "[from session " + session + "]";
    }

    /**
     * Sends a prompt to another session through its panel, without asking: the sessions are trusted with each other
     * (record 44). The prompt, headed with the sender, is added to that panel as a block of its own and run there, so
     * the user sees what was sent, by whom, and what the session does with it; the audit log records it.
     */
    Outcome sessionSend(final String session, final JsonNode args) {
        final String to = args.path("session").asString("").strip();
        final String text = args.path("text").asString("").strip();
        if (to.isEmpty() || text.isEmpty()) {
            return Outcome.fail("session and text are required");
        }
        final Intent.PromptSession prompt = new Intent.PromptSession(to, fromLine(session) + '\n' + text, session);
        final SentPrompt sent = sendSessionPrompt(state.get(), prompt, "session_send");
        return Outcome.ok("sent to " + to + " in panel " + sent.panel()
                + (sent.busy() ? "; it is busy, so the prompt waits for its turn" : "")
                + "; read what it does with session_read {\"session\": \"" + to + "\", \"after\": " + sent.cursor()
                + ", \"wait_seconds\": 300}");
    }

    Outcome slackReadThread(final String session, final JsonNode args) {
        final SlackThreadRead request = SlackThreadRead.from(args);
        final AppState s = state.get();
        final SessionState provider = s.session(request.provider()).orElse(null);
        if (provider == null || Engine.of(provider.spec().model()) != Engine.CLAUDE) {
            return Outcome.fail("choose a Claude session with the Slack connector [provider="
                    + request.provider() + ']');
        }
        if (provider.status() != Status.OPEN) {
            return Outcome.fail("wait for the Claude provider to be running [provider=" + request.provider() + ']');
        }
        final Intent.PromptSession.ProviderRun run =
                new Intent.PromptSession.ProviderRun(Engine.CLAUDE, provider.startedMillis());
        final Intent.PromptSession prompt = new Intent.PromptSession(
                request.provider(), fromLine(session) + '\n' + request.prompt(), session, Optional.of(run));
        final SentPrompt sent = sendSessionPrompt(s, prompt, "slack_read_thread");
        final Outcome out = request.await(sent.transcript(), sent.cursor(), sent.text(), () -> state.get()
                .session(request.provider())
                .filter(p -> p.startedMillis() == run.startedMillis() && p.status() == Status.OPEN
                        && Engine.of(p.spec().model()) == run.engine())
                .isPresent());
        final ObjectNode auditId = Json.object().put("request", request.id().toString());
        audit.record(session, "call", "slack_read_thread", auditId.toString(), out.error() ? out.text() : "completed");
        return out;
    }

    /**
     * Another session's transcript from a cursor on, after waiting, when asked, for that session to finish its turns.
     */
    Outcome sessionRead(final JsonNode args) {
        final String of = args.path("session").asString("").strip();
        if (of.isEmpty()) {
            return Outcome.fail("session is required");
        }
        if (state.get().session(of).isEmpty()) {
            return Outcome.fail("no session '" + of + "'; sessions: " + sessionNames(state.get()));
        }
        final Transcript t = transcripts.of(of);
        final JsonNode cursor = args.path("after");
        final int after = cursor.canConvertToInt()
                ? Math.max(0, cursor.asInt(0)) : Math.max(0, t.size() - McpTools.READ_TAIL);
        final int wait = Math.max(0, Math.min(args.path("wait_seconds").asInt(0), McpTools.MAX_WAIT_SECONDS));
        final boolean settled = wait == 0 || Turns.awaitTurnEnd(state, of, t, after, Duration.ofSeconds(wait));
        final SessionState x = state.get().session(of).orElse(null);
        String status = x == null ? "removed" : x.isBusy() ? "busy"
                : x.isWaiting() ? "waiting on background work: " + x.waitingFor()
                : x.status().isUsable() ? "idle" : x.status().name().toLowerCase(Locale.ROOT);
        if (!settled) {
            status += ", still working after " + wait + " s";
        }
        final String assistant = x != null && Engine.of(x.spec().model()) == Engine.CODEX ? "Codex" : "Claude";
        return Outcome.ok(TranscriptText.read(of, status, assistant, t, after, McpTools.MAX_RESULT_CHARS).text());
    }

    private static String sessionNames(final AppState s) {
        return String.join(", ", s.sessions().stream().map(SessionState::name).toList());
    }

    private SentPrompt sendSessionPrompt(
            final AppState s,
            final Intent.PromptSession send,
            final String tool
    ) {
        final String session = send.from();
        final String to = send.session();
        if (to.equals(session)) {
            throw new IllegalArgumentException(
                    "session " + to + " is this session; " + tool + " prompts another session");
        }
        if (s.session(to).isEmpty()) {
            throw new IllegalArgumentException("no session '" + to + "'; sessions: " + sessionNames(s));
        }
        final SessionState target = s.session(to).orElseThrow();
        if (!target.status().isUsable() && target.stopped() && !s.creators(to).contains(session)) {
            // stopping a session is the circuit breaker for sessions that keep prompting each other: a session that
            // did not create it never starts it again (record 44); one closed because comando quit was not stopped
            throw new IllegalArgumentException("session " + to + " was stopped; "
                    + "only the user or its creator starts it again (record 44)");
        }
        // the prompt goes through the session's own panel, where the reducer puts it (PromptSession); a log panel takes
        // no text, so the user would not see the prompt there
        final Optional<PanelState> home = s.homePanel(to).filter(p -> !readOnly.test(p.id()));
        if (home.isEmpty()) {
            throw new IllegalArgumentException("session " + to + " has no open panel that takes text; "
                    + "the prompt goes through its panel so the user sees it: the user opens one for it first");
        }
        final PanelState panel = home.get();
        final String prompt = send.text();
        final ObjectNode input = Json.object();
        input.put("session", to);
        input.put("panel", panel.title());
        input.put("text", prompt);
        // PromptSession, not RunText: a prompt from another session goes through while the session's checkpoint
        // runs, and queues behind it (record 130); RunText from a locked session's panel is refused. The checkpoint
        // command itself is refused, and the user told: no checkpoint interrupts or follows another (2026-11-30)
        final Optional<String> checkpoint = Reducer.checkpointRefusal(s, send);
        if (checkpoint.isPresent()) {
            audit.record(session, "call", tool, input.toString(), "refused");
            sink.dispatch(new Intent.Notify(Notice.Level.WARN, checkpoint.get(), false));
            throw new IllegalArgumentException("refused: " + checkpoint.get());
        }
        audit.record(session, "call", tool, input.toString(), "sent");
        final Transcript transcript = transcripts.of(to);
        final int cursor = transcript.size();
        sink.dispatch(send);
        final boolean busy = s.session(to).map(x -> x.isBusy() || x.isCheckpointing()).orElse(false);
        return new SentPrompt(panel.title(), busy, transcript, cursor, prompt);
    }

    private record SentPrompt(String panel, boolean busy, Transcript transcript, int cursor, String text) {
    }
}
