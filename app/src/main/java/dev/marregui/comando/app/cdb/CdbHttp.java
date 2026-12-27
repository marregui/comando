package dev.marregui.comando.app.cdb;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import dev.marregui.comando.claude.CdbExec;
import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;

/**
 * The machine's cdb over HTTP: its statements through {@code /exec}, each carrying the owner {@code secret} of the
 * machine folder as its bearer (record 182), never logged, and the live check, which asks the registry's token.
 * Its HTTP client, which keeps a platform thread, is made at the first statement and ended by {@link #close}. Any
 * thread.
 */
final class CdbHttp implements AutoCloseable {

    /** The token's answer counts only within this (record 146, liveness). */
    static final Duration LIVE_WITHIN = Duration.ofSeconds(2);
    /** How long {@link #close} waits for the client's thread to end: as long as the metrics sink waits for its own. */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(2);
    private static final System.Logger LOG = System.getLogger(CdbHttp.class.getName());
    /** A connect to the HTTP port that succeeds within this means another process holds it (record 146). */
    private static final Duration PORT_PROBE = Duration.ofMillis(500);
    /** The owner secret's length in characters: 32 random bytes in lowercase hex (record 182). */
    private static final int SECRET_LENGTH = 64;
    private static final String TOKEN_QUERY = "SELECT token FROM cdb_server ORDER BY ts DESC LIMIT 1";
    private static final String WAL_QUERY = "SELECT name, suspended FROM wal_tables()";

    private final Path folder;
    /** Null until the first statement and once closed; guarded by this. */
    private HttpClient client;
    /** Guarded by this. */
    private boolean closed;

    CdbHttp(final Path folder) {
        this.folder = folder;
    }

    /**
     * Ends the HTTP client, a statement still under way with it, and waits at most {@link #CLOSE_WAIT} for its thread;
     * every later statement counts as unanswered. Idempotent.
     */
    @Override
    public void close() {
        final HttpClient ended;
        synchronized (this) {
            closed = true;
            ended = client;
            client = null;
        }
        if (ended == null) {
            return;
        }
        ended.shutdownNow();
        try {
            if (!ended.awaitTermination(CLOSE_WAIT)) {
                LOG.log(System.Logger.Level.WARNING, "the machine's cdb HTTP client still running at close [wait="
                        + CLOSE_WAIT + ']');
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** A process answers a TCP connect on {@code port} on loopback within {@link #PORT_PROBE}. */
    static boolean answers(final int port) {
        try (final Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), (int) PORT_PROBE.toMillis());
            return true;
        } catch (final IOException _) {
            return false;
        }
    }

    /**
     * {@code sql} through {@code /exec} on {@code port}, with the owner secret as its bearer when there is one: its
     * JSON answer when the status is 200, else null, and null when the whole answer does not come within
     * {@code within}, when {@code port} is none, once closed, and when the thread is interrupted, which it stays.
     */
    JsonNode exec(
            final int port,
            final String sql,
            final Duration within
    ) {
        if (port <= 0 || port > 65_535) {
            // the registry's, which another program may have written: no server is there, and no URI takes it
            return null;
        }
        try {
            return CdbExec.ask(client(), URI.create("http://127.0.0.1:" + port), sql, within, secret());
        } catch (final IOException | JsonException _) {
            return null;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * {@code e}'s process when it lives and answers {@code e}'s token within {@link #LIVE_WITHIN} (record 146); the
     * handle is taken before the token is asked, so it is the process that answered.
     */
    Optional<ProcessHandle> live(final MachineCdb.Entry e) {
        if (e.pid() <= 0) {
            // a signal to pid 0 or below reaches a process group, never a server
            return Optional.empty();
        }
        final Optional<ProcessHandle> h = ProcessHandle.of(e.pid()).filter(ProcessHandle::isAlive);
        if (h.isEmpty()) {
            return h;
        }
        final JsonNode answer = exec(e.ports().http(), TOKEN_QUERY, LIVE_WITHIN);
        final JsonNode token = answer == null ? null : answer.path("dataset").path(0).path(0);
        return token != null && token.isString() && e.token().equals(token.asString()) ? h : Optional.empty();
    }

    /** The owner secret in the machine folder, read now; empty when the server has made none yet. */
    Optional<String> secret() {
        return secretIn(folder);
    }

    /**
     * The owner secret in {@code folder}'s {@code secret}: one line of {@value #SECRET_LENGTH} lowercase hex
     * characters. Empty when the file is missing, unreadable or holds anything else: the server, which refuses to start
     * on such a file, then answers 401 and the request counts as unanswered. Never logged.
     */
    static Optional<String> secretIn(final Path folder) {
        final Path file = folder.resolve("secret");
        try {
            // the secret and its line end; one byte more says a larger file, which is not one
            final byte[] head = Mapped.head(file, SECRET_LENGTH + 2L);
            if (head.length > SECRET_LENGTH + 1) {
                return Optional.empty();
            }
            final String text = new String(head, StandardCharsets.US_ASCII);
            final String secret = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
            return secret.length() == SECRET_LENGTH
                    && secret.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')
                    ? Optional.of(secret) : Optional.empty();
        } catch (final IOException _) {
            return Optional.empty();
        }
    }

    /** The first table {@code e}'s server lists as suspended in {@code wal_tables()}, else empty; null unanswered. */
    String suspended(final MachineCdb.Entry e) {
        final JsonNode answer = exec(e.ports().http(), WAL_QUERY, LIVE_WITHIN);
        if (answer == null) {
            return null;
        }
        final JsonNode rows = answer.path("dataset");
        for (int i = 0; i < rows.size(); i++) {
            if (rows.path(i).path(1).asBoolean(false)) {
                return rows.path(i).path(0).asString("?");
            }
        }
        return "";
    }

    private synchronized HttpClient client() throws IOException {
        if (closed) {
            throw new IOException("comando is closing");
        }
        if (client == null) {
            client = HttpClient.newHttpClient();
        }
        return client;
    }
}
