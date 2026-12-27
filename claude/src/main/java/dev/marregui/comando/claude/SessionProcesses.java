package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.AtomicFiles;

/**
 * The processes comando's sessions run in, one file each in the run folder while the process lives, so the next
 * comando finds those a crash left running (record 204): a session's process outlives a comando that dies without
 * closing it, works on where nobody reads it, and would write the same conversation as the process that resumes it.
 * <p>
 * A process is known by its pid and its start time together, since an ended process's pid may be another's, and is
 * left alone while the comando that started it still runs. What a crash left is read once, when an adapter is made.
 * The files are not forced to the disk: a power cut ends the processes too, and an unreadable file is dropped. Any
 * thread.
 */
public final class SessionProcesses {

    private static final System.Logger LOG = System.getLogger(SessionProcesses.class.getName());
    private static final int VERSION = 1;
    private static final String SUFFIX = ".process.json";
    /**
     * How far two readings of one process's start may differ: Linux derives it from the boot time, which a clock
     * adjustment moves; macOS keeps it. A choice: a pid is not used again within two seconds of its process's start.
     */
    private static final long START_SLACK_MILLIS = 2_000;
    /** The time a left process has to end on SIGTERM, then on SIGKILL: a session's stop gives the same, a choice. */
    private static final long TERMINATE_WAIT_MILLIS = 3_000;
    private static final long KILL_WAIT_MILLIS = 2_000;

    /** The run folder; null when the adapter has none, and then nothing is kept. */
    private final Path dir;
    /** What a crashed comando left running, each until it has ended. */
    private final List<Left> left = new CopyOnWriteArrayList<>();

    private SessionProcesses(final Path dir) {
        this.dir = dir;
    }

    /** The processes kept in {@code dir}, null for none; the files of processes that have ended are deleted. */
    public static SessionProcesses in(final Path dir) {
        final SessionProcesses processes = new SessionProcesses(dir);
        if (dir != null && Files.isDirectory(dir)) {
            processes.readLeft();
        }
        return processes;
    }

