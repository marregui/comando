import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Starts a package of comando as its user would: installs it as {@code INSTALL.md} section 3 says, into a home folder
 * made for the check, starts it with its metrics on and waits for the machine's cdb, which the first metric starts: the
 * queues' reading, one minute after comando is up. Passes when comando is ready, that cdb holds the reading, and no log
 * line names a process that cannot be started; then ends both, by process id. A failure prints the logs and keeps the
 * folder.
 *
 * <p>Beside a running comando, whose cdb holds port 9000, the comando under test refuses to start a cdb. The check then
 * starts the package's cdb itself, with the package's own {@code java}, on free ports, and asks that one; comando's own
 * start of it stays unchecked, as the output says. With {@code CI} set, as on the runners, the refusal fails the check.
 *
 * <pre>
 *   java ci/StartCheck.java app/build/package/comando-1.0.0-macos-arm64.dmg
 *   xvfb-run --auto-servernum java ci/StartCheck.java app/build/package/comando-1.0.0-linux-x64.tar.gz
 * </pre>
 */
public final class StartCheck {

    /** Chosen, not measured: far past a count's milliseconds; a slower answer is asked for again. */
    private static final Duration ANSWER_WITHIN = Duration.ofSeconds(5);
    /** The one HTTP port comando gives the machine's cdb. */
    private static final int CDB_PORT = 9000;
    private static final Pattern CDB_STARTING = Pattern.compile("cdb starting \\[pid=(\\d+)");
    /** Past the 65 s cdb gives its own close. */
    private static final Duration CDB_STOPS_WITHIN = Duration.ofSeconds(75);
    /** The minute before the first reading, the 60 s comando gives cdb to start, and a slow runner's margin. */
    private static final Duration CDB_UP_WITHIN = Duration.ofSeconds(180);
    /** An installer's step copies some 200 MB: seconds, a runner's slow disk allowed for. */
    private static final Duration COMMAND_WITHIN = Duration.ofSeconds(120);
    private static final Pattern COUNT = Pattern.compile("\"dataset\"\\s*:\\s*\\[\\s*\\[\\s*([1-9]\\d*)\\s*]");
    /** Codex not being installed (error 2, no such file) is no failure: comando does without it. */
    private static final Pattern FAILED_START = Pattern.compile("cannot start|cannot have the machine's cdb"
            + "|Cannot run program(?! \"codex\":[^\\]]*error[:=] ?2\\b)|Failed to exec spawn helper");
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");
    /** What comando logs when another process answers on cdb's port. */
    private static final Pattern PORT_HELD = Pattern.compile("why=port \\d+ is held by a process that is not");
    private static final String PREFERENCES = "dev/marregui/comando-start-check";
    /** Far past the few seconds a start takes; its close is bounded by less. */
    private static final Duration READY_WITHIN = Duration.ofSeconds(60);

    private StartCheck() {
    }

    public static void main(final String[] args) throws IOException, InterruptedException {
        if (args.length != 1 || !Files.isRegularFile(Path.of(args[0]))) {
            System.err.println("usage: java ci/StartCheck.java <comando-*.dmg or comando-*.tar.gz>");
            System.exit(2);
        }
        // the real path: macOS's temporary folder is behind a link
        final Path home = Files.createTempDirectory("comando-start-check").toRealPath();
        boolean passed = false;
        try {
            check(Path.of(args[0]).toAbsolutePath(), home);
            passed = true;
        } catch (final IOException | IllegalStateException e) {
            System.out.println(log(home));
            final Path cdbLog = home.resolve(".comando-cdb/stdout.log");
            if (Files.isRegularFile(cdbLog)) {
                System.out.println(Files.readString(cdbLog, StandardCharsets.UTF_8));
            }
            System.out.println("start check failed: " + e.getMessage() + " [home=" + home + ']');
        }
        if (!passed) {
            System.exit(1);
        }
        try {
            delete(home);
        } catch (final IOException | UncheckedIOException e) {
            // a process killed a moment ago may still write there; the package has passed
            System.out.println("cannot delete the check's folder [home=" + home + ", cause=" + e + ']');
        }
        System.out.println("start check passed");
    }

