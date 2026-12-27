package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.core.loop.ExecutorStop;
import dev.marregui.comando.core.loop.Threads;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.port.ClaudePort;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.port.McpGateway;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.SessionSubject;
import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.core.transcript.Transcript;
import dev.marregui.comando.core.transcript.TranscriptRegistry;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * The Claude port. Each session has a strand, a single-thread executor that is the only writer of the
 * session's transcript and the only owner of its process; stdout lines, prompts, history loads and exits
 * all run there in order. Every port method returns at once.
 */
public final class ClaudeAdapter implements ClaudePort, AutoCloseable {

    /**
     * The per-server timeout written into a session's MCP configuration: it also raises Claude Code's idle window, so
     * an approval card can wait for the user. It is five minutes past the approval timeout (24 h), so comando denies a
     * card before Claude Code drops the call (the user's decision, 2026-11-10: a card waits while its session waits).
     */
    public static final Duration MCP_TIMEOUT = Duration.ofHours(24).plusMinutes(5);

    /** The most sub-agent views that follow their file at once; opening another stops the oldest. */
    static final int TAILS = 4;
    /** How often a followed sub-agent's file is looked at: a choice, soon enough for a reader of its view. */
    static final long TAIL_EVERY_MILLIS = 2_000;
    /**
     * A sub-agent's file that has not grown for this long stops being followed, a backstop: a sub-agent writes nothing
     * while a tool runs or the model answers, often for minutes, so its end is read from the stream or its meta file.
     */
    static final long TAIL_IDLE_MILLIS = 10 * 60_000;
    /** What a sub-agent's tab says of its following (record 109): its view's {@link ViewSpec.Agent#state()}. */
    static final String FOLLOWING = "Updating while the sub-agent runs.";
    static final String ENDED = "The sub-agent ended.";
    static final String STOPPED_SESSION = "Not updated any more: the session stopped.";
    static final String STOPPED_IDLE = "Not updated any more: the sub-agent wrote nothing for "
            + TAIL_IDLE_MILLIS / 60_000 + " min. The transcript link on its card follows it again.";
    static final String STOPPED_TOO_MANY = "Not updated any more: " + TAILS
            + " newer sub-agent views follow theirs. The transcript link on its card follows it again.";
    private static final System.Logger LOG = System.getLogger(ClaudeAdapter.class.getName());
    /** How long a stop waits after the closed input before its SIGTERM: a choice, time for SessionEnd hooks. */
    private static final long TERMINATE_AFTER_MILLIS = 3_000;
    /** How long a stop, or a close, waits after the SIGTERM before its SIGKILL: a choice, time for a cleanup. */
    private static final long KILL_AFTER_MILLIS = 2_000;
    /** How long close and forget wait for a killed process, as a start does for a former one's. */
    private static final long KILLED_WAIT_MILLIS = FormerProcesses.KILLED_WAIT_MILLIS;
    /**
     * How long a start waits for its conversation's former process: two whole stops with the wait after the kill, as
     * the stop may be asked for only after a start under way on the removed session's strand.
     */
    private static final long FORMER_WAIT_MILLIS =
            2 * (TERMINATE_AFTER_MILLIS + KILL_AFTER_MILLIS + KILLED_WAIT_MILLIS);

