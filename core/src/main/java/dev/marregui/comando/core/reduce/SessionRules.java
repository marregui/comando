package dev.marregui.comando.core.reduce;

import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Stream;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.Reflection;
import dev.marregui.comando.core.state.SessionEta;
import dev.marregui.comando.core.state.SessionInfo;
import dev.marregui.comando.core.state.SessionState;

import static dev.marregui.comando.core.reduce.Shared.clear;
import static dev.marregui.comando.core.reduce.Shared.finished;
import static dev.marregui.comando.core.reduce.Shared.freshPanel;
import static dev.marregui.comando.core.reduce.Shared.notice;
import static dev.marregui.comando.core.reduce.Shared.savePanels;
import static dev.marregui.comando.core.reduce.Shared.sessionSpecs;

/**
 * The sessions' lifecycle: saving, removing, importing, ordering, starting, stopping and configuring sessions, and the
 * process's start, init and exit.
 */
final class SessionRules {

    /** The latest instant a timebox reads as: year 9999, far inside a {@code long} of milliseconds. */
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59Z");

    private SessionRules() {
    }

    /**
     * The process is up. A start reported after the user asked to stop it (the session closing) leaves it closing, and
     * the stop's exit follows; one reported for a session already open changes nothing. A closed session takes it: the
     * adapter reports a start before the exit of the same process, so a closed session's start is a new one (and the
     * window replays drive sessions this way).
     */
    static Transition sessionStarted(final Clock clock, final AppState s, final Intent.SessionStarted start) {
        final String name = start.name();
        final long startedMillis = start.startedMillis() == 0L ? clock.millis() : start.startedMillis();
        return s.session(name)
                .filter(x -> x.status() == Status.OPENING || x.status() == Status.CLOSED)
                .map(x -> Transition.of(clear(s.withSession(x.withStatus(Status.OPEN, "")
                        .withoutTasks().withStarted(startedMillis)), Notice.session(name))))
                .orElse(Transition.of(s));
    }

    /**
     * Why {@code i} is refused, in the words of the reducer's notice: a name another session has, or a title another
     * panel has (a session's name is its own panel's title, record 88), a running session renamed or moved to the other
     * engine, or a conversation given to the engine that did not make it (ADR 0197); empty when it is saved.
     */
    static Optional<Refusal> saveRefusal(final AppState s, final Intent.SaveSession i) {
        final SessionSpec spec = i.spec();
        if (i.previousName().isEmpty()) {
            final String subject = Notice.session(spec.name());
            if (s.session(spec.name()).isPresent()) {
                return Optional.of(new Refusal("A session called " + spec.name() + " exists", subject));
            }
            if (s.titleTaken(spec.name()) && Stream.concat(s.panels().stream(), s.closed().stream())
                    .noneMatch(p -> !p.document() && p.session().isEmpty() && p.title()
                            .equalsIgnoreCase(spec.name()))) {
                return Optional.of(new Refusal("A panel called " + spec.name()
                        + " exists; a session's name is its own panel's title", subject));
            }
            return conversationRefusal(holder(s, spec.claudeSessionId()), spec).map(r -> new Refusal(r, subject));
        }
        final Optional<SessionState> previous = s.session(i.previousName());
        if (previous.isEmpty()) {
            return Optional.of(new Refusal("No session called " + i.previousName(), ""));
        }
        final String edited = Notice.session(i.previousName());
        final boolean renamed = !i.previousName().equals(spec.name());
        final SessionState old = previous.get();
        if (renamed && old.status() != Status.CLOSED && old.status() != Status.FAILED) {
            return Optional.of(new Refusal("Stop session " + old.name() + " before renaming it", edited));
        }
        if (renamed && s.session(spec.name()).isPresent()) {
            return Optional.of(new Refusal("A session called " + spec.name() + " exists", ""));
        }
        // its own panel takes the new name: no other panel may have it
        if (renamed && Stream.concat(s.panels().stream(), s.closed().stream())
                .anyMatch(p -> p.title().equalsIgnoreCase(spec.name())
                        && !(!p.document() && p.session().equals(i.previousName())))) {
            return Optional.of(new Refusal("A panel called " + spec.name() + " exists", edited));
        }
        return engineRefusal(s, old, spec).map(r -> new Refusal(r, edited));
    }