    /** cdb's answer to {@code sql}, which counts something; empty while it has none, or counts nothing yet. */
    private static String ask(
            final HttpClient http,
            final Path home,
            final int port,
            final String sql) throws InterruptedException {
        try {
            final String secret = Files.readString(home.resolve(".comando-cdb/secret"), StandardCharsets.UTF_8).strip();
            final URI uri = URI.create("http://127.0.0.1:" + port + "/exec?query="
                    + URLEncoder.encode(sql, StandardCharsets.UTF_8).replace("+", "%20"));
            final HttpResponse<String> answer = http.send(HttpRequest.newBuilder(uri).timeout(ANSWER_WITHIN)
                    .header("Authorization", "Bearer " + secret).build(), HttpResponse.BodyHandlers.ofString());
            return answer.statusCode() == 200 && COUNT.matcher(answer.body()).find() ? answer.body() : "";
        } catch (final IOException _) {
            // not up yet: the caller asks again until its deadline
            return "";
        }
    }

    /** Waits until {@code sql} counts something on the cdb at {@code port}, and prints the answer. */
    private static void awaitAnswer(
            final Path home,
            final ProcessHandle cdb,
            final int port,
            final String sql) throws InterruptedException {
        final long deadlineNanos = System.nanoTime() + CDB_UP_WITHIN.toNanos();
        try (final HttpClient http = HttpClient.newHttpClient()) {
            while (deadlineNanos - System.nanoTime() > 0) {
                final String answer = ask(http, home, port, sql);
                if (!answer.isEmpty()) {
                    System.out.println("cdb answers [pid=" + cdb.pid() + ", port=" + port + ", sql=" + sql + "]: "
                            + answer.strip());
                    return;
                }
                if (!cdb.isAlive()) {
                    throw new IllegalStateException("cdb ended before it answered [pid=" + cdb.pid() + ']');
                }
                Thread.sleep(500);
            }
        }
        throw new IllegalStateException("cdb gave no answer [port=" + port + ", sql=" + sql + ", within="
                + CDB_UP_WITHIN + ']');
    }