    private final IntentSink sink;
    private final TranscriptRegistry transcripts;
    private final McpGateway mcp;
    private final ClaudeSettings settings;
    /** The sessions' processes, and those a crashed comando left running. */
    private final SessionProcesses processes;
    /** How long after a process's exit a child of it may hold its stdout open ({@link ClaudeProcess#DRAIN_MILLIS}). */
    private final Duration drain;
    /** Whether a signal reaches a process of a session ({@link ChildTree#ANY}). */
    private final Predicate<ProcessHandle> reaches;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer =
            Threads.timedStrand("claude-timer");
    /** Reads the plans' usage limits; a thread of its own, as a read can take seconds. */
    private final ScheduledExecutorService planUsage =
            Threads.timedStrand("plan-usage");
    /** Reads sub-agent files and follows the open ones; a thread of its own, as a read can take a while. */
    private final ScheduledExecutorService subagents =
            Threads.timedStrand("subagent-tail");
    /** The sub-agent views following their file, by tool-use id, oldest first. Confined to {@link #subagents}. */
    private final LinkedHashMap<String, Tail> tails = new LinkedHashMap<>();
    /**
     * The sub-agent view titles given, title to tool-use id: a view is found by its title alone, so two sub-agents
     * with the same description get distinct ones. Confined to {@link #subagents}; the oldest go first.
     */
    private final Map<String, String> titles = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, String> eldest) {
            return size() > 256;
        }
    };
    /**
     * Every run whose process started and whose exit is not handled yet, with its session's name: written on the
     * session's strand, read by {@link #close} after the strands stop, so a run whose SIGTERM task never ran (a strand
     * cut at its bound) is still ended.
     */
    private final Map<Run, String> started = new ConcurrentHashMap<>();
    /**
     * The runs asked to end and the sessions removed, which a start on their conversation waits for. The runs are read
     * by {@link #close} as well, which ends what the timer no longer will.
     */
    private final FormerProcesses<Session, Run> former;
    /** The records of deliveries a later comando wrote whose user is told so, once each (record 133); any strand. */
    private final Set<Path> toldRefused = ConcurrentHashMap.newKeySet();
    /** Each process's stdin writer and exit waiter; closed at the end of {@link #close}, after the processes. */
    private final Errands helpers = new Errands("claude-process");
    /** The follow period in force; tests shorten it. */
    long tailEveryMillis = TAIL_EVERY_MILLIS;
    /** The idle backstop in force; tests shorten it. */
    long tailIdleMillis = TAIL_IDLE_MILLIS;
    /**
     * Set once by {@link #close}; read by the port's callers, the strands, the plan-usage and the sub-agent threads.
     */
    private volatile boolean closed;
    /** The last Codex read's problem, so that the same one is logged once; touched only on {@link #planUsage}. */
    private String lastCodexProblem = "";
    /**
     * Where the turns', sub-agents' and plan usage's metrics go (record 110); none until {@link #metrics} sets them.
     * Written by the caller that sets the adapter up; read by the strands and the plan-usage thread.
     */
    private volatile MetricsLog metrics = MetricsLog.NONE;
    /**
     * Whether comando runs the sessions' checkpoints (record 129): false, the default, for tests and tools, whose
     * reducer never checkpoints; the window's threshold is always on (10 % or more).
     * Written by the caller that sets the adapter up; read by the strands.
     */
    private volatile boolean checkpointByComando;

    public ClaudeAdapter(final IntentSink sink, final TranscriptRegistry transcripts, final McpGateway mcp,
            final ClaudeSettings settings) {
        this(sink, transcripts, mcp, settings, Duration.ofMillis(ClaudeProcess.DRAIN_MILLIS),
                Duration.ofMillis(FORMER_WAIT_MILLIS), ChildTree.ANY);
    }

    /**
     * As the public constructor, with {@code drain} in place of {@link ClaudeProcess#DRAIN_MILLIS},
     * {@code formerWait} in place of {@link #FORMER_WAIT_MILLIS} and {@code reaches} in place of
     * {@link ChildTree#ANY}; for tests.
     */
    ClaudeAdapter(final IntentSink sink, final TranscriptRegistry transcripts, final McpGateway mcp,
            final ClaudeSettings settings, final Duration drain, final Duration formerWait,
            final Predicate<ProcessHandle> reaches) {
        this.sink = sink;
        this.transcripts = transcripts;
        this.mcp = mcp;
        this.settings = settings;
        this.drain = drain;
        this.reaches = reaches;
        this.former = new FormerProcesses<>(s -> s.conversation, run -> run.conversation, run -> run.process.ended(),
                Run::isAlive, run -> run.process.living(), formerWait);
        deleteStaleConfigs(settings.runDir());
        this.processes = SessionProcesses.in(settings.runDir());
    }

    /** Keeps the metrics in {@code log}; called before the first session starts. */
    public void metrics(final MetricsLog log) {
        metrics = log;
    }

    /**
     * From now on every session launched gets {@code CONTEXT_CHECKPOINT_BY=comando}: comando's reducer runs its
     * checkpoint at the window's threshold; called before the first session starts.
     */
    public void checkpointByComando() {
        checkpointByComando = true;
    }

    @Override
    public void start(final SessionSpec spec) {
        final Session s = session(spec.name());
        s.run(() -> startProcess(s, spec));
    }

    @Override
    public void stop(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            sink.dispatch(new Intent.SessionExited(name, 0, ""));
            return;
        }
        s.run(() -> stopProcess(s));
    }

    @Override
    public void send(final String name, final String text, final String origin, final String preface) {
        send(name, text, origin, preface, false);
    }

    @Override
    public void send(
            final String name,
            final String text,
            final String origin,
            final String preface,
            final boolean delivered
    ) {
        final Session s = session(name);
        s.run(() -> {
            s.mapper.prompt(text, origin, delivered);
            s.transcript.changed();
            if (s.current == null || !s.current.isAlive()) {
                if (s.startFailed) {
                    // the failed start already said why, in the transcript and on the status bar; this note only says
                    // that the prompt went nowhere
                    s.mapper.note(Block.NoteKind.INFO, "Not sent: the session could not start (the reason is above)");
                    s.transcript.changed();
                    sink.dispatch(new Intent.SessionTurnEnded(name, 0, -1.0, -1L, 0L, true, "session could not start"));
                    return;
                }
                s.mapper.note(Block.NoteKind.ERROR, "Session is not running; the prompt was not sent");
                s.transcript.changed();
                sink.dispatch(new Intent.SessionTurnEnded(name, 0, -1.0, -1L, 0L, true, "session not running"));
                return;
            }
            if (delivered) {
                // before the line: Claude Code may store it before the write returns
                delivered(s).add(System.currentTimeMillis(), preface + text);
            }
            sendLine(s, preface + text, delivered);
        });
    }

    @Override
    public void interrupt(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            return;
        }
        s.run(() -> {
            if (s.current != null && s.current.isAlive()) {
                s.current.process.send(interruptRequest());
            }
        });
    }

    /**
     * On the session's strand, so no line of the stream lands between the clear and the mapper forgetting where its
     * blocks were: a result for a call made before the clear finds no block and is dropped.
     */
    @Override
    public void clearTranscript(final String name) {
        final Session s = sessions.get(name);
        if (s == null) {
            return;
        }
        s.run(() -> {
            s.transcript.clear();
            s.subjects.rewind(); // the tab empties, the conversation goes on: what it wrote to stands
            s.mapper.forgetBlocks();
            s.transcript.changed();
        });
    }

    @Override
    public void loadHistory(final SessionSpec spec) {
        if (spec.claudeSessionId().isEmpty()) {
            return;
        }
        final Session s = session(spec.name());
        s.run(() -> {
            if (s.current != null) {
                return; // a live session's transcript is already current
            }
            final Path file = findTranscript(spec.claudeSessionId());
            if (file == null) {
                // a conversation a checkpoint cleared has no file until its first prompt; what it carries still shows
                if (!spec.carried().isEmpty()) {
                    s.transcript.clear();
                    s.subjects.forget();
                    s.mapper.carried(spec.carried());
                    s.transcript.changed();
                    readSubject(s, Path.of(spec.workDir()));
                }
                return;
            }
            s.transcript.clear();
            s.subjects.forget();
            s.mapper.deliveries(delivered(s).matcher());
            try {
                Mapped.read(file, m -> {
                    m.lines(bytes -> {
                        final String line = Mapped.decode(bytes);
                        if (!line.isBlank()) {
                            s.mapper.acceptHistory(line);
                        }
                        return true;
                    });
                    return null;
                });
            } catch (final IOException e) {
                s.mapper.note(Block.NoteKind.ERROR, "Cannot read the stored conversation: " + e.getMessage());
            }
            s.mapper.endHistory(); // its last turn's end, when it ended: its answer reads as the conclusion
            s.mapper.endRunningTools(); // a call the stored conversation never answered will not be answered now
            // the session bar's context from the start
            s.mapper.reportContext(metrics.lastContext(spec.claudeSessionId()));
            s.mapper.note(Block.NoteKind.INFO, "Stored conversation " + spec.claudeSessionId()
                    + " loaded; start the session to continue it");
            if (!spec.carried().isEmpty()) {
                s.mapper.carried(spec.carried());
            }
            s.transcript.changed();
            final Path workDir = Path.of(spec.workDir());
            final String b = branchOf(s, workDir);
            if (!b.isEmpty()) {
                s.branch = b;
                sink.dispatch(new Intent.SessionBranch(spec.name(), b));
            }
            readSubject(s, workDir);
        });
    }

    /**
     * Drops the session. A process still running gets the time a stop gives, whether or not {@link #stop} came before
     * (removing a running session stops it), its token revoked first; its files go once it ended. A session started on
     * the same conversation meanwhile waits for that end, but not for what the process started and no signal ends.
     */
    @Override
    public void forget(final String name) {
        final Session s = sessions.remove(name);
        if (s == null) {
            return;
        }
        former.leaving(s);
        s.run(() -> {
            try {
                endForgotten(s);
            } finally {
                former.left(s);
            }
        });
        s.strand.shutdown();
        stopTails(name, null);
        transcripts.forget(name);
    }

    /**
     * Shows the sub-agent's conversation as a lower view, then, while it runs, renders it again each
     * {@link #TAIL_EVERY_MILLIS} in which the file grew. It stops when the stream says the sub-agent ended (its Agent
     * call's result, or for a background one its task's notification), its meta file says it finished, the session
     * stops, or the file has not grown for {@link #TAIL_IDLE_MILLIS}; the view's last line says which.
     */
    @Override
    public void showSubagent(final String name, final String claudeSessionId, final String toolUseId) {
        try {
            subagents.execute(() -> {
                try {
                    openSubagent(name, claudeSessionId, toolUseId);
                } catch (final RuntimeException e) {
                    if (closed) {
                        return; // quitting: a read or a follow cut short is no failure
                    }
                    LOG.log(System.Logger.Level.ERROR, "cannot open a sub-agent [session=" + name + ", toolUseId="
                            + toolUseId + ']', e);
                    subagentSays(new Intent.Notify(Notice.Level.WARN, "Session " + name
                            + ": cannot open the sub-agent's transcript", false));
                }
            });
        } catch (final RejectedExecutionException _) {
            LOG.log(System.Logger.Level.DEBUG, "adapter closed, sub-agent not shown [session=" + name + ']');
        }
    }

    /**
     * Reads the plans' usage limits now and then every {@code every}, and sends each read to the status bar: Claude's
     * through Claude Code's local {@code /usage} command (no prompt, no tokens, no saved session), then Codex's through
     * {@code codex app-server} (no prompt either), one after the other on the same strand.
     */
    public void watchPlanUsage(final Duration every) {
        final String codex = CodexUsageReader.findExecutable();
        planUsage.scheduleWithFixedDelay(() -> {
            // an exception escaping a periodic task cancels every later run
            try {
                final PlanUsage usage =
                        PlanUsageReader.read(settings.executable(), settings.launch(), settings.runDir());
                if (stopping()) {
                    // close interrupted the read: nothing to tell, and no Codex read starts after it
                    return;
                }
                if (!usage.problem().isEmpty()) {
                    LOG.log(System.Logger.Level.WARNING, "cannot read the plan's usage limits [problem="
                            + usage.problem() + ']');
                }
                sink.dispatch(new Intent.PlanUsageRead(usage));
                usageMetrics(usage);
                final PlanUsage codexUsage =
                        CodexUsageReader.read(codex, CodexUsageReader.TIMEOUT, ZoneId.systemDefault());
                if (stopping()) {
                    return;
                }
                // logged when it changes: without Codex installed, every read fails the same way
                if (!codexUsage.problem().isEmpty() && !codexUsage.problem().equals(lastCodexProblem)) {
                    LOG.log(System.Logger.Level.INFO, "cannot read the Codex plan's usage limits [problem="
                            + codexUsage.problem() + ']');
                }
                lastCodexProblem = codexUsage.problem();
                sink.dispatch(new Intent.PlanUsageRead(codexUsage));
                usageMetrics(codexUsage);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "cannot read the plan usage", e);
            }
        }, 0, every.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Stops every process (SIGTERM, then kill) and the strands. A process already being stopped keeps the rest of its
     * stop's time, so a close lasts up to a stop's length then. Idempotent.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // a read that outlasts the wait sends nothing: it checks closed first
        ExecutorStop.now("claude", Map.of("plan-usage", planUsage, "subagent-tail", subagents));
        // SIGTERM to every process no stop has asked to end, collected on each strand; the strands then stop, so no
        // exit handler runs and this method cleans up after the processes itself: SIGKILL after the grace period,
        // config files with their bearer tokens deleted, tokens revoked
        final Map<String, Run> runs = new ConcurrentHashMap<>();
        final Map<String, ExecutorService> strands = new LinkedHashMap<>();
        for (final Session s : sessions.values()) {
            s.run(() -> {
                if (s.current != null) {
                    runs.put(s.name, s.current);
                    if (s.current.isAlive() && !s.current.stopping) {
                        s.current.stopping = true;
                        s.current.process.terminate();
                        recordWhileEnding(s.current, KILL_AFTER_MILLIS);
                    }
                }
            });
            strands.put(s.name, s.strand);
        }
        // one bound for every session together, so a close with many sessions waits as long as with one
        ExecutorStop.drain("claude", ExecutorStop.WAIT, strands);
        // a run whose strand was cut before its SIGTERM task ran: ended here, without the grace
        final Set<Run> stopping = former.asked();
        final Map<Run, String> ending = new IdentityHashMap<>();
        runs.forEach((name, run) -> ending.put(run, name));
        started.forEach((run, name) -> {
            // a removed session's process is being stopped although it has no strand here
            if (ending.putIfAbsent(run, name) == null && !stopping.contains(run)) {
                LOG.log(System.Logger.Level.WARNING, "claude process not stopped by its strand, killed [session=" + name
                        + ']');
            }
        });
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KILL_AFTER_MILLIS);
        // stopped before the close: Claude Code still at work keeps its stop's time, its SIGTERM coming from the timer,
        // which ends last; where only what it started is left, that gets its SIGTERM here
        final Map<Run, Long> stopEndNanos = new IdentityHashMap<>();
        for (final Run run : stopping) {
            if (run.isAlive()) {
                stopEndNanos.put(run, run.askedNanos
                        + TimeUnit.MILLISECONDS.toNanos(TERMINATE_AFTER_MILLIS + KILL_AFTER_MILLIS));
            } else {
                run.process.terminate();
                stopEndNanos.put(run, deadlineNanos);
            }
        }
        for (final Map.Entry<Run, String> e : ending.entrySet()) {
            final Run run = e.getKey();
            if (run.process != null) {
                run.process.awaitTree(stopEndNanos.getOrDefault(run, deadlineNanos));
                // also when Claude Code exited in time: a child that ignored the SIGTERM is still running
                run.process.kill();
                // a killed process is gone within milliseconds; its file goes with it, or stays for the next comando
                run.process.awaitExit(KILLED_WAIT_MILLIS);
                run.process.closeInput();
            }
            release(run);
            deleteConfig(run);
            mcp.unregister(e.getValue(), run.ticket);
        }
        // no session's current process any more: what is left of its tree
        stopEndNanos.keySet().removeAll(ending.keySet());
        stopEndNanos.forEach((run, endNanos) -> {
            run.process.awaitTree(endNanos);
            run.process.kill();
        });
        started.clear();
        helpers.close();
        ExecutorStop.now("claude", Map.of("claude-timer", timer));
    }

    /** How many sub-agent views follow their file; waits up to 10 s for the tail thread's queued work first. */
    @TestOnly
    int followedSubagents() throws Exception {
        return subagents.submit(tails::size).get(10, TimeUnit.SECONDS);
    }

    /** MCP configurations a previous run left behind when it was killed; their tokens are dead, the files go. */
    private static void deleteStaleConfigs(final Path runDir) {
        if (runDir == null || !Files.isDirectory(runDir)) {
            return;
        }
        try (final var files = Files.newDirectoryStream(runDir, "*.mcp.json")) {
            for (final Path f : files) {
                Files.deleteIfExists(f);
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot clean [dir=" + runDir + ']', e);
        }
    }

    /** The working folder's branch; none in the kit, where every session may start: it says nothing of the work. */
    private static String branchOf(final Session s, final Path workDir) {
        return s.subjects.inKit(workDir) ? "" : GitBranch.of(workDir);
    }

    private static void release(final Run run) {
        if (run.kept != null) {
            run.kept.release();
        }
    }

    private static void deleteConfig(final Run run) {
        if (run.mcpConfig != null) {
            try {
                Files.deleteIfExists(run.mcpConfig);
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "cannot delete [file=" + run.mcpConfig + ']', e);
            }
            run.mcpConfig = null;
        }
    }

    /**
     * A sub-agent ended: its {@code agent} event gets what its own file says it spent (the models it ran on, its model
     * calls and tokens), read on the sub-agent thread, then is written. Without its file, it is written as it is.
     */
    private void agentSpend(final ObjectNode event) {
        final MetricsLog log = metrics;
        try {
            subagents.execute(() -> {
                try {
                    SubagentFiles.find(settings.projectsDir(), event.path("conversation").asString(""),
                                    event.path("tool_use_id").asString(""))
                            .ifPresent(f -> event.set("spend", SubagentFiles.spend(f.transcript())));
                } catch (final RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "cannot read a sub-agent's spend [toolUseId="
                            + event.path("tool_use_id").asString("") + ']', e);
                }
                log.write(event);
            });
        } catch (final RejectedExecutionException _) {
            log.write(event);
        }
    }

    /**
     * The session, made on first use; one made during or after {@link #close} takes no task, so no process starts then.
     * An existing session keeps its strand: close queues each process's SIGTERM there.
     */
    private Session session(final String name) {
        final Session known = sessions.get(name);
        if (known != null) {
            return known;
        }
        final boolean[] made = new boolean[1];
        final Session s = sessions.computeIfAbsent(name, n -> {
            made[0] = true;
            return new Session(n);
        });
        if (made[0] && closed) {
            s.strand.shutdown();
        }
        return s;
    }

    /**
     * The session's record of the prompts comando delivered to it, a file a later comando wrote told to the user once
     * a run; on the session's strand.
     */
    private DeliveredPrompts delivered(final Session s) {
        if (s.delivered == null) {
            final Path file = DeliveredPrompts.fileOf(settings.deliveredDir(), s.name);
            s.delivered = DeliveredPrompts.read(file);
            if (!s.delivered.refused().isEmpty() && toldRefused.add(file)) {
                sink.dispatch(new Intent.Notify(Notice.Level.WARN,
                        "Session " + s.name + ": delivered/" + s.delivered.refused(), false));
            }
        }
        return s.delivered;
    }

    /** Writes one user message to the running process; on the session's strand. */
    private void sendLine(final Session s, final String text, final boolean delivered) {
        final ObjectNode line = Json.object();
        line.put("type", "user");
        if (delivered) {
            line.put("isSynthetic", true);
        }
        final ObjectNode message = line.putObject("message");
        message.put("role", "user");
        message.put("content", text);
        if (!s.current.process.send(line.toString())) {
            // the process's input closed under it (it is exiting): the prompt went nowhere, and the turn says so
            s.mapper.note(Block.NoteKind.ERROR, "The session's input has closed; the prompt was not sent");
            s.transcript.changed();
            sink.dispatch(new Intent.SessionTurnEnded(s.name, 0, -1.0, -1L, 0L, true, "session input closed"));
        }
    }

    // ---- sub-agents, on their own thread

    private void openSubagent(final String name, final String claudeSessionId, final String toolUseId) {
        final Optional<SubagentFiles.Found> found =
                SubagentFiles.find(settings.projectsDir(), claudeSessionId, toolUseId);
        if (found.isEmpty()) {
            subagentSays(new Intent.Notify(Notice.Level.WARN, "Session " + name
                    + ": transcript not found for this sub-agent", false));
            return;
        }
        final SubagentFiles.Found f = found.get();
        final String description = f.description().isEmpty() ? toolUseId : f.description();
        // opened again, it is read again from its start, into the same transcript
        stopTail(toolUseId, null);
        final Transcript transcript = transcripts.of(TranscriptRegistry.subagentKey(name, toolUseId));
        transcript.clear();
        final Tail t = new Tail(name, toolUseId, title(description, toolUseId), description,
                f, new SubagentFiles.Conversation(f.transcript(), SubagentFiles.SCAN_BYTES),
                transcript, new StreamMapper(name, transcript, _ -> { }));
        t.size = SubagentFiles.size(f.transcript());
        final Session s = sessions.get(name);
        // a stopped session's sub-agents write no more
        final boolean follow = s != null && s.live && !s.mapper.agentEnded(toolUseId)
                && !SubagentFiles.finished(f.meta());
        if (!readSubagent(t, !follow)) {
            return;
        }
        final String state = follow ? FOLLOWING : s == null || !s.live ? STOPPED_SESSION : ENDED;
        subagentSays(new Intent.ShowView("", t.title, t.spec(state), Placement.LOWER));
        if (!follow) {
            return;
        }
        t.grewNanos = System.nanoTime();
        tails.put(toolUseId, t);
        while (tails.size() > TAILS) {
            stopTail(tails.firstEntry().getKey(), STOPPED_TOO_MANY);
        }
        t.future = subagents.scheduleWithFixedDelay(() -> {
            // an exception escaping a periodic task cancels every later run
            try {
                follow(toolUseId, t);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "sub-agent follow failed [session=" + t.session + ", toolUseId="
                        + toolUseId + ']', e);
                stopTail(toolUseId, null);
            }
        }, tailEveryMillis, tailEveryMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * The view title of the sub-agent {@code toolUseId}: {@code agent · <description>}, numbered when another sub-agent
     * took that title; the same sub-agent keeps its title. The reducer clips longer titles, and a refresh finds its
     * view by the title as kept, so the description is clipped first.
     */
    private String title(final String description, final String toolUseId) {
        final String base = "agent · " + Clip.keepStart(description, 60);
        String title = base;
        for (int n = 2; taken(title, toolUseId); n++) {
            title = base + " (" + n + ")";
        }
        titles.put(title, toolUseId);
        return title;
    }

    /** True when another sub-agent has {@code title}: given it lately, or followed under it now. */
    private boolean taken(final String title, final String toolUseId) {
        final String owner = titles.get(title);
        if (owner != null && !owner.equals(toolUseId)) {
            return true;
        }
        for (final Map.Entry<String, Tail> e : tails.entrySet()) {
            if (e.getValue().title.equals(title) && !e.getKey().equals(toolUseId)) {
                return true;
            }
        }
        return false;
    }

    /** Sends a sub-agent view's intent, unless the adapter closed: nothing is sent after {@link #close} returns. */
    private void subagentSays(final Intent intent) {
        if (!closed) {
            sink.dispatch(intent);
        }
    }

    private void follow(final String toolUseId, final Tail t) {
        if (tails.get(toolUseId) != t) {
            return;
        }
        final long nowNanos = System.nanoTime();
        final Session s = sessions.get(t.session);
        if (s == null) {
            stopTail(toolUseId, null); // forgotten: its stop is queued behind
            return;
        }
        if (s.mapper.agentEnded(toolUseId) || SubagentFiles.finished(t.found.meta())) {
            stopTail(toolUseId, ENDED); // read once more: its last lines may have landed since the last period
            return;
        }
        final long size = SubagentFiles.size(t.found.transcript());
        if (size != t.size) {
            t.size = size;
            t.grewNanos = nowNanos;
            readSubagent(t, false);
        } else if (nowNanos - t.grewNanos >= TimeUnit.MILLISECONDS.toNanos(tailIdleMillis)) {
            stopTail(toolUseId, STOPPED_IDLE);
        }
    }

    /**
     * Reads the lines the sub-agent's file gained into its transcript; at the {@code end}, a tool call still running
     * gets no result any more. False, after a notice, when the file cannot be read.
     */
    private boolean readSubagent(final Tail t, final boolean end) {
        final boolean cut = t.conversation.cut();
        try {
            t.conversation.read();
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read the sub-agent transcript [file=" + t.found.transcript()
                    + ']', e);
            subagentSays(new Intent.Notify(Notice.Level.WARN, "Session " + t.session
                    + ": cannot read the sub-agent's transcript", false));
            return false;
        }
        if (!cut && t.conversation.cut()) {
            t.mapper.note(Block.NoteKind.INFO, "The conversation is longer than "
                    + SubagentFiles.SCAN_BYTES / (1024 * 1024)
                    + " MB: only its last " + SubagentFiles.SCAN_BYTES / (1024 * 1024) + " MB are read");
        }
        if (end) {
            t.mapper.endRunningTools();
        }
        t.transcript.changed();
        return true;
    }

    /** Stops following {@code toolUseId}; with a {@code reason}, its view is rendered a last time ending with it. */
    private void stopTail(final String toolUseId, final String reason) {
        final Tail t = tails.remove(toolUseId);
        if (t == null) {
            return;
        }
        if (t.future != null) {
            t.future.cancel(false);
        }
        if (reason != null && readSubagent(t, reason.equals(ENDED) || reason.equals(STOPPED_SESSION))) {
            subagentSays(new Intent.RefreshView(t.title, t.spec(reason)));
        }
    }

    /** The session stopped: its sub-agents write no more; a forgotten session's views are left as they are. */
    private void stopTails(final String session, final String reason) {
        try {
            subagents.execute(() -> {
                final List<String> ids = new ArrayList<>();
                tails.forEach((id, t) -> {
                    if (t.session.equals(session)) {
                        ids.add(id);
                    }
                });
                ids.forEach(id -> stopTail(id, reason));
            });
        } catch (final RejectedExecutionException _) {
            LOG.log(System.Logger.Level.DEBUG, "adapter closed [session=" + session + ']');
        }
    }

    // ---- strand work

    /** Ends the process of the removed session {@code s}, if one runs, and lets go of what belongs to it. */
    private void endForgotten(final Session s) {
        final Run run = s.current;
        if (run == null) {
            return;
        }
        mcp.unregister(s.name, run.ticket);
        try {
            if (run.isAlive() && !run.stopping) {
                endInSteps(run);
            }
            run.process.awaitExit(TERMINATE_AFTER_MILLIS + KILL_AFTER_MILLIS + KILLED_WAIT_MILLIS);
        } finally {
            // no exit handler runs after forget
            started.remove(run);
            run.process.closeInput(); // ends its stdin writer
            release(run);
            deleteConfig(run);
        }
    }

    private void startProcess(final Session s, final SessionSpec spec) {
        if (closed) {
            // a start queued behind close's SIGTERM task: close has collected the runs already
            LOG.log(System.Logger.Level.DEBUG, "closing, start dropped [session=" + s.name + ']');
            return;
        }
        if (s.current != null && s.current.isAlive()) {
            s.startFailed = false;
            sink.dispatch(new Intent.SessionStarted(s.name, System.currentTimeMillis()));
            return;
        }
        Path workDir;
        try {
            workDir = Path.of(spec.workDir());
        } catch (final InvalidPathException e) {
            failStart(s, null, "working directory is not a path: " + e.getMessage());
            return;
        }
        if (!Files.isDirectory(workDir)) {
            failStart(s, null, "working directory does not exist: " + workDir);
            return;
        }
        final String newId = spec.startMode() == StartMode.NEW ? UUID.randomUUID().toString() : "";
        final String conversation = spec.startMode() == StartMode.RESUME ? spec.claudeSessionId() : newId;
        // before the look at whether the session was removed, below: a start on this conversation after the removal
        // finds it here and waits, or this one finds the removal
        s.conversation = conversation;
        final String ended;
        try {
            ended = processes.endLeft(s.name, spec.claudeSessionId());
        } catch (final IOException e) {
            failStart(s, null, "cannot start beside the session's former process: " + e.getMessage());
            return;
        }
        if (spec.startMode() == StartMode.RESUME && !former.await(conversation, s, () -> dropped(s))) {
            failStart(s, null, "cannot start beside the conversation's former process, which has not ended");
            return;
        }
        if (dropped(s)) {
            LOG.log(System.Logger.Level.DEBUG, "closed or removed while the former process ended, start dropped "
                    + "[session=" + s.name + ']');
            return;
        }
        final Run run = new Run();
        run.conversation = conversation;
        try {
            run.mcpConfig = writeConfig(s.name, run);
        } catch (final IOException e) {
            // the run directory, not the executable: COMANDO_CLAUDE would not help
            failStart(s, run, "cannot write the MCP configuration in " + settings.runDir() + ": " + e.getMessage());
            return;
        }
        try {
            final RootLaunch launch = settings.launch().forSession(spec.name(), spec.workDir()).madeBy(spec.createdBy())
                    .checkpointBy(checkpointByComando);
            final var argv = launch.argv(
                    ClaudeCommand.of(settings.executable(), spec, newId, run.mcpConfig, settings.uiInstructions()));
            s.workDir = workDir;
            s.mapper.resetStreams();
            run.process = ClaudeProcess.start(s.name, argv, workDir, launch, helpers,
                    line -> s.run(() -> onLine(s, line)),
                    code -> s.run(() -> onExit(s, run, code)), drain, reaches);
            s.current = run;
            started.put(run, s.name);
            // a fork's own id comes with its init: until then the session's name finds it
            run.kept = processes.started(s.name, conversation, run.process.handle());
            s.live = true;
            s.startFailed = false;
            if (spec.startMode() == StartMode.NEW) {
                // the Session tab shows one conversation: the new one starts empty, the old stays in its file
                s.transcript.clear();
                s.subjects.forget();
                s.mapper.forgetBlocks();
            }
            LOG.log(System.Logger.Level.INFO, "claude started [session=" + s.name + ", pid=" + run.process.pid()
                    + ", mode=" + spec.startMode()
                    + ", env=" + launch + ']');
            if (!ended.isEmpty()) {
                s.mapper.note(Block.NoteKind.INFO, ended);
            }
            s.mapper.note(Block.NoteKind.INFO, switch (spec.startMode()) {
                case NEW -> "New conversation " + newId;
                case RESUME -> "Resumed conversation " + spec.claudeSessionId();
                case FORK -> "Forked conversation " + spec.claudeSessionId();
            });
            s.transcript.changed();
            sink.dispatch(new Intent.SessionStarted(s.name, System.currentTimeMillis()));
            refreshBranch(s);
        } catch (final IOException e) {
            failStart(s, run, "cannot start " + settings.executable() + ": " + e.getMessage()
                    + "; install Claude Code, or set COMANDO_CLAUDE to its path");
        } catch (final RuntimeException e) {
            if (run.process != null) {
                // the process runs and needs both: its exit cleans up
                throw e;
            }
            // after the configuration and its ticket: the failed start deletes the one and revokes the other
            LOG.log(System.Logger.Level.ERROR, "claude start failed [session=" + s.name + ']', e);
            failStart(s, run, "cannot start " + settings.executable() + ": " + e);
        }
    }

    /** Whether a start of {@code s} is to start nothing: the adapter closes, or the session was removed. */
    private boolean dropped(final Session s) {
        return stopping() || sessions.get(s.name) != s;
    }

    private void failStart(final Session s, final Run run, final String message) {
        if (run != null) {
            deleteConfig(run);
            mcp.unregister(s.name, run.ticket);
        }
        s.startFailed = true;
        s.mapper.note(Block.NoteKind.ERROR, message);
        s.transcript.changed();
        sink.dispatch(new Intent.SessionExited(s.name, -1, message));
    }

    private void onLine(final Session s, final String line) {
        final String type = s.mapper.accept(line);
        s.transcript.changed();
        if ("result".equals(type)) {
            refreshBranch(s);
        }
    }

    /**
     * Runs on the strand after the process's last stdout line. Its configuration file and token go whether or not a
     * newer process has replaced it (the gateway leaves a newer token alone); a process already replaced then only adds
     * its note.
     */
    private void onExit(final Session s, final Run run, final int code) {
        started.remove(run);
        release(run);
        deleteConfig(run);
        mcp.unregister(s.name, run.ticket);
        run.process.closeInput(); // ends the stdin writer of a process that exited on its own
        final boolean clean = code == 0 || run.stopping;
        final String err = clean ? "" : run.process.stderrTail();
        LOG.log(System.Logger.Level.INFO, "claude exited [session=" + s.name + ", code=" + code + ']');
        s.mapper.note(clean ? Block.NoteKind.INFO : Block.NoteKind.ERROR,
                "Process exited [code=" + code + "]" + (err.isEmpty() ? "" : "\n" + err));
        s.transcript.changed();
        if (s.current != run) {
            return; // a newer process already runs for this session
        }
        if (s.mapper.endRunningTools() > 0) {
            s.transcript.changed();
        }
        s.current = null;
        s.live = false;
        stopTails(s.name, STOPPED_SESSION);
        sink.dispatch(new Intent.SessionExited(s.name, clean ? 0 : code, ChildStderr.lastLine(err)));
    }

    private void stopProcess(final Session s) {
        final Run run = s.current;
        if (run == null || !run.isAlive()) {
            sink.dispatch(new Intent.SessionExited(s.name, 0, ""));
            return;
        }
        endInSteps(run);
    }

    /**
     * Asks the run's process to end: an interrupt and the end of its input now, then from {@link #timer} SIGTERM and
     * SIGKILL to what is left. Returns at once.
     */
    private void endInSteps(final Run run) {
        run.stopping = true;
        run.askedNanos = System.nanoTime();
        final ClaudeProcess p = run.process;
        former.asked(run);
        // before the EOF: Claude Code exits on it, and its children are no longer its descendants once it has
        p.recordTree();
        recordWhileEnding(run, TERMINATE_AFTER_MILLIS + KILL_AFTER_MILLIS);
        p.send(interruptRequest());
        p.closeInput();
        // whether or not Claude Code exited within the grace: a child it started may outlive it, so what is left of
        // the recorded tree gets SIGTERM, then SIGKILL (own rule 12)
        timer.schedule(() -> {
            p.terminate();
            timer.schedule(() -> {
                p.kill();
                former.killed(run);
            }, KILL_AFTER_MILLIS, TimeUnit.MILLISECONDS);
        }, TERMINATE_AFTER_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Keeps the record of what {@code run}'s process and its children start while they end, up to {@code millis}, so
     * that the SIGTERM and the SIGKILL reach it too; the close's wait for the errands interrupts it.
     */
    private void recordWhileEnding(final Run run, final long millis) {
        final ClaudeProcess p = run.process;
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        helpers.start("claude-tree-" + p.pid(), () -> p.awaitTree(deadlineNanos));
    }

    private void refreshBranch(final Session s) {
        if (s.workDir == null) {
            return;
        }
        final String b = branchOf(s, s.workDir);
        if (!b.equals(s.branch)) {
            s.branch = b;
            sink.dispatch(new Intent.SessionBranch(s.name, b));
        }
        readSubject(s, s.workDir);
    }

    /** Reads the blocks added since the last pass and tells the window when what the session works on changed. */
    private void readSubject(final Session s, final Path workDir) {
        final SessionSubject read = s.subjects.pass(s.transcript, workDir);
        if (!read.equals(s.subject)) {
            s.subject = read;
            sink.dispatch(new Intent.SessionSubjectRead(s.name, read));
        }
    }

    private String interruptRequest() {
        final ObjectNode line = Json.object();
        line.put("type", "control_request");
        line.put("request_id", UUID.randomUUID().toString());
        line.putObject("request").put("subtype", "interrupt");
        return line.toString();
    }

    private Path writeConfig(final String name, final Run run) throws IOException {
        final McpGateway.Ticket ticket = mcp.register(name);
        run.ticket = ticket;
        if (ticket == null) {
            return null;
        }
        final ObjectNode root = Json.object();
        final ObjectNode server = root.putObject("mcpServers").putObject("comando");
        server.put("type", "http");
        server.put("url", ticket.url());
        server.putObject("headers").put("Authorization", "Bearer " + ticket.token());
        server.put("timeout", MCP_TIMEOUT.toMillis());
        // the run folder is owner-only (rule 15), also when it was deleted while comando runs
        if (!Files.isDirectory(settings.runDir())) {
            OwnerOnly.folder(settings.runDir());
        }
        final Path file = settings.runDir()
                .resolve(name.replaceAll("[^A-Za-z0-9._-]", "_") + '-' + UUID.randomUUID() + ".mcp.json");
        // the file holds the session's bearer token: owner-only from its creation, never readable in between
        OwnerOnly.file(file);
        // the run's before the write: a write that fails leaves a file the failed start deletes
        run.mcpConfig = file;
        Files.writeString(file, root.toString());
        return file;
    }

    private Path findTranscript(final String sessionId) {
        final Path dir = settings.projectsDir();
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (final var projects = Files.newDirectoryStream(dir)) {
            for (final Path project : projects) {
                final Path candidate = project.resolve(sessionId + ".jsonl");
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot list [dir=" + dir + ']', e);
        }
        return null;
    }

    /** Whether the calling strand's task is to stop: the adapter closes, or the close interrupted the strand. */
    private boolean stopping() {
        return closed || Thread.currentThread().isInterrupted();
    }

    /** A plan's usage read: a {@code usage} event per window (record 110); a read that failed says nothing. */
    private void usageMetrics(final PlanUsage usage) {
        if (!usage.problem().isEmpty()) {
            return;
        }
        final MetricsLog log = metrics;
        for (final PlanUsage.Window w : usage.windows()) {
            final ObjectNode e = log.event("usage");
            e.put("provider", usage.provider());
            e.put("window", w.name());
            e.put("pct", w.percent());
            e.put("resets", w.resets());
            log.write(e);
        }
    }

    /** One process of a session, with what belongs to it alone. Strand-confined, but where a field says otherwise. */
    private static final class Run {
        ClaudeProcess process;
        Path mcpConfig;
        McpGateway.Ticket ticket;
        /** The process's file in the run folder; null until it started. */
        SessionProcesses.Kept kept;
        boolean stopping;
        /** When a stop asked it to end, from {@link System#nanoTime}; set before the run is among the asked. */
        long askedNanos;
        /** The conversation it writes, empty until known. Written on its strand; read by the starts on the others'. */
        volatile String conversation = "";

        boolean isAlive() {
            return process != null && process.isAlive();
        }
    }

    /** Per-session state; every field is confined to the strand. */
    private final class Session {
        final String name;
        final Transcript transcript;
        final StreamMapper mapper;
        final ExecutorService strand;
        final SessionSubjects subjects = new SessionSubjects(settings.projectsDir());
        Run current;
        Path workDir;
        String branch = "";
        SessionSubject subject = SessionSubject.NONE;
        /** The last start failed and said so; a prompt sent after it adds no second error. Cleared by a start. */
        boolean startFailed;
        /** The prompts comando delivered to the session; read from its file at first use, null until then. */
        DeliveredPrompts delivered;
        /** A process of the session runs. Written on its strand; read by the sub-agent thread, which follows it. */
        volatile boolean live;
        /**
         * The conversation its last start is on, empty until known. Written on its strand; read by the starts on the
         * others'.
         */
        volatile String conversation = "";

        Session(final String name) {
            this.name = name;
            this.transcript = transcripts.of(name);
            this.mapper = new StreamMapper(name, transcript, sink);
            // the CLI's own settings, beside its projects folder: the base effort the stream does not report
            this.mapper.effortFrom(model ->
                    BaseEffort.base(settings.projectsDir().resolveSibling("settings.json"), model));
            // what each message ran at, from the transcript the CLI writes a little after the stream's event
            this.mapper.ranFrom(new RunSettings(settings.projectsDir())::of, retry -> {
                try {
                    timer.schedule(() -> run(retry), StreamMapper.RAN_RETRY_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final RejectedExecutionException _) {
                    // closing: what the message ran at no longer matters
                }
            });
            this.mapper.metrics(metrics, ClaudeAdapter.this::agentSpend);
            this.mapper.conversations(id -> {
                if (current != null && current.kept != null) {
                    conversation = id;
                    current.conversation = id;
                    current.kept.conversation(id);
                }
            });
            this.strand = Threads.strand("claude-strand-" + name);
        }

        void run(final Runnable task) {
            try {
                strand.execute(() -> {
                    try {
                        task.run();
                    } catch (final RuntimeException e) {
                        LOG.log(System.Logger.Level.ERROR, "session task failed [session=" + name + ']', e);
                    }
                });
            } catch (final RejectedExecutionException _) {
                LOG.log(System.Logger.Level.DEBUG, "session closed, task dropped [session=" + name + ']');
            }
        }
    }

    /**
     * A sub-agent's view, a session of its own (record 109): its file's lines, read as it grows, are mapped into its
     * transcript as a stored conversation's are; the mapper tells the window nothing, the sub-agent being no session.
     */
    private static final class Tail {
        final String session;
        final String toolUseId;
        final String title;
        final String description;
        final SubagentFiles.Found found;
        final SubagentFiles.Conversation conversation;
        final Transcript transcript;
        final StreamMapper mapper;
        long size;
        long grewNanos;
        ScheduledFuture<?> future;

        Tail(final String session, final String toolUseId, final String title, final String description,
                final SubagentFiles.Found found, final SubagentFiles.Conversation conversation,
                final Transcript transcript, final StreamMapper mapper) {
            this.session = session;
            this.toolUseId = toolUseId;
            this.title = title;
            this.description = description;
            this.found = found;
            this.conversation = conversation;
            this.transcript = transcript;
            this.mapper = mapper;
            conversation.onLine(mapper::acceptHistory);
        }

        ViewSpec.Agent spec(final String state) {
            return new ViewSpec.Agent(session, toolUseId, description, state);
        }
    }
}