    /** Why session {@code name} cannot take {@code model}, its conversation kept; empty when it can. */
    static Optional<String> modelRefusal(final AppState s, final String name, final String model) {
        return model.isBlank() ? Optional.empty()
                : s.session(name).flatMap(x -> engineRefusal(s, x, x.spec().withModel(model)));
    }

    static Transition saveSession(final Clock clock, final AppState s, final Intent.SaveSession i) {
        final Optional<Refusal> refused = saveRefusal(s, i);
        if (refused.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, refused.get().reason(), refused.get().subject()));
        }
        if (i.previousName().isEmpty()) {
            // a new session is cut off from no family: a family is recorded only by a removal, never taken from the
            // intent; nor has it anything to read, nor, on a new conversation, the id of the one it was cloned from
            final SessionSpec given = i.spec().withFamily("").withUnread(0L);
            final SessionSpec spec = given.startMode() == StartMode.NEW ? given.restarted() : given;
            final List<SessionState> sessions = new ArrayList<>(s.sessions());
            sessions.add(SessionState.closed(spec));
            final AppState next = s.withSessions(sessions);
            final List<Effect> effects = new ArrayList<>();
            effects.add(new Effect.SaveSessions(sessionSpecs(next)));
            if (!spec.claudeSessionId().isEmpty()) {
                effects.add(new Effect.LoadHistory(spec));
            }
            // a session comes with its own panel, titled with its name (record 88)
            final Shared.Fresh fresh = freshPanel(next);
            final Transition opened = PanelRules.openSession(clock, fresh.state(),
                    new Intent.OpenSession(spec.name(), fresh.state().focused(), fresh.id()));
            effects.addAll(opened.effects());
            return new Transition(opened.state(), effects);
        }
        final SessionState old = s.session(i.previousName()).orElseThrow();
        final SessionSpec spec = saved(old, i.spec()).spec();
        final boolean renamed = !i.previousName().equals(spec.name());
        final List<SessionState> sessions = new ArrayList<>(s.sessions().size());
        for (final SessionState x : s.sessions()) {
            // the form has no carried summary, creator, family, unread mark nor permission mode: they stay as they
            // were (records 121, 136, 189); the sessions it made name it by its new name, so a rename cuts no creation
            // family (rule 1)
            sessions.add(x.name().equals(i.previousName())
                    ? saved(x, spec.withCarried(x.spec().carried()).withCreatedBy(x.spec().createdBy())
                    .withFamily(x.spec().family()).withUnread(x.spec().unreadMillis())
                    .withPlanMode(x.spec().planMode()))
                    : renamed && x.spec().createdBy().equals(i.previousName())
                    ? x.withSpec(x.spec().withCreatedBy(spec.name())) : x);
        }
        AppState next = s.withSessions(sessions);
        final List<Effect> effects = new ArrayList<>();
        effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        if (renamed) {
            next = withRunsOf(rebindSession(next, i.previousName(), spec.name()), i.previousName(), spec.name());
            next = retitleOwnPanel(next, spec.name());
            effects.add(new Effect.ForgetSession(i.previousName()));
            effects.add(savePanels(next));
            if (!spec.claudeSessionId().isEmpty()) {
                effects.add(new Effect.LoadHistory(spec));
            }
        }
        if (old.status().isUsable() && !old.spec().withUnread(0L).equals(spec.withUnread(0L))) {
            next = notice(clock, next, Notice.Level.INFO, "Session " + spec.name()
                    + ": changes apply at the next start", Notice.session(spec.name()));
        }
        return new Transition(next, effects);
    }

    /**
     * Removes the session and its own panel, open or closed, whose file is deleted; documents attached to it stay,
     * detached. The conversation stays in Claude Code's files.
     */
    static Transition removeSession(final Clock clock, AppState s, final String name) {
        final Optional<SessionState> session = s.session(name);
        if (session.isEmpty()) {
            return Transition.of(s);
        }
        final List<Effect> effects = new ArrayList<>();
        final Optional<PanelState> own = s.homePanel(name);
        if (own.isPresent()) {
            final Transition dropped = PanelRules.dropPanel(clock, s, own.get().id(), true);
            s = dropped.state();
            effects.addAll(dropped.effects().stream().filter(e -> !(e instanceof Effect.SavePanels)).toList());
        }
        final Optional<PanelState> closedOwn = s.closedPanelOfSession(name);
        if (closedOwn.isPresent()) {
            final PanelId gone = closedOwn.get().id();
            s = s.withClosed(s.closed().stream().filter(p -> !p.id().equals(gone)).toList());
            effects.add(new Effect.DeletePanel(gone));
        }
        if (session.get().status() != Status.CLOSED) {
            effects.add(new Effect.StopClaude(name));
        }
        effects.add(new Effect.ForgetSession(name));
        AppState next = clear(ApprovalRules.withdrawApprovals(s, name, "session removed", effects),
                Notice.session(name));
        // the sessions it made pass to its own creator, so a removal cuts no creation family (rule 1); those of a
        // family's root, which the user made, then have no creator, and keep the family by recording its root
        final String creator = session.get().spec().createdBy();
        final String family = creator.isEmpty() ? next.familyRoot(name) : "";
        next = next.withSessions(next.sessions().stream().filter(x -> !x.name().equals(name))
                .map(x -> x.spec().createdBy().equals(name)
                        ? x.withSpec(orphaned(x.spec().withCreatedBy(creator), family)) : x).toList());
        // not the empty name, which is the user's, nor this one, which a new session may take: only the user may
        // replace them
        next = withRunsOf(rebindSession(next, name, ""), name, name + " (removed)");
        if (own.isPresent() || closedOwn.isPresent()) {
            next = notice(clock, next, Notice.Level.INFO, "Removed session " + name + " and its panel");
        }
        effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        effects.add(savePanels(next));
        return new Transition(next, effects);
    }

    static Transition importSessions(final Clock clock, final AppState s, final List<SessionSpec> specs) {
        final Set<String> names = new HashSet<>();
        final Set<String> ids = new HashSet<>();
        for (final SessionState x : s.sessions()) {
            names.add(x.name());
            ids.add(x.spec().claudeSessionId());
        }
        final List<SessionState> sessions = new ArrayList<>(s.sessions());
        final List<Effect> effects = new ArrayList<>();
        int added = 0;
        for (final SessionSpec spec : specs) {
            if (names.contains(spec.name()) || (!spec.claudeSessionId().isEmpty()
                    && ids.contains(spec.claudeSessionId()))) {
                continue;
            }
            names.add(spec.name());
            ids.add(spec.claudeSessionId());
            sessions.add(SessionState.closed(spec));
            effects.add(new Effect.LoadHistory(spec));
            added++;
        }
        final AppState next = s.withSessions(sessions);
        if (added > 0) {
            effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        }
        if (added == 1) {
            // the usual "import, then talk": one conversation, opened in its own panel
            final String name = next.sessions().getLast().name();
            final Shared.Fresh fresh = freshPanel(next);
            final Transition opened = PanelRules.openSession(clock, fresh.state(),
                    new Intent.OpenSession(name, fresh.state().focused(), fresh.id()));
            effects.addAll(opened.effects());
            return new Transition(notice(clock, opened.state(), Notice.Level.INFO, "Imported " + name
                    + " and opened it in its own panel"), effects);
        }
        return new Transition(notice(clock, next, Notice.Level.INFO, "Imported " + added + " of " + specs.size()
                + " sessions"), effects);
    }

    static Transition startSession(final AppState s, final String name) {
        return s.session(name)
                .filter(x -> !x.status().isUsable() && x.status() != Status.CLOSING)
                .map(x -> new Transition(s.withSession(x.withStatus(Status.OPENING, "")),
                        List.of(new Effect.StartClaude(x.spec()))))
                .orElse(Transition.of(s));
    }

    /**
     * A stopped session starts on a new conversation; the spec is saved first, so a crash mid-start resumes nothing
     * old.
     */
    static Transition startFresh(final Clock clock, final AppState s, final String name) {
        final Optional<SessionState> found = s.session(name).filter(x -> !x.status().isUsable()
                && x.status() != Status.CLOSING);
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        final SessionState x = found.get();
        final String previous = x.spec().claudeSessionId();
        // a new conversation has nothing to reflect on yet
        final SessionState fresh = x.withSpec(x.spec().restarted()).withStatus(Status.OPENING, "")
                .withReflection(Reflection.FRESH)
                // a new conversation: due and the automatic checkpoint arm together (record 129)
                .withCheckpointArmed(true);
        AppState next = s.withSession(fresh);
        if (!previous.isEmpty()) {
            next = notice(clock, next, Notice.Level.INFO, "Session " + name + ": new conversation; the previous one ("
                    + previous
                    + ") can be imported again", Notice.session(name));
        }
        return new Transition(next, List.of(new Effect.SaveSessions(sessionSpecs(next)),
                new Effect.StartClaude(fresh.spec())));
    }

    /** The named sessions first, in the order given; the rest after them as they were. Saved, so a restart keeps it. */
    static Transition orderSessions(final AppState s, final List<String> names) {
        final List<SessionState> ordered = new ArrayList<>(s.sessions().size());
        for (final String name : names) {
            s.session(name).filter(x -> !ordered.contains(x)).ifPresent(ordered::add);
        }
        for (final SessionState x : s.sessions()) {
            if (!ordered.contains(x)) {
                ordered.add(x);
            }
        }
        if (ordered.equals(s.sessions())) {
            return Transition.of(s);
        }
        final AppState next = s.withSessions(ordered);
        return new Transition(next, List.of(new Effect.SaveSessions(sessionSpecs(next))));
    }

    static Transition stopSession(final AppState s, final String name) {
        return s.session(name)
                .filter(x -> x.status().isUsable())
                .map(x -> new Transition(s.withSession(x.withStatus(Status.CLOSING, "").withStopped()),
                        List.<Effect>of(new Effect.StopClaude(name))))
                .orElse(Transition.of(s));
    }

    static Transition sessionSetting(final Clock clock, final AppState s, final String name, final String value,
            final boolean model) {
        final Optional<SessionState> found = s.session(name);
        if (found.isEmpty() || value.isBlank()) {
            return Transition.of(s);
        }
        final Optional<String> refused = model ? modelRefusal(s, name, value) : Optional.empty();
        if (refused.isPresent()) {
            return Transition.of(notice(clock, s, Notice.Level.ERROR, refused.get(), Notice.session(name)));
        }
        final SessionState x = found.get();
        SessionState updated = saved(x, model ? x.spec().withModel(value) : x.spec().withEffort(value));
        final List<Effect> effects = new ArrayList<>();
        if (x.status() == Status.OPEN) {
            effects.add(new Effect.SendToClaude(name, (model ? "/model " : "/effort ") + value, "settings"));
            updated = updated.withTurns(updated.pendingTurns() + 1, clock.millis());
        }
        final AppState next = s.withSession(updated);
        effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        return new Transition(next, effects);
    }

    static Transition sessionInit(final Clock clock, final AppState s, final Intent.SessionInit i) {
        final Optional<SessionState> found = s.session(i.name());
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        SessionState x = found.get().withInfo(i.info(), clock.millis());
        if (x.status() == Status.OPENING) {
            x = x.withStatus(Status.OPEN, "");
        }
        final List<Effect> effects = new ArrayList<>();
        final String id = i.info().claudeSessionId();
        final String previous = x.spec().claudeSessionId();
        // a resumed conversation that reports another id was left for a new one: /clear, under -p too
        final boolean cleared = !id.isEmpty() && !previous.isEmpty() && !id.equals(previous) && x.spec()
                .startMode() == StartMode.RESUME;
        if (!id.isEmpty() && (!id.equals(previous) || x.spec().startMode() != StartMode.RESUME)) {
            x = x.withSpec(x.spec().resumable(id));
        }
        // the new conversation starts empty: its context is known only once its first turn reports it, so nothing
        // reads the old one's as near the checkpoint
        AppState next = s.withSession(cleared ? x.withReflection(Reflection.FRESH).withCheckpointArmed(true)
                .withUsage(x.costUsd(), 0L, x.contextWindow(), clock.millis()) : x);
        if (cleared) {
            final String carried = x.spec().carried().isEmpty() ? ""
                    : "; the checkpoint's summary goes in front of the next prompt";
            next = notice(clock, next, Notice.Level.INFO, "Session " + x.name()
                    + ": new conversation; the previous one (" + previous
                    + ") can be imported again" + carried, Notice.session(x.name()));
        }
        if (!x.spec().equals(found.get().spec())) {
            effects.add(new Effect.SaveSessions(sessionSpecs(next)));
        }
        return new Transition(next, effects);
    }

    static Transition sessionExited(final Clock clock, final AppState s, final Intent.SessionExited i) {
        final Optional<SessionState> found = s.session(i.name());
        if (found.isEmpty()) {
            return Transition.of(s);
        }
        SessionState x = found.get();
        final boolean expected = x.status() == Status.CLOSING || i.exitCode() == 0;
        final long nowMillis = clock.millis();
        // the process took its turn or its background work with it: where the work got to is the outcome
        final boolean working = x.isBusy() || x.isAwaitingHandOff() && x.lastTurnError().isEmpty();
        x = x.withStatus(expected ? Status.CLOSED : Status.FAILED, expected ? "" : i.error())
                .withTurns(0, nowMillis)
                .withActivity("", nowMillis)
                .withoutTasks()
                // the checkpoint's turn ended with the process: its conversation is not compacted, nor the session
                // locked
                .withCheckpointCompacts(false)
                .withCheckpointTurns(0);
        if (working) {
            x = finished(s, x, nowMillis);
        }
        final List<Effect> effects = new ArrayList<>();
        AppState next = ApprovalRules.withdrawApprovals(s.withSession(x), i.name(), "session ended", effects);
        if (!expected) {
            // -1: the process never started; the transcript holds the same text, so the notice says only what happened
            final String text = i.exitCode() == -1 ? "Session " + i.name() + " could not start: " + i.error()
                    : "Session " + i.name() + " exited [code=" + i.exitCode() + "] " + i.error();
            next = notice(clock, next, Notice.Level.ERROR, text, Notice.session(i.name()));
        }
        return new Transition(next, effects);
    }

    /** A sub-agent's conversation sits beside its session's, so a session without one has none to show. */
    static Transition openSubagent(final Clock clock, final AppState s, final Intent.OpenSubagent i) {
        final String conversation = s.session(i.session()).map(x -> x.spec().claudeSessionId()).orElse("");
        if (conversation.isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.INFO, "Session " + i.session()
                    + ": the session has no conversation yet",
                    Notice.session(i.session())));
        }
        return new Transition(s, List.of(new Effect.ShowSubagent(i.session(), conversation, i.toolUseId())));
    }

    static Transition sessionRanAt(final AppState s, final Intent.SessionRanAt i) {
        return s.session(i.name())
                .map(x -> Transition.of(s.withSession(x.withInfo(
                        x.info().ranAt(i.model(), i.effort(), i.firstOfTurn())))))
                .orElse(Transition.of(s));
    }

    static Transition sessionBranch(final AppState s, final Intent.SessionBranch i) {
        return Transition.of(s.withSession(i.name(), x -> x.withBranch(i.branch())));
    }

    /**
     * The session's estimate, each part due {@code minutes} from now; a part with no text or no minutes is cleared.
     * Kept until the next estimate replaces it, with the run and the turn history it had; see {@link #estimate}. A
     * timebox given at a time {@link #boxGivenAt} cannot read, or a percent out of range, leaves the state as it is;
     * {@link Reducer#refusal} says why.
     */
    static Transition sessionEta(final Clock clock, final AppState s, final Intent.SessionEta i) {
        final long nowMillis = clock.millis();
        final OptionalLong given = boxGivenAt(i, nowMillis);
        if (given.isEmpty() || i.percent() < -1 || i.percent() > 100) {
            return Transition.of(s);
        }
        return Transition.of(s.withSession(i.name(), x -> x.withEta(estimate(i, x, given.getAsLong(), nowMillis))));
    }

    /**
     * Why {@code i} would leave the estimate as it is: a time its timebox was given at that does not read, or a percent
     * outside 0 to 100 that is not -1, the value for none given.
     */
    static Optional<String> etaRefusal(final Intent.SessionEta i) {
        if (i.percent() < -1 || i.percent() > 100) {
            return Optional.of("percent must be 0 to 100, or -1 for none [percent=" + i.percent() + "]");
        }
        // whether the text reads does not depend on the time it is read at: read it at the latest
        return boxGivenAt(i, Long.MAX_VALUE).isPresent() ? Optional.empty()
                : Optional.of("box_given_utc \"" + i.boxGiven() + "\" is neither HH:mm in UTC nor an ISO-8601 instant");
    }

    /**
     * When the timebox was given: now for an empty text, the last {@code HH:mm} in UTC at or before now, or an
     * ISO-8601 instant from the epoch to year 9999, now when it is still to come; empty for a text that is none of
     * these.
     */
    static OptionalLong boxGivenAt(final Intent.SessionEta i, final long nowMillis) {
        final String text = i.boxGiven().strip();
        if (text.isEmpty()) {
            return OptionalLong.of(nowMillis);
        }
        // told by its shape, not by a failed parse: an ISO-8601 instant has a 'T' (or 't', which the parser takes)
        // between date and time, H:mm none
        if (text.indexOf('T') < 0 && text.indexOf('t') < 0) {
            try {
                final LocalTime at = LocalTime.parse(text, DateTimeFormatter.ofPattern("H:mm"));
                final ZonedDateTime now = Instant.ofEpochMilli(nowMillis).atZone(ZoneOffset.UTC);
                ZonedDateTime given = now.with(at).truncatedTo(ChronoUnit.MINUTES);
                if (given.isAfter(now)) {
                    given = given.minusDays(1);
                }
                return OptionalLong.of(given.toInstant().toEpochMilli());
            } catch (final DateTimeParseException _) {
                return OptionalLong.empty(); // no 'T': not an instant either
            }
        }
        try {
            final Instant at = OffsetDateTime.parse(text).toInstant();
            if (at.isBefore(Instant.EPOCH) || at.isAfter(LATEST)) {
                return OptionalLong.empty();
            }
            // a time still to come is now: the box cannot have been given later than the estimate that names it
            return OptionalLong.of(Math.min(at.toEpochMilli(), nowMillis));
        } catch (final DateTimeParseException _) {
            return OptionalLong.empty();
        }
    }

    static Transition sessionSubject(final AppState s, final Intent.SessionSubjectRead i) {
        return Transition.of(s.withSession(i.name(), x -> x.withSubject(i.subject())));
    }

    /**
     * A model call's context. One that read below the threshold starts a crossing of its own, mid-turn too: a task that
     * runs on for one long turn after a carry-on gets its next checkpoint, and each repeat takes that much real work. A
     * compaction that cannot get below the threshold reads no such context, so nothing repeats (record 129).
     */
    static Transition sessionContext(final AppState s, final Intent.SessionContext i, final int percent) {
        return Transition.of(s.withSession(i.name(), x -> {
            final SessionState known = x.withContext(i.tokens(), i.window());
            // a checkpoint command's own calls start below the threshold and may cross it: that crossing is the
            // command's, so they arm nothing and the turn's end runs no second checkpoint (record 129)
            final boolean below = i.tokens() > 0 && !x.isCheckpointing()
                    && Reflection.below(known.contextTokens(), known.contextWindow(), percent);
            return below ? known.withCheckpointArmed(true).withCarriedOn(false) : known;
        }));
    }

    /**
     * Why {@code x} cannot become {@code spec} for its engine: it moves to the other one while its process runs, which
     * would write its conversation's id back into the session, or {@link #conversationRefusal}. Empty when it can.
     */
    private static Optional<String> engineRefusal(final AppState s, final SessionState x, final SessionSpec spec) {
        final Engine from = Engine.of(x.spec().model());
        final Engine to = Engine.of(spec.model());
        if (from != to && x.status() != Status.CLOSED && x.status() != Status.FAILED) {
            return Optional.of("Session " + x.name() + " runs on " + from.title() + "; stop it before moving it to "
                    + to.title());
        }
        final String id = spec.claudeSessionId();
        return conversationRefusal(x.spec().claudeSessionId().equals(id) ? Optional.of(x) : holder(s, id), spec);
    }

    /** The first session on conversation {@code id}; one that starts a new conversation holds none, whatever its id. */
    private static Optional<SessionState> holder(final AppState s, final String id) {
        return s.sessions().stream().filter(x -> x.spec().startMode() != StartMode.NEW
                && x.spec().claudeSessionId().equals(id)).findFirst();
    }

    /**
     * Why {@code spec}'s engine cannot take the conversation it continues or copies: it is the other engine's (ADR
     * 0197). It is the engine's of {@code holder}, the session on it; one no session holds was picked among the stored
     * ones, which are Claude Code's alone. Empty when it can, for a new conversation, whose start replaces the id, and
     * when the holder failed without its engine ever reporting the conversation: its model may be the wrong one, and
     * this puts it right.
     */
    private static Optional<String> conversationRefusal(final Optional<SessionState> holder, final SessionSpec spec) {
        final String id = spec.claudeSessionId();
        final Engine to = Engine.of(spec.model());
        if (spec.startMode() == StartMode.NEW || id.isEmpty()
                || holder.map(x -> Engine.of(x.spec().model())).orElse(Engine.CLAUDE) == to
                || holder.filter(x -> x.status() == Status.FAILED && !x.info().claudeSessionId().equals(id))
                .isPresent()) {
            return Optional.empty();
        }
        final String why = holder.map(x -> "the conversation is " + Engine.of(x.spec().model()).title() + "'s")
                .orElse("no session holds the conversation, and the stored ones are Claude Code's");
        return Optional.of("Session " + spec.name() + " cannot run on " + to.title() + ": " + why
                + "; pick a new conversation in its settings, or make a new session");
    }

    /**
     * {@code x} saved as {@code spec}. Moved to the other engine it keeps nothing of the former one: not the id a new
     * conversation would replace, which the settings would offer again as its own, nor what its last run reported.
     */
    private static SessionState saved(final SessionState x, final SessionSpec spec) {
        if (Engine.of(x.spec().model()) == Engine.of(spec.model())) {
            return x.withSpec(spec);
        }
        return x.withSpec(spec.startMode() == StartMode.NEW ? spec.restarted() : spec).withInfo(SessionInfo.NONE);
    }

    /** {@code spec}, its creator removed, of the family whose root was {@code family}; as it is when that is empty. */
    private static SessionSpec orphaned(final SessionSpec spec, final String family) {
        return family.isEmpty() ? spec : spec.withFamily(family);
    }

    /** The session's own panel, open or closed, titled with its name. */
    private static AppState retitleOwnPanel(final AppState s, final String name) {
        final List<PanelState> panels = s.panels().stream().map(p -> !p.document() && p.session().equals(name)
                ? p.withTitle(name) : p).toList();
        final List<PanelState> closed = s.closed().stream().map(p -> !p.document() && p.session().equals(name)
                ? p.withTitle(name) : p).toList();
        return s.withPanels(panels, s.focused()).withClosed(closed);
    }

    private static AppState rebindSession(final AppState s, final String from, final String to) {
        final List<PanelState> panels = new ArrayList<>(s.panels().size());
        for (final PanelState p : s.panels()) {
            panels.add(p.session().equals(from) ? p.withSession(to) : p);
        }
        // closed panels keep their bindings, so they follow renames and removals too
        final List<PanelState> closed = s.closed().stream().map(p -> p.session().equals(from) ? p.withSession(to) : p)
                .toList();
        return s.withPanels(panels, s.focused()).withClosed(closed);
    }

    /** The statements session {@code from} sent, as sent by {@code to}: a run is the session's, not its name's. */
    private static AppState withRunsOf(final AppState s, final String from, final String to) {
        return s.withRuns(s.runs().stream().map(r -> r.from().equals(from) ? r.withFrom(to) : r).toList());
    }

    /**
     * Session {@code x}'s next estimate and run. A task is its timebox's time, else its goal: the same one again goes
     * on, from its start and with its last percent unless {@code i} gives one; another starts at the timebox's time,
     * else at the turn's start, with no percent. A timebox repeated with no time keeps the time it was given at. A call
     * with no goal and no timebox but a percent reports progress on the running task, whose goal and timebox it keeps;
     * one with neither and no percent ends it. A percent of 100 ends the run; a turn's run goes on to the turn's end.
     */
    private static SessionEta estimate(final Intent.SessionEta i, final SessionState x, final long givenMillis,
                                       final long nowMillis) {
        final SessionEta prev = x.eta();
        final SessionEta.Run old = prev.run();
        final boolean task = old.running() && old.source() != SessionEta.Run.Source.DEFAULT;
        final boolean step = !i.step().isBlank() && i.stepMinutes() > 0;
        final boolean goal = !i.goal().isBlank() && i.goalMinutes() > 0;
        final boolean box = i.boxMinutes() > 0;
        final int percent = i.percent();
        final String stepText = step ? i.step().strip() : "";
        final long stepAtMillis = step ? nowMillis + i.stepMinutes() * 60_000L : 0L;
        if (!goal && !box && percent >= 0 && task) {
            final SessionEta.Run progress = percent == 100 ? old.withPercent(percent, nowMillis).endedAt(nowMillis)
                    : old.withPercent(percent, nowMillis);
            return new SessionEta(stepText, stepAtMillis, prev.goal(), prev.goalAtMillis(), prev.boxMinutes(),
                    prev.boxGivenAtMillis(), nowMillis, progress, prev.turnMillis());
        }
        final boolean sameBox = box && task && old.source() == SessionEta.Run.Source.BOX
                && prev.boxMinutes() == i.boxMinutes()
                && i.boxGiven().isBlank();
        final long boxGivenMillis = sameBox ? prev.boxGivenAtMillis() : givenMillis;
        final SessionEta kept = new SessionEta(stepText, stepAtMillis, goal ? i.goal().strip() : "",
                goal ? nowMillis + i.goalMinutes() * 60_000L : 0L, box ? i.boxMinutes() : 0, box ? boxGivenMillis : 0L,
                nowMillis, old, prev.turnMillis());
        SessionEta.Run next;
        if (kept.hasTask()) {
            final boolean same = task && (box ? old.source() == SessionEta.Run.Source.BOX
                    && kept.boxGivenAtMillis() == prev.boxGivenAtMillis()
                    : old.source() == SessionEta.Run.Source.ESTIMATE && kept.goal().equals(prev.goal()));
            final long startedMillis = box ? kept.boxGivenAtMillis()
                    : same ? old.startedMillis()
                    : old.running() && old.source() == SessionEta.Run.Source.DEFAULT ? old.startedMillis()
                    : x.turnStartedMillis() > 0L ? x.turnStartedMillis() : nowMillis;
            final long deadlineMillis = box ? kept.boxGivenAtMillis() + kept.boxMinutes() * 60_000L
                    : kept.goalAtMillis();
            final SessionEta.Run.Source source = box ? SessionEta.Run.Source.BOX : SessionEta.Run.Source.ESTIMATE;
            next = percent >= 0 ? new SessionEta.Run(startedMillis, deadlineMillis, source, percent, nowMillis, 0L)
                    : same ? new SessionEta.Run(startedMillis, deadlineMillis, source, old.percent(),
                            old.percentAtMillis(), 0L)
                    : new SessionEta.Run(startedMillis, deadlineMillis, source, -1, 0L, 0L);
        } else {
            next = old.running() && percent >= 0 ? old.withPercent(percent, nowMillis) : old;
            if (task && percent < 0) {
                next = next.endedAt(nowMillis);
            }
        }
        if (next.running() && percent == 100) {
            next = next.endedAt(nowMillis);
        }
        return kept.withRun(next);
    }

    /**
     * A save refused: why, in the words of the reducer's notice, and the notice's subject.
     *
     * @param subject the session the notice is about ({@link Notice#session}), empty when it concerns none of them: the
     *                saved session's own when a new one is refused, the edited one's when its edit is, none when the
     *                edited session is gone or the new name is another session's
     */
    record Refusal(String reason, String subject) {
    }
}
