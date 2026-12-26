package dev.marregui.comando.app.cdb;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.action.Action;
import dev.marregui.comando.core.action.Actions;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [MachineCdb]: the machine's one database server, cdb, a process of its own that outlives the comando that
/// started it.
/// - `start.sh` runs cdb's server from the copied jar on the machine folder's `cdb/`, its HTTP and PG wire listeners
///   on `127.0.0.1` with the machine's heap and GC options. It refuses a path it cannot quote and rotates
///   `stdout.log` past 10 MiB. The machine folder is its auth folder, and every request carries the owner secret.
/// - a port another process holds, and a `server.json` of a later version, start nothing
/// - a start makes `start.sh`, `lib/` and `server.json` v1 with its owner and a token the server answers; another
///   instance uses it, starts no second one, and may not stop it; the owner's close leaves it up, its stop ends it
/// - two concurrent starts start one server
/// - the watchdog, on where a test asks for it, starts a killed server again and a hung one of its own, leaves one
///   stopped on purpose down, also against a check its stopping server still answers and against `ensureUp`, until a
///   start is asked for; it warns once across failing restarts and tells the recovery, restarts a server with a
///   suspended table once, and warns once when that table is still suspended after it
/// - a comando that finds its own server on another cdb jar moves it to its own, its data kept, also after a first try
///   the server did not answer; it goes back to the former jar when its own does not start; another owner's server
///   stays on its version
/// - a start cut off by comando's close leaves no server a later start cannot use
///
/// Every server runs in a `@TempDir` machine folder on free loopback ports, never the defaults, and is stopped in
/// a `finally` through its owner's stop; one a start left without a `server.json` is ended by the pid `start.sh`
/// printed to the instance that launched it, while that process still names the test's machine folder.
class MachineCdbTest {

    /// The name of a copy of cdb's jar that is not this build's.
    private static final String FORMER_JAR = "cdb-000000000001.jar";
    /// The machine server's default ports, which no test binds: a developer's machine server may hold them.
    private static final List<Integer> DEFAULT_PORTS = List.of(8812, 9000, 9003, 9009);
    /// A start copies the jar and waits up to 60 s for the server; a stop waits up to 75 s.
    private static final Duration START_WITHIN = Duration.ofSeconds(90);
    private static final Duration STOP_WITHIN = Duration.ofSeconds(90);
    /// The watchdog asks for suspended tables every second here, not every minute, so a test sees several asks.
    private static final Duration WAL_EVERY = Duration.ofSeconds(1);

    /// `start.sh` runs `CdbServe` from the copied jar on the machine folder's `cdb/`, on the HTTP and PG wire ports
    /// asked for, bound to `127.0.0.1`, with the machine folder as its auth folder, prints the pid, and names the Java
    /// given; a folder holding `$` is refused.
    @Test
    void theServerIsCdbOnTheLoopbackInterface(@TempDir final Path dir) throws IOException {
        final MachineCdb.Ports ports = new MachineCdb.Ports(19000, 19003, 18812, 19009);
        final String script = MachineCdb.script(dir, ports, Path.of("/opt/jdk"), "cdb-0123456789ab.jar");

        assertThat(script).contains("nohup \"/opt/jdk/bin/java\" ",
                "-cp \"" + dir + "/lib/cdb-0123456789ab.jar\" " + MachineCdb.CDB_SERVE + " \"" + dir
                        + "/cdb\" 19000 --pg-port 18812",
                "--bind 127.0.0.1 --auth-dir \"" + dir + "\" >> \"" + dir + "/stdout.log\"");
        assertThat(script.lines()).contains("echo $!");
        assertThat(script).doesNotContain("19003", "19009", "QDB_");
        assertThatThrownBy(() -> MachineCdb.script(dir.resolve("a$b"), ports, Path.of("/opt/jdk"), "cdb.jar"))
                .isInstanceOf(IOException.class);
    }

    /// The server runs with G1, two parallel and one concurrent GC thread, a periodic GC every 10 s,
    /// compact headers, a heap of 16 MiB growing to 1 GiB, and the JVM's default thread stack size.
    @Test
    void theServerRunsWithTheMachineHeapAndGc(@TempDir final Path dir) throws IOException {
        final String script = MachineCdb.script(dir, MachineCdb.Ports.DEFAULT, Path.of("/opt/jdk"), "cdb.jar");

        assertThat(script).contains("-XX:+UseG1GC", "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1",
                "-XX:G1PeriodicGCInterval=10000", "-XX:+UseCompactObjectHeaders");
        final List<String> memoryFlags = Pattern
                .compile("\\s-(?:Xms|Xmx|Xss|XX:(?:InitialHeapSize|MaxHeapSize|ThreadStackSize)=)\\S+")
                .matcher(script).results().map(match -> match.group().strip()).toList();
        assertThat(memoryFlags).containsExactlyInAnyOrder("-Xms16m", "-Xmx1g");
    }

    /// The server may call native code: the Hadoop libraries cdb uses for Parquet load it, and the JVM warns, or later
    /// refuses, without the grant.
    @Test
    void theServerMayCallNativeCode(@TempDir final Path dir) throws IOException {
        final String script = MachineCdb.script(dir, MachineCdb.Ports.DEFAULT, Path.of("/opt/jdk"), "cdb.jar");

        // a JVM option grants nothing once it follows the main class: it must come before it
        final int grant = script.indexOf(" --enable-native-access=ALL-UNNAMED ");
        assertThat(grant).isNotNegative().isLessThan(script.indexOf(MachineCdb.CDB_SERVE));
    }

    /// The copied jar's name follows its bytes: the same jar gives the same name, another gives another.
    @Test
    void theJarsNameFollowsItsBytes(@TempDir final Path dir) throws IOException {
        final Path one = Files.writeString(dir.resolve("one.jar"), "one");
        final Path two = Files.writeString(dir.resolve("two.jar"), "two");

        assertThat(MachineCdb.jarName(one)).matches("cdb-[0-9a-f]{12}\\.jar")
                .isEqualTo(MachineCdb.jarName(one)).isNotEqualTo(MachineCdb.jarName(two));
        assertThat(MachineCdb.cdbJar()).isRegularFile();
    }

    /// `start.sh` moves a `stdout.log` over 10 MiB to `stdout.log.1`, over the one there, and starts an owner-only
    /// `stdout.log`; one of exactly 10 MiB stays. The Java it runs is a stub that exits at once.
    @Test
    void stdoutLogIsSetAsidePastTenMebibytes(@TempDir final Path dir) throws Exception {
        final Path jdk = Files.createDirectories(dir.resolve("jdk").resolve("bin")).getParent();
        final Path java = Files.writeString(jdk.resolve("bin").resolve("java"), "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwx------"));
        final Path script = Files.writeString(dir.resolve("start.sh"),
                MachineCdb.script(dir, MachineCdb.Ports.DEFAULT, jdk, "cdb.jar"));
        final Path log = dir.resolve("stdout.log");
        final Path aside = dir.resolve("stdout.log.1");
        final int tenMebibytes = 10 * 1024 * 1024;

        Files.write(log, new byte[tenMebibytes]);
        runScript(script);
        assertThat(aside).as("10 MiB is not past the limit").doesNotExist();
        assertThat(Files.size(log)).isGreaterThanOrEqualTo(tenMebibytes);

