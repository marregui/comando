package dev.marregui.comando.app.cdb;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.jetbrains.annotations.Nullable;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// What the tests of [MachineCdb] share. Every server runs in a `@TempDir` machine folder on free loopback ports, never
/// the defaults, and is stopped in a `finally` through its owner's stop; one a start left without a `server.json` is
/// ended by the pid `start.sh` printed to the instance that launched it, while that process still names the test's
/// machine folder.
abstract class MachineCdbFixture {

    /// The machine server's default ports, which no test binds: a developer's machine server may hold them.
    static final List<Integer> DEFAULT_PORTS = List.of(8812, 9000, 9003, 9009);
    /// A start copies the jar and waits up to 60 s for the server; a stop waits up to 75 s.
    static final Duration START_WITHIN = Duration.ofSeconds(90);
    static final Duration STOP_WITHIN = Duration.ofSeconds(90);
    /// The watchdog asks for suspended tables every second here, not every minute, so a test sees several asks.
    static final Duration WAL_EVERY = Duration.ofSeconds(1);
    /// Where [#freePorts] looks: below the ports macOS and Linux give a socket that asks for any, above the defaults.
    private static final int FIRST_PORT = 20_000;
    private static final int END_PORT = 30_000;
    /// The sockets [#freePorts] keeps bound until this JVM ends, each the claim on the four ports after its own.
    private static final List<ServerSocket> CLAIMS = new ArrayList<>();

    /// Calls `db.isRunning()` every 100 ms, as the window does every second, so its live checks and watchdog run, until
    /// `until` holds; fails after `within`.
    static void checkUntil(
            final MachineCdb db,
            final String what,
            final Duration within,
            final Callable<Boolean> until
    ) {
        Awaitility.await(what).atMost(within).pollInterval(Duration.ofMillis(100)).until(() -> {
            db.isRunning();
            return until.call();
        });
    }

