package dev.marregui.comando.app.cdb;

import com.sun.net.httpserver.HttpServer;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.testkit.RecordingSink;

import static org.assertj.core.api.Assertions.assertThat;

/// The watchdog of [MachineCdb], on where a test asks for it: it starts a killed server again and a hung one of its
/// own, leaves one stopped on purpose down, also against a check its stopping server still answers and against
/// `ensureUp`, until a start is asked for; it warns once across failing restarts and tells the recovery, restarts a
/// server with a suspended table once, and warns once when that table is still suspended after it.
class MachineCdbWatchdogTest extends MachineCdbFixture {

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

    /// Ends a [#stand] and the processes it started.
    private static void endStand(final Process stand) {
        stand.descendants().forEach(ProcessHandle::destroyForcibly);
        stand.destroyForcibly();
    }

    /// The notices `sink` got that say cdb is up again.
    private static List<Intent.Notify> upAgain(final RecordingSink sink) {
        return sink.of(Intent.Notify.class).stream().filter(n -> n.text().contains("up again")).toList();
    }
}