        Files.writeString(aside, "the older copy");
        Files.write(log, new byte[tenMebibytes + 1]);
        runScript(script);
        assertThat(Files.size(aside)).isEqualTo(tenMebibytes + 1);
        assertThat(Files.size(log)).isLessThan(1024);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(log))).isEqualTo("rw-------");
    }

    /// A start whose HTTP port a plain `ServerSocket` holds is refused with the contract's text, and nothing is
    /// started: no `start.sh`, no `server.json`.
    @Test
    void aPortAnotherProcessHoldsIsRefused(@TempDir final Path dir) throws IOException {
        // a backlog for both connects below: the socket never accepts, and a full backlog drops a connect unanswered
        try (final ServerSocket held = new ServerSocket(0, 50, loopback())) {
            final MachineCdb.Ports free = freePorts();
            final MachineCdb.Ports ports = new MachineCdb.Ports(held.getLocalPort(), free.httpMin(), free.pg(),
                    free.ilp());
            final RecordingSink sink = new RecordingSink();
            try (final MachineCdb db = new MachineCdb(dir.resolve("machine"), dir.resolve("data"), "", sink,
                    ports)) {
                assertThat(db.ensureUp()).isEmpty();
                assertThat(db.want(true)).startsWith("starting cdb");
                final Intent.Notify refused = sink.await(Intent.Notify.class, n -> n.text().startsWith("Cannot start"),
                        START_WITHIN);

                assertThat(refused.level()).isEqualTo(Notice.Level.WARN);
                assertThat(refused.text()).isEqualTo("Cannot start cdb: port " + held.getLocalPort()
                        + " is held by a process that is not this machine's comando cdb");
                assertThat(dir.resolve("machine").resolve("server.json")).doesNotExist();
                assertThat(dir.resolve("machine").resolve("bin").resolve("start.sh")).doesNotExist();
            }
        }
    }

    /// A `server.json` of version 4 whose server is not live is used if live, else left: no start, the file unchanged,
    /// and a stop is refused.
    @Test
    void aRegistryOfALaterVersionIsNeverStartedOrRewritten(@TempDir final Path dir) throws IOException {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final MachineCdb.Ports ports = freePorts();
        final String later = """
                {"version": 4, "pid": %d, "owner": "kit:/elsewhere", "name": "kit", "started": "2026-11-09T16:30:00Z",
                 "ports": {"http": %d, "httpMin": %d, "pg": %d, "ilp": %d}, "token": "00", "jar": "11.0.0",
                 "more": true}
                """.formatted(ProcessHandle.current().pid(), ports.http(), ports.httpMin(), ports.pg(), ports.ilp());
        Files.writeString(machine.resolve("server.json"), later);
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", new RecordingSink(),
                ports)) {
            assertThat(db.ensureUp()).isEmpty();
            assertThat(db.want(false))
                    .isEqualTo("refused: its server.json is of version 4, which this comando uses and does not manage");
            assertThat(machine.resolve("server.json")).hasContent(later);
            assertThat(machine.resolve("bin").resolve("start.sh")).doesNotExist();
        }
    }

    /// An empty `server.json`, as a write cut before its first byte leaves it, names no server: a stop finds none
    /// running.
    @Test
    void anEmptyRegistryNamesNoServer(@TempDir final Path dir) throws IOException {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        Files.writeString(machine.resolve("server.json"), "");
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", new RecordingSink(),
                freePorts())) {
            assertThat(db.want(false)).isEqualTo("cdb is not running");
        }
    }

    /// The owner secret is read from the machine folder's `secret`: 64 lowercase hex characters with or without the
    /// line end; a missing file, a short, long, upper-case or two-line one gives none.
    @Test
    void theSecretIsSixtyFourLowercaseHexCharacters(@TempDir final Path dir) throws IOException {
        final String secret = "0123456789abcdef".repeat(4);
        final Path file = dir.resolve("secret");

        assertThat(MachineCdb.secretIn(dir)).isEmpty();
        Files.writeString(file, secret + "\n");
        assertThat(MachineCdb.secretIn(dir)).contains(secret);
        Files.writeString(file, secret);
        assertThat(MachineCdb.secretIn(dir)).contains(secret);
        for (final String bad : List.of(secret.substring(1) + "\n", secret + "0\n", secret.toUpperCase(Locale.ROOT),
                secret + "\n\n", "")) {
            Files.writeString(file, bad);
            assertThat(MachineCdb.secretIn(dir)).as(bad).isEmpty();
        }
    }

    /// A connection to the machine's PG port on `localhost` or `127.0.0.1` with no password, or QuestDB's `quest`,
    /// gets the owner secret as its password; another host, another port or a password of its own is left as it is,
    /// and so is every connection while the folder holds no secret.
    @Test
    void aBlankPasswordToTheMachinePortGetsTheSecret(@TempDir final Path dir) throws IOException {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final MachineCdb.Ports ports = new MachineCdb.Ports(19000, 19003, 18812, 19009);
        final String secret = "0123456789abcdef".repeat(4);
        final ConnectionSpec local = new ConnectionSpec("m", "localhost", 18812, "qdb", "admin", "", false);
        final ConnectionSpec loopback = new ConnectionSpec("m", "127.0.0.1", 18812, "qdb", "admin", "", false);
        final List<ConnectionSpec> untouched = List.of(
                new ConnectionSpec("m", "db.example", 18812, "qdb", "admin", "", false),
                new ConnectionSpec("m", "localhost", 8812, "qdb", "admin", "", false),
                new ConnectionSpec("m", "localhost", 18812, "qdb", "admin", "own", false));
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", new RecordingSink(), ports)) {
            assertThat(db.withSecret(local)).isEqualTo(local);
            Files.writeString(machine.resolve("secret"), secret + "\n");
            assertThat(db.withSecret(local).password()).isEqualTo(secret);
            assertThat(db.withSecret(loopback).password()).isEqualTo(secret);
            final ConnectionSpec template = new ConnectionSpec("m", "localhost", 18812, "qdb", "admin", "quest", false);
            assertThat(db.withSecret(template).password()).as("QuestDB's default password").isEqualTo(secret);
            for (final ConnectionSpec spec : untouched) {
                assertThat(db.withSecret(spec)).as(spec.host() + ":" + spec.port()).isEqualTo(spec);
            }
        }
    }

    /// With comando's own jar gone, the start falls back to the newest `cdb-*.jar` in `lib/` by modification time and
    /// writes `start.sh` to run it (the newest copy sorts neither first nor last by name, so a choice by name fails);
    /// with no copy there, the error that made it fall back is thrown unchanged.
    @Test
    void aGoneJarStartsFromTheNewestCopyElseRethrows(@TempDir final Path dir) throws IOException {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final Path lib = Files.createDirectories(machine.resolve("lib"));
        final MachineCdb.Ports ports = new MachineCdb.Ports(19000, 19003, 18812, 19009);
        final IOException why = new IOException("cannot locate cdb's jar");
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", new RecordingSink(), ports)) {
            assertThatThrownBy(() -> db.fromCopy(lib, why)).isSameAs(why);
            final Path first = Files.writeString(lib.resolve("cdb-000000000001.jar"), "a");
            final Path middle = Files.writeString(lib.resolve("cdb-000000000002.jar"), "b");
            final Path last = Files.writeString(lib.resolve("cdb-000000000003.jar"), "c");
            Files.setLastModifiedTime(first, FileTime.fromMillis(2_000_000L));
            Files.setLastModifiedTime(middle, FileTime.fromMillis(3_000_000L));
            Files.setLastModifiedTime(last, FileTime.fromMillis(1_000_000L));
            final MachineCdb.Prepared prepared = db.fromCopy(lib, why);
            assertThat(prepared.jar()).isEqualTo("cdb-000000000002.jar");
            assertThat(prepared.script()).isEqualTo(machine.resolve("bin").resolve("start.sh")).isExecutable();
            assertThat(Files.readString(prepared.script())).contains("cdb-000000000002.jar")
                    .doesNotContain("cdb-000000000001.jar").doesNotContain("cdb-000000000003.jar");
        }
    }

    /// The live check sends the machine folder's owner secret as `Authorization: Bearer`: a fake server that answers
    /// the registry's token only to that bearer, under this JVM's pid, is live while `secret` is there, and not once
    /// it is gone, when the check sends no header.
    @Test
    void theLiveCheckSendsTheSecret(@TempDir final Path dir) throws IOException {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final String secret = "fedcba9876543210".repeat(4);
        Files.writeString(machine.resolve("secret"), secret + "\n");
        final List<String> seen = Collections.synchronizedList(new ArrayList<>());
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/exec", exchange -> {
            final String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            seen.add(String.valueOf(authorization));
            final byte[] body = "{\"dataset\":[[\"tok\"]]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(("Bearer " + secret).equals(authorization) ? 200 : 401, body.length);
            try (final OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            final int port = server.getAddress().getPort();
            final MachineCdb.Ports ports = new MachineCdb.Ports(port, port, port, port);
            Files.writeString(machine.resolve("server.json"), """
                    {"version": 3, "pid": %d, "owner": "%s", "name": "comando", "started": "2026-11-18T00:00:00Z",
                     "ports": {"http": %d, "httpMin": %d, "pg": %d, "ilp": %d}, "token": "tok", "jar": "cdb.jar"}
                    """.formatted(ProcessHandle.current().pid(), dir.resolve("data"), port, port, port, port));
            try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", new RecordingSink(), ports)) {
                assertThat(db.secret()).contains(secret);
                assertThat(db.live()).contains(URI.create("http://127.0.0.1:" + port));
                Files.delete(machine.resolve("secret"));
                assertThat(db.secret()).isEmpty();
                assertThat(db.live()).isEmpty();
            }
            assertThat(seen).containsExactly("Bearer " + secret, "null");
        } finally {
            server.stop(0);
        }
    }

    /// An agent names this server as `server_start` and `server_stop` take it: its switch's name, lower-cased, is
    /// among the `server` argument's choices, which `ActionTools` checks before it looks the switch up by name.
    @Test
    void anAgentNamesTheServerAsTheSwitchDoes(@TempDir final Path dir) throws IOException {
        try (final MachineCdb db = new MachineCdb(dir.resolve("machine"), dir.resolve("data"), "",
                new RecordingSink(), freePorts())) {
            for (final String tool : List.of("server_start", "server_stop")) {
                final Action action = Actions.byTool(tool).orElseThrow();
                assertThat(action.args()).as(tool).anySatisfy(arg -> assertThat(arg.choices())
                        .contains(db.name().toLowerCase(Locale.ROOT)));
            }
        }
    }

    /// One server's life. Instance A starts it: `bin/start.sh` (0700), `lib/cdb-<hash>.jar`, and `server.json`
    /// v2 (0600) naming A's data root as owner, its live pid, its ports and a 32-hex token that `/exec` answers; its PG
    /// port answers on loopback and not on this machine's LAN address, when it has one. Instance B, on another data
    /// root, sees it live, gets the same endpoint from `ensureUp` without a second start (the pid unchanged), says who
    /// started it, and is refused a stop. It serves no web console page, and nothing listens on the ILP TCP and
    /// health ports. A's close leaves the process alive; the owner's stop ends it and
    /// removes `server.json`.
    @Test
    void anOwnerStartsTheServerAnotherInstanceUsesItAndOnlyTheOwnerStopsIt(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final Path rootA = dir.resolve("a");
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb a = new MachineCdb(machine, rootA, "a", sink, ports);
        final MachineCdb b = new MachineCdb(machine, dir.resolve("b"), "b", sink, ports);
        try {
            assertThat(a.want(false)).isEqualTo("cdb is not running");
            assertThat(a.want(true))
                    .isEqualTo("starting cdb; the outcome comes as a notice, and ui_get_state's servers show it");
            final Intent.Notify up = sink.await(Intent.Notify.class,
                    n -> n.text().startsWith("cdb is up") || n.text().startsWith("Cannot"), START_WITHIN);
            assertThat(up.level()).as(up.text()).isEqualTo(Notice.Level.INFO);
            assertThat(up.text()).isEqualTo("cdb is up: PG wire on 127.0.0.1:" + ports.pg()
                    + ", HTTP on http://localhost:" + ports.http());

            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(machine))).isEqualTo("rwx------");
            final Path script = machine.resolve("bin").resolve("start.sh");
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(script))).isEqualTo("rwx------");
            final String version = MachineCdb.jarName(MachineCdb.cdbJar());
            assertThat(machine.resolve("lib").resolve(version)).isRegularFile();
            final Path registry = machine.resolve("server.json");
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(registry))).isEqualTo("rw-------");
            final JsonNode entry = registry(machine);
            assertThat(entry.path("version").asInt()).isEqualTo(3);
            assertThat(entry.path("owner").asString()).isEqualTo(rootA.toAbsolutePath().normalize().toString());
            assertThat(entry.path("name").asString()).isEqualTo("comando · a");
            assertThat(entry.path("ports").path("http").asInt()).isEqualTo(ports.http());
            assertThat(entry.path("ports").path("httpMin").asInt()).isEqualTo(ports.httpMin());
            assertThat(entry.path("ports").path("pg").asInt()).isEqualTo(ports.pg());
            assertThat(entry.path("ports").path("ilp").asInt()).isEqualTo(ports.ilp());
            assertThat(entry.path("jar").asString()).isEqualTo(version);
            final String token = entry.path("token").asString();
            assertThat(token).matches("[0-9a-f]{32}");
            final long pid = entry.path("pid").asLong();
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive)).contains(true);
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(machine.resolve("secret"))))
                    .as("the owner secret the server made").isEqualTo("rw-------");
            assertThat(status(machine, ports, "/exec?query=SELECT%201", false)).as("no bearer").isEqualTo(401);
            assertThat(query(machine, ports, "SELECT token FROM cdb_server ORDER BY ts DESC LIMIT 1").path("dataset")
                    .path(0).path(0).asString()).isEqualTo(token);
            assertThat(a.want(true)).startsWith("cdb is up already: PG wire on 127.0.0.1:" + ports.pg() + ',');
            assertThat(a.log()).as("cdb's stdout.log, in the machine folder").isRegularFile()
                    .isEqualTo(machine.toAbsolutePath().normalize().resolve("stdout.log"));
            try (final Socket s = new Socket()) {
                s.connect(new InetSocketAddress(loopback(), ports.pg()), 2_000);
            }
            final Optional<InetAddress> lan = lanAddress();
            if (lan.isPresent()) {
                assertThatThrownBy(() -> {
                    try (final Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(lan.get(), ports.pg()), 2_000);
                    }
                }).isInstanceOf(IOException.class);
            }
            assertThat(status(machine, ports, "/index.html", true)).as("the web console").isEqualTo(404);
            for (final int off : List.of(ports.ilp(), ports.httpMin())) {
                assertThatThrownBy(() -> {
                    try (final Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(loopback(), off), 2_000);
                    }
                }).as("port %d", off).isInstanceOf(IOException.class);
            }

            final String written = Files.readString(registry);
            assertThat(b.live()).contains(URI.create("http://127.0.0.1:" + ports.http()));
            assertThat(b.ensureUp()).contains(URI.create("http://127.0.0.1:" + ports.http()));
            assertThat(registry).as("no second start rewrote it").hasContent(written);
            assertThat(query(machine, ports, "SELECT count() FROM cdb_server").path("dataset").path(0).path(0).asLong())
                    .as("one start").isEqualTo(1);
            final String startedBy = "started by comando · a (" + rootA.toAbsolutePath().normalize()
                    + "); only it stops it";
            assertThat(b.status()).isEqualTo(startedBy);
            assertThat(b.want(false)).isEqualTo("refused: " + startedBy);
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive)).contains(true);

            a.close();
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive)).as("the owner's close leaves it")
                    .contains(true);
            assertThat(b.live()).isPresent();

            sink.clear();
            stopThroughOwner(machine, ports);
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
            assertThat(registry).doesNotExist();
            assertThat(b.live()).isEmpty();
        } finally {
            a.close();
            b.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, a, b);
            }
        }
    }

    /// Two instances on two data roots that call `ensureUp` at once, released by a barrier, get one endpoint from one
    /// start: the `start.lock` serialises them, and `cdb_server` holds one row.
    @Test
    void twoConcurrentStartsStartOneServer(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final MachineCdb a = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        final MachineCdb b = new MachineCdb(machine, dir.resolve("b"), "b", new RecordingSink(), ports);
        try {
            final CyclicBarrier start = new CyclicBarrier(2);
            final CompletableFuture<Optional<URI>> first = CompletableFuture.supplyAsync(
                    () -> afterBarrier(start, a));
            final CompletableFuture<Optional<URI>> second = CompletableFuture.supplyAsync(
                    () -> afterBarrier(start, b));
            final Optional<URI> one = first.get(START_WITHIN.toSeconds() * 2, TimeUnit.SECONDS);
            final Optional<URI> other = second.get(START_WITHIN.toSeconds() * 2, TimeUnit.SECONDS);

            assertThat(one).contains(URI.create("http://127.0.0.1:" + ports.http()));
            assertThat(other).isEqualTo(one);
            assertThat(query(machine, ports, "SELECT count() FROM cdb_server").path("dataset").path(0).path(0).asLong())
                    .as("one start").isEqualTo(1);
        } finally {
            a.close();
            b.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, a, b);
            }
        }
    }

    /// With its watchdog on, the instance that started the server starts it again once its process is killed: a new
    /// launch within a live check, the first backoff and `start.sh`'s 10 s, then a new live process in `server.json`,
    /// one restart, and a notice that cdb was down and is up again; no warning.
    @Test
    void aKilledServerIsStartedAgain(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        try {
            assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + ports.http()));
            final long first = registry(machine).path("pid").asLong();
            final ProcessHandle killed = ProcessHandle.of(first).orElseThrow();
            killed.destroyForcibly();
            killed.onExit().get(STOP_WITHIN.toSeconds(), TimeUnit.SECONDS);

            checkUntil(db, "a new launch", Duration.ofSeconds(13), () -> db.launchedPid() != first);
            checkUntil(db, "the restart's end", START_WITHIN, () -> db.restarts() > 0 && !db.busy());
            final Intent.Notify back = sink.await(Intent.Notify.class, n -> n.text().contains("up again"),
                    Duration.ofSeconds(1));
            assertThat(back.level()).isEqualTo(Notice.Level.INFO);
            assertThat(back.text()).isEqualTo("cdb was down and is up again: PG wire on 127.0.0.1:" + ports.pg()
                    + ", HTTP on http://localhost:" + ports.http());
            final long second = registry(machine).path("pid").asLong();
            assertThat(second).isNotEqualTo(first);
            assertThat(ProcessHandle.of(second).map(ProcessHandle::isAlive)).contains(true);
            assertThat(db.live()).isPresent();
            assertThat(db.restarts()).isEqualTo(1);
            assertThat(warnings(sink)).isEmpty();
        } finally {
            db.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// A server its owner stops on purpose stays down: neither the owner's watchdog nor another instance's in this JVM
    /// restarts it over three live checks and the first backoff.
    @Test
    void aServerStoppedOnPurposeIsNotRestarted(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb a = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        final MachineCdb b = new MachineCdb(machine, dir.resolve("b"), "b", new RecordingSink(), ports, WAL_EVERY);
        try {
            assertThat(a.ensureUp()).isPresent();
            assertThat(b.ensureUp()).isPresent();
            final long pid = registry(machine).path("pid").asLong();
            assertThat(a.want(false)).startsWith("stopping cdb");
            final Intent.Notify down = sink.await(Intent.Notify.class,
                    n -> n.text().equals("cdb is down") || n.text().startsWith("Cannot"), STOP_WITHIN);
            assertThat(down.text()).isEqualTo("cdb is down");

            Awaitility.await("nothing restarts it").during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(8))
                    .pollInterval(Duration.ofMillis(100)).until(() -> {
                        a.isRunning();
                        b.isRunning();
                        return a.restarts() == 0 && b.restarts() == 0 && !Files.exists(machine.resolve("server.json"));
                    });
            assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
        } finally {
            a.close();
            b.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, a, b);
            }
        }
    }

    /// A stop on purpose holds against a live check that the stopping server still answers: another instance's
    /// watchdog sees the stopped pid live while it shuts down (3 s here), then gone, and restarts nothing. The server
    /// is a fake whose registry names a `bash` that takes 3 s to exit at SIGTERM.
    @Test
    void aCheckTheStoppingServerAnswersKeepsTheStop(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[]", new AtomicInteger());
        final Process stand = stand(machine, "sleep 3;");
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb a = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        final MachineCdb b = new MachineCdb(machine, dir.resolve("b"), "b", new RecordingSink(), ports, WAL_EVERY);
        try {
            final int port = fake.getAddress().getPort();
            fakeRegistry(machine, stand.pid(), dir.resolve("a"), port);
            assertThat(a.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));
            assertThat(b.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));
            assertThat(a.want(false)).startsWith("stopping cdb");

            Awaitility.await("nothing restarts it").during(Duration.ofSeconds(8)).atMost(Duration.ofSeconds(10))
                    .pollInterval(Duration.ofMillis(100)).until(() -> {
                        a.isRunning();
                        b.isRunning();
                        return a.restarts() == 0 && b.restarts() == 0;
                    });
            assertThat(sink.await(Intent.Notify.class, n -> n.text().equals("cdb is down"), Duration.ofSeconds(1)))
                    .isNotNull();
            assertThat(stand.isAlive()).isFalse();
            assertThat(machine.resolve("server.json")).doesNotExist();
        } finally {
            a.close();
            b.close();
            endStand(stand);
            fake.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, a, b);
            }
        }
    }

    /// While a server is stopped on purpose, `ensureUp`, which the metrics sink calls, starts nothing and gives no
    /// endpoint, in the instance that stopped it and in another; a start asked for ends that, and `ensureUp` gives the
    /// new server.
    @Test
    void ensureUpStartsNothingAfterAStopOnPurposeUntilAStart(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb a = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports);
        final MachineCdb b = new MachineCdb(machine, dir.resolve("b"), "b", new RecordingSink(), ports);
        try {
            assertThat(a.ensureUp()).isPresent();
            assertThat(a.want(false)).startsWith("stopping cdb");
            assertThat(sink.await(Intent.Notify.class, n -> n.text().equals("cdb is down") || n.text().startsWith(
                    "Cannot"), STOP_WITHIN).text()).isEqualTo("cdb is down");

            assertThat(b.ensureUp()).isEmpty();
            assertThat(a.ensureUp()).isEmpty();
            assertThat(machine.resolve("server.json")).doesNotExist();

            sink.clear();
            assertThat(a.want(true)).startsWith("starting cdb");
            assertThat(sink.await(Intent.Notify.class, n -> n.text().startsWith("cdb is up")
                    || n.text().startsWith("Cannot"), START_WITHIN).text()).startsWith("cdb is up");
            assertThat(b.ensureUp()).contains(URI.create("http://127.0.0.1:" + ports.http()));
        } finally {
            a.close();
            b.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, a, b);
            }
        }
    }

    /// This instance's server, alive but not answering its token, is stopped and started again after three live
    /// checks in a row: the hung process ended, a new server on the instance's ports, the notice saying so, no
    /// warning. Meanwhile a start on the hung server's port is refused naming that server, not another process. The
    /// hung server is a fake that answers 503, whose registry names a `sleep` this test started.
    @Test
    void aHungServerOfItsOwnIsStoppedAndStartedAgain(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicBoolean answering = new AtomicBoolean(true);
        final HttpServer fake = fakeCdb(answering, "[]", new AtomicInteger());
        final Process stand = new ProcessBuilder("sleep", "600").start();
        final MachineCdb.Ports ports = freePorts();
        final int port = fake.getAddress().getPort();
        final RecordingSink sink = new RecordingSink();
        final RecordingSink other = new RecordingSink();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY);
        final MachineCdb onItsPort = new MachineCdb(machine, dir.resolve("other"), "other", other,
                new MachineCdb.Ports(port, ports.httpMin(), ports.pg(), ports.ilp()));
        try {
            fakeRegistry(machine, stand.pid(), dir.resolve("data"), port);
            assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));
            answering.set(false);

            onItsPort.toggle();
            assertThat(other.await(Intent.Notify.class, n -> n.text().startsWith("Cannot start"), START_WITHIN)
                    .text()).isEqualTo("Cannot start cdb: port " + port + " is held by cdb [pid=" + stand.pid()
                    + "], which server.json names and which does not answer its token");

            checkUntil(db, "the restart", START_WITHIN, () -> !upAgain(sink).isEmpty() && !db.busy());
            assertThat(upAgain(sink)).singleElement().satisfies(n -> {
                assertThat(n.level()).isEqualTo(Notice.Level.INFO);
                assertThat(n.text()).isEqualTo("cdb did not answer and is up again: PG wire on 127.0.0.1:"
                        + ports.pg() + ", HTTP on http://localhost:" + ports.http());
            });
            assertThat(stand.isAlive()).as("the hung server's process").isFalse();
            assertThat(registry(machine).path("ports").path("http").asInt()).isEqualTo(ports.http());
            assertThat(db.restarts()).isEqualTo(1);
            assertThat(warnings(sink)).isEmpty();
        } finally {
            db.close();
            onItsPort.close();
            stand.destroyForcibly();
            fake.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// The process that answered is the only one the watchdog stops as hung, and only while that process lives: once it
    /// has ended, its handle is never stopped, and the watchdog starts a new server as for one that died, with no stop
    /// tried first. The server is a fake whose registry names a short `sleep` this test started and waits out.
    @Test
    void aServerWhoseProcessEndedIsStartedAgainWithoutAStop(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicBoolean answering = new AtomicBoolean(true);
        final HttpServer fake = fakeCdb(answering, "[]", new AtomicInteger());
        final Process brief = new ProcessBuilder("sleep", "2").start();
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY);
        try {
            final int port = fake.getAddress().getPort();
            fakeRegistry(machine, brief.pid(), dir.resolve("data"), port);
            assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));
            answering.set(false);
            // no live check runs meanwhile, so none sees the process alive and unanswered
            assertThat(brief.waitFor(10, TimeUnit.SECONDS)).as("the answering process ended").isTrue();

            checkUntil(db, "the restart", START_WITHIN, () -> !upAgain(sink).isEmpty() && !db.busy());
            assertThat(upAgain(sink)).singleElement().extracting(Intent.Notify::text).isEqualTo(
                    "cdb was down and is up again: PG wire on 127.0.0.1:" + ports.pg() + ", HTTP on http://localhost:"
                            + ports.http());
            assertThat(registry(machine).path("ports").path("http").asInt()).isEqualTo(ports.http());
            assertThat(db.restarts()).isEqualTo(1);
            assertThat(warnings(sink)).isEmpty();
        } finally {
            db.close();
            brief.destroyForcibly();
            fake.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// A restart that keeps failing, here because a plain `ServerSocket` holds the instance's HTTP port, is told once
    /// as a warning across two failed tries; when a server answers its token again, the recovery is told once, as
    /// information. The first server is a fake that stops answering, so it is stopped as hung; the one that recovers
    /// is the same fake under a second `sleep`, as if another writer had started it.
    @Test
    void aFailingRestartWarnsOnceAndTellsTheRecovery(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicBoolean answering = new AtomicBoolean(true);
        final HttpServer fake = fakeCdb(answering, "[]", new AtomicInteger());
        final Process stand = new ProcessBuilder("sleep", "600").start();
        final Process again = new ProcessBuilder("sleep", "600").start();
        // a backlog for every connect of the tries: the socket never accepts
        try (final ServerSocket held = new ServerSocket(0, 50, loopback())) {
            final MachineCdb.Ports free = freePorts();
            final MachineCdb.Ports ports = new MachineCdb.Ports(held.getLocalPort(), free.httpMin(), free.pg(),
                    free.ilp());
            final int port = fake.getAddress().getPort();
            fakeRegistry(machine, stand.pid(), dir.resolve("data"), port);
            final RecordingSink sink = new RecordingSink();
            try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY)) {
                assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));
                answering.set(false);

                checkUntil(db, "two failed restarts", Duration.ofSeconds(60), () -> db.restarts() >= 2);
                assertThat(warnings(sink)).singleElement().extracting(Intent.Notify::text)
                        .isEqualTo("cdb is down and does not restart: port " + held.getLocalPort()
                                + " is held by a process that is not this machine's comando cdb; comando keeps trying");

                fakeRegistry(machine, again.pid(), dir.resolve("data"), port);
                answering.set(true);
                checkUntil(db, "the recovery", Duration.ofSeconds(60), () -> !upAgain(sink).isEmpty() && !db.busy());
                assertThat(upAgain(sink)).singleElement().satisfies(n -> {
                    assertThat(n.level()).isEqualTo(Notice.Level.INFO);
                    assertThat(n.text()).endsWith("is up again: PG wire on 127.0.0.1:" + port
                            + ", HTTP on http://localhost:" + port);
                });
                assertThat(warnings(sink)).hasSize(1);
            }
        } finally {
            stand.destroyForcibly();
            again.destroyForcibly();
            fake.stop(0);
        }
    }

    /// A table still suspended after the restart made for it is told once as a warning, and the server is not
    /// restarted for it again over the next asks. The server is a fake whose registry names a `bash` that, at
    /// SIGTERM, puts in place a registry naming a second `sleep` on the same fake: the restart finds that one live.
    @Test
    void aTableStillSuspendedAfterItsRestartIsToldOnce(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicInteger asked = new AtomicInteger();
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[[\"scratch_index\",true]]", asked);
        final int port = fake.getAddress().getPort();
        final Process next = new ProcessBuilder("sleep", "600").start();
        Files.writeString(machine.resolve("next.json"), registryJson(next.pid(), dir.resolve("data"), port));
        final Process stand = stand(machine, "mv next.json server.json;");
        final RecordingSink sink = new RecordingSink();
        final MachineCdb.Ports ports = freePorts();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY);
        try {
            fakeRegistry(machine, stand.pid(), dir.resolve("data"), port);
            assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));

            checkUntil(db, "the warning", Duration.ofSeconds(30), () -> !warnings(sink).isEmpty() && !db.busy());
            assertThat(registry(machine).path("pid").asLong()).isEqualTo(next.pid());
            final int before = asked.get();
            Awaitility.await("no second restart").during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(7))
                    .pollInterval(Duration.ofMillis(100)).until(() -> {
                        db.isRunning();
                        return db.restarts() == 1;
                    });
            assertThat(asked.get() - before).as("asks after the warning").isGreaterThanOrEqualTo(2);
            assertThat(sink.of(Intent.Notify.class)).filteredOn(n -> n.text().startsWith("cdb restarted"))
                    .singleElement().extracting(Intent.Notify::text).isEqualTo(
                            "cdb restarted to resume table scratch_index: PG wire on 127.0.0.1:" + port
                                    + ", HTTP on http://localhost:" + port);
            assertThat(warnings(sink)).singleElement().extracting(Intent.Notify::text).isEqualTo(
                    "cdb table scratch_index is still suspended after a restart; see " + machine.resolve("stdout.log"));
        } finally {
            db.close();
            endStand(stand);
            // waited for, so its pid is not seen alive by the stop below
            next.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fake.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// A stop asked of this instance's server whose process lives but was never seen answering its token signals
    /// nothing, as the pid may name another process, and says so as a warning.
    @Test
    void aStopOfAProcessNeverSeenAnsweringLeavesItAndHolds(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final Process mute = new ProcessBuilder("sleep", "600").start();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb.Ports ports = freePorts();
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY)) {
            fakeRegistry(machine, mute.pid(), dir.resolve("data"), ports.http());
            assertThat(db.want(false)).startsWith("stopping cdb");
            final Intent.Notify told = sink.await(Intent.Notify.class, n -> n.text().startsWith("Cannot stop cdb"),
                    STOP_WITHIN);
            assertThat(told.level()).isEqualTo(Notice.Level.WARN);
            assertThat(told.text()).startsWith("Cannot stop cdb: the process the registry names does not answer")
                    .contains("[pid=" + mute.pid() + ", registry=");
            assertThat(mute.isAlive()).as("the process never seen answering").isTrue();
        } finally {
            mute.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    /// A stop asked of this instance's server that answered a live check and has stopped answering stops that
    /// process, through the handle of the check it answered, and tells that cdb is down; the stop holds against the
    /// watchdog, armed by that check, which restarts nothing.
    @Test
    void aStopOfAServerThatStoppedAnsweringStopsIt(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicBoolean answering = new AtomicBoolean(true);
        final HttpServer fake = fakeCdb(answering, "[]", new AtomicInteger());
        final Process hung = new ProcessBuilder("sleep", "600").start();
        final RecordingSink sink = new RecordingSink();
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, freePorts(), WAL_EVERY)) {
            fakeRegistry(machine, hung.pid(), dir.resolve("data"), fake.getAddress().getPort());
            checkUntil(db, "the live check it answers", Duration.ofSeconds(10), db::isRunning);
            answering.set(false);
            assertThat(db.want(false)).startsWith("stopping cdb");
            sink.await(Intent.Notify.class, n -> n.text().equals("cdb is down"), STOP_WITHIN);
            assertThat(hung.waitFor(10, TimeUnit.SECONDS)).as("the process that stopped answering ended").isTrue();
            nothingRestarts(db);
        } finally {
            hung.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fake.stop(0);
        }
    }

    /// A stop's outcome is told once the stop has ended: whoever acts on "cdb is down" finds the switch free and the
    /// server not running, so a start asked then is not refused as busy.
    @Test
    void aStopIsToldOnceTheSwitchIsFree(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[]", new AtomicInteger());
        final Process server = new ProcessBuilder("sleep", "600").start();
        final CompletableFuture<MachineCdb> stopped = new CompletableFuture<>();
        final CompletableFuture<String> atNotice = new CompletableFuture<>();
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", intent -> {
            if (intent instanceof Intent.Notify(_, final String text, _, _) && text.equals("cdb is down")) {
                final MachineCdb told = stopped.orTimeout(10, TimeUnit.SECONDS).join();
                atNotice.complete("busy=" + told.busy() + ", running=" + told.isRunning());
            }
        }, freePorts())) {
            stopped.complete(db);
            fakeRegistry(machine, server.pid(), dir.resolve("data"), fake.getAddress().getPort());
            checkUntil(db, "the live check it answers", Duration.ofSeconds(10), db::isRunning);
            assertThat(db.want(false)).startsWith("stopping cdb");
            assertThat(atNotice.get(STOP_WITHIN.toSeconds(), TimeUnit.SECONDS)).isEqualTo("busy=false, running=false");
        } finally {
            server.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fake.stop(0);
        }
    }

    /// A stop asked of this instance's server that answered a live check and has since died tells that cdb is not
    /// running and holds against the watchdog, armed by that check, which restarts nothing.
    @Test
    void aStopOfAServerThatDiedHolds(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[]", new AtomicInteger());
        final Process gone = new ProcessBuilder("sleep", "600").start();
        final RecordingSink sink = new RecordingSink();
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, freePorts(), WAL_EVERY)) {
            fakeRegistry(machine, gone.pid(), dir.resolve("data"), fake.getAddress().getPort());
            checkUntil(db, "the live check it answers", Duration.ofSeconds(10), db::isRunning);
            assertThat(gone.destroyForcibly().waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(db.want(false)).isEqualTo("cdb is not running");
            nothingRestarts(db);
        } finally {
            gone.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fake.stop(0);
        }
    }

    /// A start asked while the window's cached state says down, of a server that answers, tells that cdb is up
    /// already, where, as the start's answer promised a notice.
    @Test
    void aStartOfAServerAlreadyUpIsTold(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[]", new AtomicInteger());
        final int port = fake.getAddress().getPort();
        final Process server = new ProcessBuilder("sleep", "600").start();
        final RecordingSink sink = new RecordingSink();
        try (final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, freePorts())) {
            fakeRegistry(machine, server.pid(), dir.resolve("data"), port);
            assertThat(db.want(true)).startsWith("starting cdb");
            final Intent.Notify told = sink.await(Intent.Notify.class, n -> n.text().startsWith("cdb is up"),
                    STOP_WITHIN);
            assertThat(told.text()).startsWith("cdb is up already: PG wire on 127.0.0.1:" + port);
            assertThat(server.isAlive()).isTrue();
        } finally {
            server.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            fake.stop(0);
        }
    }

    /// A live server of this instance whose `wal_tables()` lists a suspended table is restarted once: its process
    /// stopped, a new server started on the instance's ports, the notice naming the table; no warning, and no second
    /// restart over at least two more asks. The suspended server is a fake whose registry names a `sleep` this test
    /// started.
    @Test
    void aSuspendedTableRestartsTheServerOnce(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final HttpServer fake = fakeCdb(new AtomicBoolean(true), "[[\"metrics\",false],[\"scratch_index\",true]]",
                new AtomicInteger());
        final Process stand = new ProcessBuilder("sleep", "600").start();
        final MachineCdb.Ports ports = freePorts();
        final RecordingSink sink = new RecordingSink();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY);
        try {
            final int port = fake.getAddress().getPort();
            fakeRegistry(machine, stand.pid(), dir.resolve("data"), port);
            assertThat(db.ensureUp()).contains(URI.create("http://127.0.0.1:" + port));

            checkUntil(db, "the restart", START_WITHIN, () -> !sink.of(Intent.Notify.class).isEmpty() && !db.busy());
            final Intent.Notify restarted = sink.await(Intent.Notify.class,
                    n -> n.text().startsWith("cdb restarted"), Duration.ofSeconds(1));
            assertThat(restarted.level()).isEqualTo(Notice.Level.INFO);
            assertThat(restarted.text()).isEqualTo("cdb restarted to resume table scratch_index: PG wire on 127.0.0.1:"
                    + ports.pg() + ", HTTP on http://localhost:" + ports.http());
            assertThat(stand.isAlive()).as("the suspended server's process").isFalse();
            assertThat(registry(machine).path("ports").path("http").asInt()).isEqualTo(ports.http());
            Awaitility.await("no second restart").during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(7))
                    .pollInterval(Duration.ofMillis(100)).until(() -> {
                        db.isRunning();
                        return db.restarts() == 1;
                    });
            assertThat(warnings(sink)).isEmpty();
        } finally {
            db.close();
            stand.destroyForcibly();
            fake.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// A live server of this instance whose registry names another copy of cdb's jar, as after an upgrade, is stopped
    /// and started on this comando's jar at the first live check: a new process of the same owner, the registry naming
    /// that jar, the rows written before still there, one restart with its notice and no warning, and none after it. An
    /// instance on another data root leaves the same server alone, and its watchdog, checking all through the move,
    /// does not start a server of its own in between.
    @Test
    void aComandoWithAnotherCdbMovesItsServerToItsOwn(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final String jar = MachineCdb.jarName(MachineCdb.cdbJar());
        final RecordingSink sink = new RecordingSink();
        final MachineCdb before = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        final MachineCdb other = new MachineCdb(machine, dir.resolve("b"), "b", new RecordingSink(), ports, WAL_EVERY);
        final MachineCdb after = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        try {
            assertThat(before.ensureUp()).isPresent();
            before.close();
            final long old = registry(machine).path("pid").asLong();
            renameJar(machine, jar);

            nothingRestarts(other);
            assertThat(ProcessHandle.of(old).map(ProcessHandle::isAlive)).as("another owner's").contains(true);

            checkUntil(after, "the move", START_WITHIN, () -> {
                other.isRunning();
                return after.restarts() > 0 && !after.busy();
            });
            final Intent.Notify told = sink.await(Intent.Notify.class, n -> n.text().startsWith("cdb restarted"),
                    Duration.ofSeconds(1));
            assertThat(told.text()).isEqualTo("cdb restarted on this comando's version: PG wire on 127.0.0.1:"
                    + ports.pg() + ", HTTP on http://localhost:" + ports.http());
            assertThat(ProcessHandle.of(old).map(ProcessHandle::isAlive).orElse(false)).as("the former").isFalse();
            assertThat(registry(machine).path("jar").asString()).isEqualTo(jar);
            assertThat(registry(machine).path("pid").asLong()).isNotEqualTo(old);
            assertThat(registry(machine).path("owner").asString())
                    .isEqualTo(dir.resolve("a").toAbsolutePath().normalize().toString());
            assertThat(query(machine, ports, "SELECT count() FROM cdb_server").path("dataset").path(0).path(0).asLong())
                    .as("the former start's row and the new one's").isEqualTo(2);
            restartsStay(after, 1);
            assertThat(warnings(sink)).isEmpty();
        } finally {
            before.close();
            other.close();
            after.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, before, other, after);
            }
        }
    }

    /// When this comando's cdb exits at its start, here a copy of its jar that is no jar, the former copy is started
    /// again: the server is up on it with its data, one warning says so, and the move is not tried again. Killed after
    /// that, it is started again on the former copy, not on the one that failed.
    @Test
    void aCdbThatDoesNotStartGivesWayToTheFormerOne(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final String jar = MachineCdb.jarName(MachineCdb.cdbJar());
        final RecordingSink sink = new RecordingSink();
        final MachineCdb before = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        final MachineCdb after = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        try {
            assertThat(before.ensureUp()).isPresent();
            before.close();
            final long old = registry(machine).path("pid").asLong();
            final String former = renameJar(machine, jar);
            final Path own = machine.resolve("lib").resolve(jar);
            Files.copy(own, machine.resolve("lib").resolve(former));
            Files.delete(own);
            Files.writeString(own, "no jar");

            checkUntil(after, "the way back", START_WITHIN, () -> !warnings(sink).isEmpty() && !after.busy());
            assertThat(warnings(sink)).singleElement().satisfies(n -> assertThat(n.text())
                    .startsWith("This comando's cdb did not start, so the former one runs again; see "));
            assertThat(registry(machine).path("jar").asString()).isEqualTo(former);
            assertThat(registry(machine).path("pid").asLong()).isNotEqualTo(old);
            assertThat(query(machine, ports, "SELECT count() FROM cdb_server").path("dataset").path(0).path(0).asLong())
                    .as("both starts' rows").isEqualTo(2);
            restartsStay(after, 1);

            final ProcessHandle killed = ProcessHandle.of(registry(machine).path("pid").asLong()).orElseThrow();
            killed.destroyForcibly();
            killed.onExit().get(STOP_WITHIN.toSeconds(), TimeUnit.SECONDS);
            checkUntil(after, "the restart", START_WITHIN, () -> after.restarts() > 1 && !after.busy());
            assertThat(registry(machine).path("jar").asString()).isEqualTo(former);
            assertThat(after.live()).isPresent();
            assertThat(after.restarts()).isEqualTo(2);
        } finally {
            before.close();
            after.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, before, after);
            }
        }
    }

    /// When this comando's jar cannot be copied, here as a folder has its name, the server stopped for the move is
    /// started again from the former copy, with the warning.
    @Test
    void aJarThatCannotBeCopiedGivesWayToTheFormerOne(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final Path lib = machine.resolve("lib");
        final MachineCdb.Ports ports = freePorts();
        final String jar = MachineCdb.jarName(MachineCdb.cdbJar());
        final RecordingSink sink = new RecordingSink();
        final MachineCdb before = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        final MachineCdb after = new MachineCdb(machine, dir.resolve("a"), "a", sink, ports, WAL_EVERY);
        try {
            assertThat(before.ensureUp()).isPresent();
            before.close();
            final String former = renameJar(machine, jar);
            Files.move(lib.resolve(jar), lib.resolve(former));
            // a folder under the copy's name: no regular file is there, and the copy cannot be moved over it
            Files.createDirectories(lib.resolve(jar).resolve("taken"));

            checkUntil(after, "the way back", START_WITHIN, () -> !warnings(sink).isEmpty() && !after.busy());
            assertThat(warnings(sink)).singleElement().satisfies(n -> assertThat(n.text())
                    .startsWith("This comando's cdb did not start, so the former one runs again; see "));
            assertThat(registry(machine).path("jar").asString()).isEqualTo(former);
            assertThat(after.live()).isPresent();
        } finally {
            before.close();
            after.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, before, after);
            }
        }
    }

    /// A move whose server does not answer its token when it is about to be stopped leaves it running and is tried
    /// again: the second try ends on this comando's jar, with one notice. The former server is a fake whose registry
    /// names a `sleep` this test started; it misses every token query after the first until the first try ended.
    @Test
    void aMoveTheServerDidNotAnswerIsTriedAgain(@TempDir final Path dir) throws Exception {
        final Path machine = Files.createDirectories(dir.resolve("machine"));
        final AtomicInteger asked = new AtomicInteger();
        final MachineCdb.Ports ports = freePorts();
        final String jar = MachineCdb.jarName(MachineCdb.cdbJar());
        final RecordingSink sink = new RecordingSink();
        final MachineCdb db = new MachineCdb(machine, dir.resolve("data"), "", sink, ports, WAL_EVERY);
        final HttpServer front = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        front.createContext("/exec", exchange -> {
            final boolean miss = String.valueOf(exchange.getRequestURI().getQuery()).contains("cdb_server")
                    && asked.incrementAndGet() > 1 && db.restarts() == 0;
            final byte[] body = "{\"dataset\":[[\"tok\"]]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(miss ? 503 : 200, body.length);
            try (final OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        front.start();
        final Process stand = new ProcessBuilder("sleep", "600").start();
        try {
            Files.writeString(machine.resolve("server.json"), registryJson(stand.pid(), dir.resolve("data"),
                    front.getAddress().getPort()).replace("cdb.jar", FORMER_JAR));

            checkUntil(db, "the refused try", START_WITHIN, () -> db.restarts() == 1 && !db.busy());
            assertThat(stand.isAlive()).as("the server that did not answer").isTrue();
            assertThat(sink.of(Intent.Notify.class)).isEmpty();

            checkUntil(db, "the second try", START_WITHIN, () -> db.restarts() == 2 && !db.busy()
                    && !sink.of(Intent.Notify.class).isEmpty());
            assertThat(stand.isAlive()).isFalse();
            assertThat(registry(machine).path("jar").asString()).isEqualTo(jar);
            assertThat(sink.of(Intent.Notify.class)).singleElement().satisfies(n -> assertThat(n.text())
                    .startsWith("cdb restarted on this comando's version: "));
        } finally {
            db.close();
            stand.destroyForcibly();
            front.stop(0);
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, db);
            }
        }
    }

    /// A comando closed right after its start launched the server leaves one the registry names, or none: the next
    /// comando's `ensureUp` has a server, and is not refused a port an unknown process holds.
    @Test
    void aStartCutOffByTheCloseLeavesNoUnknownServer(@TempDir final Path dir) throws Exception {
        final Path machine = dir.resolve("machine");
        final MachineCdb.Ports ports = freePorts();
        final MachineCdb cut = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        final MachineCdb next = new MachineCdb(machine, dir.resolve("a"), "a", new RecordingSink(), ports);
        try {
            assertThat(cut.want(true)).startsWith("starting cdb");
            Awaitility.await("the launch").atMost(START_WITHIN).pollInterval(Duration.ofMillis(5))
                    .until(() -> cut.launchedPid() > 0);
            cut.close();
            final long pid = cut.launchedPid();
            if (!Files.exists(machine.resolve("server.json"))) {
                Awaitility.await("the cut off server's end").atMost(STOP_WITHIN).pollInterval(Duration.ofMillis(50))
                        .until(() -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
            }

            assertThat(next.ensureUp()).contains(URI.create("http://127.0.0.1:" + ports.http()));
        } finally {
            cut.close();
            next.close();
            try {
                stopThroughOwner(machine, ports);
            } finally {
                endLaunched(machine, cut, next);
            }
        }
    }

    private static Optional<URI> afterBarrier(final CyclicBarrier start, final MachineCdb db) {
        try {
            start.await(10, TimeUnit.SECONDS);
        } catch (final Exception e) {
            throw new IllegalStateException("the other start did not come", e);
        }
        return db.ensureUp();
    }

    /// Calls `db.isRunning()` every 100 ms for 4 s, so the watchdog looks well past its first backoff, and fails if it
    /// tried a restart.
    private static void nothingRestarts(final MachineCdb db) {
        Awaitility.await("nothing restarts it").during(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(6))
                .pollInterval(Duration.ofMillis(100)).until(() -> {
                    db.isRunning();
                    return db.restarts() == 0;
                });
    }

    /// Calls `db.isRunning()` every 100 ms, as the window does every second, so its live checks and watchdog run, until
    /// `until` holds; fails after `within`.
    private static void checkUntil(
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

    /// Ends a [#stand] and the processes it started.
    private static void endStand(final Process stand) {
        stand.descendants().forEach(ProcessHandle::destroyForcibly);
        stand.destroyForcibly();
    }

    /// A fake cdb on a free loopback port: `/exec` answers the token query with `tok`, `wal_tables()` with `walRows`
    /// and anything else with no rows, each with 200 while `answering` and 503 otherwise; `walAsked` counts the
    /// `wal_tables()` asks. No bearer is asked for.
    private static HttpServer fakeCdb(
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
    private static void fakeRegistry(final Path machine, final long pid, final Path owner, final int port)
            throws IOException {
        Files.writeString(machine.resolve("server.json"), registryJson(pid, owner, port));
    }

    /// The text of a [#fakeRegistry].
    private static String registryJson(final long pid, final Path owner, final int port) {
        return """
                {"version": 3, "pid": %d, "owner": "%s", "name": "comando", "started": "2026-12-11T00:00:00Z",
                 "ports": {"http": %d, "httpMin": %d, "pg": %d, "ilp": %d}, "token": "tok", "jar": "cdb.jar"}
                """.formatted(pid, owner.toAbsolutePath().normalize(), port, port, port, port);
    }

    /// The notices `sink` got that say cdb is up again.
    private static List<Intent.Notify> upAgain(final RecordingSink sink) {
        return sink.of(Intent.Notify.class).stream().filter(n -> n.text().contains("up again")).toList();
    }

    /// The notices `sink` got at the warning level.
    private static List<Intent.Notify> warnings(final RecordingSink sink) {
        return sink.of(Intent.Notify.class).stream().filter(n -> n.level() == Notice.Level.WARN).toList();
    }

    /// Makes `server.json` name another copy than `jar`, as a server of a comando with another cdb has it; its name.
    private static String renameJar(final Path machine, final String jar) throws IOException {
        final Path file = machine.resolve("server.json");
        Files.writeString(file, Files.readString(file).replace(jar, FORMER_JAR));
        assertThat(registry(machine).path("jar").asString()).isEqualTo(FORMER_JAR);
        return FORMER_JAR;
    }

    /// Calls `db.isRunning()` every 100 ms for 4 s, several times the wait before another try, and fails if `db` tried
    /// more restarts or moves than `tried`.
    private static void restartsStay(final MachineCdb db, final int tried) {
        Awaitility.await("no other restart").during(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(6))
                .pollInterval(Duration.ofMillis(100)).until(() -> {
                    db.isRunning();
                    return db.restarts() == tried;
                });
    }

    /// `request` with the owner secret in `machine` as its bearer; the server made the file at its start.
    private static HttpRequest.Builder bearer(final Path machine, final HttpRequest.Builder request) {
        return request.header("Authorization", "Bearer " + MachineCdb.secretIn(machine).orElseThrow());
    }

    /// Four ports free on loopback now, none of the defaults; released before the server binds them.
    private static MachineCdb.Ports freePorts() throws IOException {
        final List<ServerSocket> held = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                held.add(new ServerSocket(0, 1, loopback()));
            }
            final List<Integer> ports = held.stream().map(ServerSocket::getLocalPort).toList();
            assertThat(ports).doesNotContainAnyElementsOf(DEFAULT_PORTS);
            return new MachineCdb.Ports(ports.get(0), ports.get(1), ports.get(2), ports.get(3));
        } finally {
            for (final ServerSocket s : held) {
                s.close();
            }
        }
    }

    private static Optional<InetAddress> lanAddress() throws SocketException {
        for (final NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (n.isUp() && !n.isLoopback()) {
                for (final InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        return Optional.of(a);
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static InetAddress loopback() throws IOException {
        return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    }

    /// Ends the server each of `dbs` launched while it still runs and names this test's `machine` folder: a start
    /// that timed out, failed its statements or was cut off leaves its process without a `server.json`, which
    /// [#stopThroughOwner] then finds nothing in. The pid is the one `start.sh` printed to that instance, never a
    /// process found by name; a pid the system gave to another process since names another folder and is left.
    private static void endLaunched(final Path machine, final MachineCdb... dbs) throws Exception {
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
    private static JsonNode query(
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

    /// Runs `script` with bash, as a start does: it ends with 0 within 10 s and prints the pid of the background
    /// `java`, which is then waited for as long again, since that child opens `stdout.log` for append after the script
    /// has ended and would put it back while `@TempDir` deletes the folder.
    private static void runScript(final Path script) throws Exception {
        final Process p = new ProcessBuilder("/bin/bash", script.toString()).redirectErrorStream(true).start();
        try {
            assertThat(p.waitFor(10, TimeUnit.SECONDS)).as("start.sh ended").isTrue();
            final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.exitValue()).as(out).isZero();
            final String last = out.strip().lines().toList().getLast();
            assertThat(last).as(out).matches("\\d+");
            final long pid = Long.parseLong(last);
            final Optional<ProcessHandle> child = ProcessHandle.of(pid);
            if (child.isPresent()) {
                child.get().onExit().get(10, TimeUnit.SECONDS);
            }
        } finally {
            p.destroyForcibly();
        }
    }

    private static JsonNode registry(final Path machine) throws IOException {
        return Json.readTree(Files.readString(machine.resolve("server.json")));
    }

    /// The status of a GET of `path` on the server's HTTP port, with the owner secret in `machine` when `withSecret`.
    private static int status(
            final Path machine,
            final MachineCdb.Ports ports,
            final String path,
            final boolean withSecret
    ) throws IOException, InterruptedException {
        try (final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            final URI uri = URI.create("http://127.0.0.1:" + ports.http() + path);
            final HttpRequest.Builder request = HttpRequest.newBuilder(uri);
            return http.send((withSecret ? bearer(machine, request) : request).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    /// A stand-in server process: a `bash` in `machine` that waits on a `sleep` and, at SIGTERM, ends it, runs
    /// `onTerm` and exits 0.
    private static Process stand(final Path machine, final String onTerm) throws IOException {
        final Path script = machine.resolve("stand.sh");
        Files.writeString(script, "sleep 600 & s=$!\ntrap 'kill $s; " + onTerm + " exit 0' TERM\nwait\n");
        return new ProcessBuilder("/bin/bash", script.toString()).directory(machine.toFile()).start();
    }

    /// Stops the server `server.json` names through a fresh instance on its owner's data root, as the owner would, and
    /// waits for the notice; nothing when there is no `server.json`.
    private static void stopThroughOwner(final Path machine, final MachineCdb.Ports ports) throws IOException {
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
}