    /**
     * Keeps {@code process}, which runs {@code session}; {@code conversation} is empty while its id is not known. A
     * file that cannot be written is logged: the session runs, and a crash's survivor is then not found.
     */
    public Kept started(final String session, final String conversation, final ProcessHandle process) {
        final Optional<Instant> start = process.info().startInstant();
        if (dir == null || start.isEmpty()) {
            return Kept.NONE;
        }
        final ObjectNode root = Json.object();
        root.put("version", VERSION);
        root.put("session", session);
        root.put("conversation", conversation);
        root.put("pid", process.pid());
        root.put("startMillis", start.get().toEpochMilli());
        root.put("comandoPid", ProcessHandle.current().pid());
        final Path file = dir.resolve(process.pid() + "-" + start.get().toEpochMilli() + SUFFIX);
        try {
            OwnerOnly.folder(dir);
            AtomicFiles.writeStringUnforced(file, root.toString());
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot keep the session's process [session=" + session + ", file="
                    + file + ']', e);
            return Kept.NONE;
        }
        return new Kept(file, process, root);
    }

    /**
     * Ends every process a crashed comando left running for {@code session} or for {@code conversation}, with what it
     * started: SIGTERM, then SIGKILL. Returns what the session's transcript says of it, empty in the common case that
     * nothing was left. Blocks up to a few seconds.
     *
     * @throws IOException when one is still alive after that, holds this comando itself, or the wait was interrupted,
     *                     the interrupt status set: nothing may be started on its conversation
     */
    public String endLeft(final String session, final String conversation) throws IOException {
        final List<String> notes = new ArrayList<>();
        for (final Left l : left) {
            if (!l.of(session, conversation)) {
                continue;
            }
            if (l.process.isAlive()) {
                final List<Long> stuck = end(l);
                String note = "Ended the process a crashed comando left working on this session [pid="
                        + l.process.pid() + "]; its last steps may be missing above";
                if (!stuck.isEmpty()) {
                    note += "; what it started still runs [pids=" + stuck + ']';
                }
                notes.add(note);
                LOG.log(System.Logger.Level.INFO, "ended the process a crashed comando left [session=" + session
                        + ", pid=" + l.process.pid() + ", childrenAlive=" + stuck + ']');
            }
            delete(l.file);
            left.remove(l);
        }
        return String.join("\n", notes);
    }

    /** Ends {@code l}'s process and what it started; returns the pids of its descendants that would not end. */
    private static List<Long> end(final Left l) throws IOException {
        if (holdsThisComando(l.process)) {
            // a session that started comando itself: ending it would end this comando and its sessions
            throw new IOException("this comando runs inside the session's former process; start comando elsewhere, "
                    + "or end that process [pid=" + l.process.pid() + ']');
        }
        final List<ProcessHandle> tree = new ArrayList<>();
        addDescendants(l.process, tree);
        tree.forEach(ProcessHandle::destroy);
        l.process.destroy();
        try {
            if (awaitEnd(l.process, tree, TERMINATE_WAIT_MILLIS)) {
                return List.of();
            }
            addDescendants(l.process, tree);
            kill(l.process, tree);
            awaitEnd(l.process, tree, KILL_WAIT_MILLIS);
        } catch (final InterruptedException e) {
            kill(l.process, tree);
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while ending the session's former process [pid=" + l.process.pid()
                    + ']', e);
        }
        if (l.process.isAlive()) {
            throw new IOException("the session's former process, left by a comando that crashed, does not end [pid="
                    + l.process.pid() + ']');
        }
        return tree.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).toList();
    }

    private static boolean holdsThisComando(final ProcessHandle process) {
        Optional<ProcessHandle> h = Optional.of(ProcessHandle.current());
        while (h.isPresent() && !h.get().equals(process)) {
            h = h.get().parent();
        }
        return h.isPresent();
    }

    private static void kill(final ProcessHandle process, final List<ProcessHandle> tree) {
        tree.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    /** Adds what {@code process} started and {@code tree} does not hold yet. */
    private static void addDescendants(final ProcessHandle process, final List<ProcessHandle> tree) {
        Processes.descendants(process).stream().filter(h -> !tree.contains(h)).forEach(tree::add);
    }

    /** Waits for {@code process} and {@code tree} to end; false when one is alive after {@code millis}. */
    private static boolean awaitEnd(final ProcessHandle process, final List<ProcessHandle> tree, final long millis)
            throws InterruptedException {
        final List<CompletableFuture<ProcessHandle>> exits = new ArrayList<>();
        exits.add(process.onExit());
        tree.forEach(h -> exits.add(h.onExit()));
        try {
            CompletableFuture.allOf(exits.toArray(CompletableFuture[]::new)).get(millis, TimeUnit.MILLISECONDS);
            return true;
        } catch (final TimeoutException _) {
            return false;
        } catch (final ExecutionException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot wait for a process [pid=" + process.pid() + ']', e);
            return false;
        }
    }

    /** Whether {@code process} lives and started at {@code startMillis}; one that hides its start is not known. */
    private static boolean startedAt(final ProcessHandle process, final long startMillis) {
        return process.isAlive() && process.info().startInstant()
                .filter(s -> Math.abs(s.toEpochMilli() - startMillis) <= START_SLACK_MILLIS).isPresent();
    }

    private static void delete(final Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot delete [file=" + file + ']', e);
        }
    }

    private void readLeft() {
        try (final DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*" + SUFFIX)) {
            for (final Path file : files) {
                readLeft(file);
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot list the sessions' processes [dir=" + dir + ']', e);
        }
    }

    private void readLeft(final Path file) {
        final JsonNode root;
        try {
            root = Json.readTree(Mapped.text(file));
        } catch (final IOException | JsonException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot read a session's process, dropped [file=" + file + ']', e);
            delete(file);
            return;
        }
        if (root.path("version").asLong(1) > VERSION) {
            LOG.log(System.Logger.Level.WARNING, "a later comando wrote a session's process, left as it is [file="
                    + file + ", version=" + root.path("version").asLong(1) + ", reads=" + VERSION + ']');
            return;
        }
        final long pid = root.path("pid").asLong(0);
        final Optional<ProcessHandle> process = pid <= 0 ? Optional.empty() : ProcessHandle.of(pid)
                .filter(h -> startedAt(h, root.path("startMillis").asLong(0)));
        if (process.isEmpty()) {
            delete(file);
            return;
        }
        final long comando = root.path("comandoPid").asLong(0);
        if (comando != ProcessHandle.current().pid()
                && process.get().parent().filter(p -> p.pid() == comando).isPresent()) {
            // the comando that started it runs, on a data root whose lock file could not be held: not ours to end
            return;
        }
        left.add(new Left(file, root.path("session").asString(""), root.path("conversation").asString(""),
                process.get()));
        LOG.log(System.Logger.Level.INFO, "a crashed comando left a session's process running [session="
                + root.path("session").asString("") + ", pid=" + pid + ']');
    }

    /** One running process's file. Any thread: its lock keeps a write from bringing back a file let go. */
    public static final class Kept {

        private static final Kept NONE = new Kept(null, null, null);

        private final Path file;
        private final ProcessHandle process;
        /** What the file holds. Guarded by this. */
        private final ObjectNode root;

        private Kept(final Path file, final ProcessHandle process, final ObjectNode root) {
            this.file = file;
            this.process = process;
            this.root = root;
        }

        /** The process now works on conversation {@code id}: written when it changed, while the process lives. */
        public synchronized void conversation(final String id) {
            if (file == null || id.isEmpty() || !process.isAlive()) {
                return;
            }
            final String before = root.path("conversation").asString("");
            if (id.equals(before)) {
                return;
            }
            root.put("conversation", id);
            try {
                AtomicFiles.writeStringUnforced(file, root.toString());
            } catch (final IOException e) {
                root.put("conversation", before); // the next init writes it again
                LOG.log(System.Logger.Level.WARNING, "cannot keep the session's conversation [file=" + file + ']', e);
            }
        }

        /** Deletes the file once the process has ended; one still alive keeps it, for the next comando to find. */
        public synchronized void release() {
            if (file != null && !process.isAlive()) {
                delete(file);
            }
        }
    }

    private record Left(Path file, String session, String conversation, ProcessHandle process) {

        boolean of(final String name, final String id) {
            return session.equals(name) || !id.isEmpty() && conversation.equals(id);
        }
    }
}