    /** Waits for a line of comando's log with {@code wanted}; fails at once when comando ends or a start fails. */
    private static String awaitLine(
            final Path home,
            final Process comando,
            final Pattern wanted,
            final Duration within) throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime() + within.toNanos();
        while (deadlineNanos - System.nanoTime() > 0) {
            final boolean alive = comando.isAlive();
            requireNoFailedStart(home);
            for (final String line : log(home).lines().toList()) {
                if (wanted.matcher(line).find()) {
                    System.out.println(line);
                    return line;
                }
            }
            if (!alive) {
                throw new IllegalStateException("comando ended [exit=" + comando.exitValue() + ']');
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("comando did not log it in time [wanted=" + wanted + ", within=" + within
                + ']');
    }

    private static void check(final Path file, final Path home) throws IOException, InterruptedException {
        final Path launcher = MAC ? installOnMac(file, home) : installOnLinux(file, home);
        final Process comando = start(launcher, home);
        System.out.println("comando started [pid=" + comando.pid() + ", home=" + home + ']');
        try {
            awaitLine(home, comando, Pattern.compile("comando ready \\["), READY_WITHIN);
            final String line = awaitLine(home, comando,
                    Pattern.compile("cdb up \\[pid=|" + PORT_HELD.pattern()), CDB_UP_WITHIN);
            if (PORT_HELD.matcher(line).find()) {
                System.out.println("comando found cdb's port taken and started none: its own start of cdb is not"
                        + " checked here, only the package's cdb on the package's java, on free ports");
                checkOwnCdb(home);
            } else {
                final ProcessHandle cdb = startedCdb(home);
                if (cdb == null) {
                    throw new IllegalStateException("the cdb comando started is not the package's, or has ended");
                }
                awaitAnswer(home, cdb, CDB_PORT, "SELECT count() FROM comando_queue");
            }
            requireNoFailedStart(home);
        } finally {
            // comando first: while it runs, it starts its cdb again
            try {
                end(comando.toHandle(), READY_WITHIN);
            } finally {
                try {
                    final ProcessHandle cdb = startedCdb(home);
                    if (cdb != null) {
                        end(cdb, CDB_STOPS_WITHIN);
                    }
                } finally {
                    if (MAC) {
                        removePreferences();
                    }
                }
            }
        }
    }

    /** Runs the package's cdb with the package's {@code java} on free ports, much as comando does, and asks it. */
    private static void checkOwnCdb(final Path home) throws IOException, InterruptedException {
        final Path app = home.resolve(MAC ? "Applications/comando.app/Contents" : ".local/share/comando/lib");
        final Path java = app.resolve(MAC ? "runtime/Contents/Home/bin/java" : "runtime/bin/java");
        if (!Files.isExecutable(java)) {
            throw new IllegalStateException("the package's cdb cannot start: its runtime has no java [java=" + java
                    + ']');
        }
        final Path jar;
        try (final Stream<Path> jars = Files.list(app.resolve("app"))) {
            jar = jars.filter(p -> p.getFileName().toString().matches("cdb-.*\\.jar")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("the package has no cdb jar [app=" + app + ']'));
        }
        final Path folder = Files.createDirectories(home.resolve(".comando-cdb"));
        final int http;
        final int pg;
        try (final ServerSocket first = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                final ServerSocket second = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            http = first.getLocalPort();
            pg = second.getLocalPort();
        }
        final Process cdb = new ProcessBuilder(java.toString(), "--enable-native-access=ALL-UNNAMED", "-cp",
                jar.toString(), "dev.marregui.cdb.CdbServe", folder.resolve("cdb").toString(), String.valueOf(http),
                "--pg-port", String.valueOf(pg), "--bind", "127.0.0.1", "--auth-dir", folder.toString())
                .directory(folder.toFile()).redirectErrorStream(true)
                .redirectOutput(folder.resolve("stdout.log").toFile()).start();
        try {
            awaitAnswer(home, cdb.toHandle(), http, "SELECT 1");
        } finally {
            end(cdb.toHandle(), CDB_STOPS_WITHIN);
        }
    }

    private static void delete(final Path folder) throws IOException {
        final List<Path> all;
        try (final Stream<Path> files = Files.walk(folder)) {
            all = files.sorted(Comparator.reverseOrder()).toList();
        }
        for (final Path p : all) {
            Files.delete(p);
        }
    }

    /** Unmounts the disk image; one that stays mounted, as while a program reads it, says nothing of the package. */
    private static void detach(final String mount) throws InterruptedException {
        try {
            run("hdiutil", "detach", mount);
        } catch (final IOException | IllegalStateException e) {
            System.out.println("the disk image stays mounted [mount=" + mount + ", cause=" + e.getMessage() + ']');
        }
    }

    /** Ends {@code process} and those it started, forcibly past {@code within}. */
    private static void end(final ProcessHandle process, final Duration within) throws InterruptedException {
        final List<ProcessHandle> all = new ArrayList<>(process.descendants().toList());
        all.add(process);
        process.destroy();
        final long deadlineNanos = System.nanoTime() + within.toNanos();
        for (final ProcessHandle p : all.reversed()) {
            try {
                p.onExit().get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (final TimeoutException | ExecutionException _) {
                System.out.println("process did not end in time, killed [pid=" + p.pid() + ", within=" + within + ']');
                p.destroyForcibly();
            }
        }
        System.out.println("ended [pid=" + process.pid() + ']');
    }

    private static Path installOnLinux(final Path file, final Path home) throws IOException, InterruptedException {
        final Path share = Files.createDirectories(home.resolve(".local/share"));
        final Path launcher = Files.createDirectories(home.resolve(".local/bin")).resolve("comando");
        run("tar", "-xzf", file.toString(), "-C", share.toString());
        Files.writeString(launcher, "#!/bin/sh\nexec \"$HOME/.local/share/comando/bin/comando\" \"$@\"\n",
                StandardCharsets.UTF_8);
        run("chmod", "+x", launcher.toString());
        return launcher;
    }

    private static Path installOnMac(final Path file, final Path home) throws IOException, InterruptedException {
        final String attached = run("hdiutil", "attach", "-nobrowse", "-readonly", file.toString());
        final String mount = attached.lines().filter(l -> l.contains("/Volumes/"))
                .map(l -> l.substring(l.lastIndexOf('\t') + 1)).findFirst()
                .orElseThrow(() -> new IllegalStateException("the disk image did not mount [output=" + attached + ']'));
        final Path app = Files.createDirectories(home.resolve("Applications")).resolve("comando.app");
        try {
            run("ditto", mount + "/comando.app", app.toString());
        } finally {
            detach(mount);
        }
        run("chmod", "-R", "u+w", app.toString());
        run("xattr", "-dr", "com.apple.quarantine", app.toString());
        return app.resolve("Contents/MacOS/comando");
    }

    /** What comando logged and printed so far. */
    private static String log(final Path home) throws IOException {
        final StringBuilder text = new StringBuilder();
        for (final String name : List.of(".comando/logs/comando-0.log", "comando.out")) {
            final Path file = home.resolve(name);
            if (Files.isRegularFile(file)) {
                text.append(Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return text.toString();
    }

    /** macOS keeps preferences by user, not by home folder: the node made for the check goes. */
    private static void removePreferences() {
        try {
            if (Preferences.userRoot().nodeExists(PREFERENCES)) {
                Preferences.userRoot().node(PREFERENCES).removeNode();
                Preferences.userRoot().flush();
            }
        } catch (final BackingStoreException e) {
            System.out.println("cannot remove the check's preferences [node=" + PREFERENCES + ", cause=" + e + ']');
        }
    }

    /** Fails on a line about a process that cannot be started; a port taken is one only on a CI runner. */
    private static void requireNoFailedStart(final Path home) throws IOException {
        final boolean ci = System.getenv("CI") != null;
        for (final String line : log(home).lines().toList()) {
            if (FAILED_START.matcher(line).find() && (ci || !PORT_HELD.matcher(line).find())) {
                throw new IllegalStateException("a process cannot be started: " + line);
            }
        }
    }

    /** Runs an installer's command and returns its output; fails unless it exits 0 in time. */
    private static String run(final String... command) throws IOException, InterruptedException {
        final Path out = Files.createTempFile("comando-start-check", ".out");
        try {
            final Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile())
                    .start();
            final boolean ended = p.waitFor(COMMAND_WITHIN.toSeconds(), TimeUnit.SECONDS);
            if (!ended) {
                p.destroyForcibly();
            }
            final String output = Files.readString(out, StandardCharsets.UTF_8);
            if (!ended || p.exitValue() != 0) {
                throw new IllegalStateException("cannot install [command=" + String.join(" ", command) + ", output="
                        + output.strip() + ']');
            }
            return output;
        } finally {
            Files.delete(out);
        }
    }

    /**
     * Starts comando with {@code home} as the user's folder, off the screen, with nothing of this shell's environment
     * but its display: no Claude Code of this machine, whose place {@code true} takes, as runners have none.
     */
    private static Process start(final Path launcher, final Path home) throws IOException {
        final ProcessBuilder comando = new ProcessBuilder(launcher.toString()).directory(home.toFile())
                .redirectErrorStream(true).redirectOutput(home.resolve("comando.out").toFile());
        final Map<String, String> env = comando.environment();
        env.keySet().removeIf(k -> !List.of("DISPLAY", "XAUTHORITY", "LANG").contains(k));
        env.put("HOME", home.toString());
        env.put("PATH", "/usr/bin:/bin:/usr/sbin:/sbin");
        env.put("COMANDO_CLAUDE", "/usr/bin/true");
        // the packaged launcher takes no JVM options; macOS's JVM reads the user's folder from the account, not HOME
        env.put("JAVA_TOOL_OPTIONS", "-Duser.home=" + home + " -Dcomando.keychain=false -Dcomando.prefsNode="
                + PREFERENCES + " -Dcomando.offScreen=true -Dapple.awt.UIElement=true");
        return comando.start();
    }

    /** The cdb comando logged that it started, null when there is none alive that runs from {@code home}. */
    private static ProcessHandle startedCdb(final Path home) throws IOException {
        final Matcher starting = CDB_STARTING.matcher(log(home));
        ProcessHandle cdb = null;
        while (starting.find()) {
            cdb = ProcessHandle.of(Long.parseLong(starting.group(1)))
                    .filter(p -> p.info().command().filter(c -> c.startsWith(home.toString())).isPresent())
                    .orElse(null);
        }
        return cdb;
    }
}