    /// A fake cdb on a free loopback port: `/exec` answers the token query with `tok`, `wal_tables()` with `walRows`
    /// and anything else with no rows, each with 200 while `answering` and 503 otherwise; `walAsked` counts the
    /// `wal_tables()` asks. No bearer is asked for.
    static HttpServer fakeCdb(
            final AtomicBoolean answering,
            final String walRows,
            final AtomicInteger walAsked
    ) throws IOException {
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/exec", exchange -> {
            final String query = String.valueOf(exchange.getRequestURI().getQuery());
            if (query.contains("wal_tables")) {
                walAsked.incrementAndGet();
            }
            final String rows = query.contains("cdb_server") ? "[[\"tok\"]]"
                    : query.contains("wal_tables") ? walRows : "[]";
            final byte[] body = ("{\"dataset\":" + rows + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answering.get() ? 200 : 503, body.length);
            try (final OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }

    /// A `server.json` of this schema in `machine` naming `pid` as the server of the data root `owner`, on `port` for
    /// every listener, with the fake's token `tok`.
    static void fakeRegistry(final Path machine, final long pid, final Path owner, final int port)
            throws IOException {
        Files.writeString(machine.resolve("server.json"), registryJson(pid, owner, port));
    }

    /// The text of a [#fakeRegistry].
    static String registryJson(final long pid, final Path owner, final int port) {
        return """
                {"version": 3, "pid": %d, "owner": "%s", "name": "comando", "started": "2026-12-11T00:00:00Z",
                 "ports": {"http": %d, "httpMin": %d, "pg": %d, "ilp": %d}, "token": "tok", "jar": "cdb.jar"}
                """.formatted(pid, owner.toAbsolutePath().normalize(), port, port, port, port);
    }

    /// The notices `sink` got at the warning level.
    static List<Intent.Notify> warnings(final RecordingSink sink) {
        return sink.of(Intent.Notify.class).stream().filter(n -> n.level() == Notice.Level.WARN).toList();
    }

    /// `request` with the owner secret in `machine` as its bearer; the server made the file at its start.
    static HttpRequest.Builder bearer(final Path machine, final HttpRequest.Builder request) {
        return request.header("Authorization", "Bearer " + CdbHttp.secretIn(machine).orElseThrow());
    }

    /// Four ports free on loopback now, none of the defaults; released before the server binds them. No other call gets
    /// them while this JVM runs, in any JVM of the machine, as `MachineCdbTest` and `MachineCdbWatchdogTest` may run at
    /// once.
    static synchronized MachineCdb.Ports freePorts() throws IOException {
        for (int claim = FIRST_PORT; claim < END_PORT; claim += 5) {
            final ServerSocket held = bound(claim);
            if (held == null) {
                continue;
            }
            CLAIMS.add(held);
            if (isFree(claim + 1) && isFree(claim + 2) && isFree(claim + 3) && isFree(claim + 4)) {
                return new MachineCdb.Ports(claim + 1, claim + 2, claim + 3, claim + 4);
            }
        }
        throw new IOException("no four free ports from " + FIRST_PORT + " to " + END_PORT);
    }

    static InetAddress loopback() throws IOException {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    /// Ends the server each of `dbs` launched while it still runs and names this test's `machine` folder: a start
    /// that timed out, failed its statements or was cut off leaves its process without a `server.json`, which
    /// [#stopThroughOwner] then finds nothing in. The pid is the one `start.sh` printed to that instance, never a
    /// process found by name; a pid the system gave to another process since names another folder and is left.
    static void endLaunched(final Path machine, final MachineCdb... dbs) throws Exception {
        final String root = machine.toAbsolutePath().normalize().resolve("cdb").toString();
        for (final MachineCdb db : dbs) {
            final long pid = db.launchedPid();
            final Optional<ProcessHandle> ours = pid <= 0 ? Optional.empty() : ProcessHandle.of(pid)
                    .filter(ProcessHandle::isAlive)
                    .filter(h -> h.info().arguments().map(args -> List.of(args).contains(root)).orElse(false));
            if (ours.isPresent()) {
                final ProcessHandle h = ours.get();
                h.destroy();
                try {
                    h.onExit().get(STOP_WITHIN.toSeconds(), TimeUnit.SECONDS);
                } catch (final TimeoutException _) {
                    h.destroyForcibly();
                    h.onExit().get(STOP_WITHIN.toSeconds(), TimeUnit.SECONDS);
                }
            }
        }
    }

    /// `sql`'s answer from the server's `/exec`, sent with the owner secret in `machine`, which must be 200.
    static JsonNode query(
            final Path machine,
            final MachineCdb.Ports ports,
            final String sql
    ) throws IOException, InterruptedException {
        try (final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            final URI uri = URI.create("http://127.0.0.1:" + ports.http() + "/exec?query="
                    + URLEncoder.encode(sql, StandardCharsets.UTF_8).replace("+", "%20"));
            final HttpResponse<String> r = http.send(bearer(machine, HttpRequest.newBuilder(uri))
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            return Json.readTree(r.body());
        }
    }

    static JsonNode registry(final Path machine) throws IOException {
        return Json.readTree(Files.readString(machine.resolve("server.json")));
    }

    /// A stand-in server process: a `bash` in `machine` that waits on a `sleep` and, at SIGTERM, ends it, runs
    /// `onTerm` and exits 0.
    static Process stand(final Path machine, final String onTerm) throws IOException {
        final Path script = machine.resolve("stand.sh");
        Files.writeString(script, "sleep 600 & s=$!\ntrap 'kill $s; " + onTerm + " exit 0' TERM\nwait\n");
        return new ProcessBuilder("/bin/bash", script.toString()).directory(machine.toFile()).start();
    }

    /// Stops the server `server.json` names through a fresh instance on its owner's data root, as the owner would, and
    /// waits for the notice; nothing when there is no `server.json`.
    static void stopThroughOwner(final Path machine, final MachineCdb.Ports ports) throws IOException {
        if (!Files.exists(machine.resolve("server.json"))) {
            return;
        }
        final RecordingSink sink = new RecordingSink();
        final Path ownerRoot = Path.of(registry(machine).path("owner").asString());
        try (final MachineCdb owner = new MachineCdb(machine, ownerRoot, "", sink, ports)) {
            if (owner.want(false).startsWith("stopping")) {
                sink.await(Intent.Notify.class,
                        n -> n.text().equals("cdb is down") || n.text().contains("not stopped")
                                || n.text().equals("cdb is not running") || n.text().startsWith("Cannot stop cdb"),
                        STOP_WITHIN);
            }
        }
    }

    private static boolean isFree(final int port) throws IOException {
        try (final ServerSocket s = bound(port)) {
            return s != null;
        }
    }

    /// A socket bound to `port` on loopback, or null when another holds it.
    private static @Nullable ServerSocket bound(final int port) throws IOException {
        try {
            return new ServerSocket(port, 1, loopback());
        } catch (final BindException _) {
            return null;
        }
    }
}
