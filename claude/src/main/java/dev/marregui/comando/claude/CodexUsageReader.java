package dev.marregui.comando.claude;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.view.Clip;

/**
 * Reads the Codex plan's usage limits from the Codex CLI itself: {@code codex app-server} speaks JSON-RPC over stdio,
 * and {@code account/rateLimits/read} answers with the plan's windows (the 5-hour session window and the week on
 * Plus, the week alone on Pro), each with its share used and its reset time, the plan's type and the earned full
 * resets the account still has. The read sends no prompt and spends nothing; it takes about a second (measured on
 * codex-cli 0.163.0). Without Codex installed or signed in, the read says why and the status bar shows nothing.
 */
public final class CodexUsageReader {

    /** How long one read may take: a choice, well past the second or so a read needs. */
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final System.Logger LOG = System.getLogger(CodexUsageReader.class.getName());
    private static final int WEEK_MINUTES = 10_080;
    private static final int MONTH_MINUTES = 43_200;
    /** Worded as Claude Code words its resets, so the status bar reads both alike: "Oct 27 at 12:06". */
    private static final DateTimeFormatter RESETS = DateTimeFormatter.ofPattern("MMM d 'at' H:mm", Locale.ENGLISH);
    /**
     * The names Codex shows its Pro plans by ({@code KnownPlan::display_name} in {@code codex-rs/protocol}): the
     * answer carries only the type, and "prolite" is the plan its subscriber knows as Pro.
     */
    private static final Map<String, String> PLAN_NAMES =
            Map.of("prolite", "Pro", "pro", "Pro (More)", "promax", "Pro (Max)");
    private static final String REQUESTS = """
            {"id":1,"method":"initialize","params":{"clientInfo":{"name":"comando","version":"1"}}}
            {"method":"initialized"}
            {"id":2,"method":"account/rateLimits/read"}
            """;

    private CodexUsageReader() {
    }

    /** {@code COMANDO_CODEX}, else the Codex CLI where its installers put it, else {@code codex} on the PATH. */
    public static String findExecutable() {
        final String env = System.getenv("COMANDO_CODEX");
        if (env != null && !env.isBlank()) {
            return env;
        }
        final String home = System.getProperty("user.home");
        for (final String candidate : List.of(home + "/.local/bin/codex", "/opt/homebrew/bin/codex",
                "/usr/local/bin/codex")) {
            if (Files.isExecutable(Path.of(candidate))) {
                return candidate;
            }
        }
        return "codex";
    }

    /** Runs the read; blocks up to {@code timeout}. Call it off the EDT and the reducer. */
    static PlanUsage read(final String executable, final Duration timeout, final ZoneId zone) {
        Process p = null;
        try {
            p = new ProcessBuilder(executable, "app-server").redirectError(ProcessBuilder.Redirect.DISCARD).start();
            final OutputStream in = p.getOutputStream();
            try {
                in.write(REQUESTS.getBytes(StandardCharsets.UTF_8));
                in.flush();
            } catch (final IOException e) {
                // a server that exits at once can close its end before the requests are written (a broken pipe on
                // Linux): say how it exited, as when it exits after reading them
                if (p.waitFor(1, TimeUnit.SECONDS)) {
                    return exitedWithoutAnswering(p);
                }
                throw e;
            }
            try {
                final long deadlineNanos = System.nanoTime() + timeout.toNanos();
                final InputStream out = p.getInputStream();
                final ByteArrayOutputStream line = new ByteArrayOutputStream();
                final byte[] buf = new byte[8192];
                // polled, not a blocking read: a read blocked on the pipe would outlive the timeout
                while (deadlineNanos - System.nanoTime() > 0) {
                    final int ready = out.available();
                    if (ready == 0) {
                        if (!p.isAlive() && out.available() == 0) {
                            break;
                        }
                        Thread.sleep(20);
                        continue;
                    }
                    final int n = out.read(buf, 0, Math.min(ready, buf.length));
                    for (int i = 0; i < n; i++) {
                        if (buf[i] != '\n') {
                            line.write(buf[i]);
                            continue;
                        }
                        final String text = line.toString(StandardCharsets.UTF_8);
                        line.reset();
                        final PlanUsage u = answer(text, System.currentTimeMillis(), zone);
                        if (u != null) {
                            return u;
                        }
                    }
                }
            } finally {
                closeQuietly(in);
            }
            return p.isAlive()
                    ? PlanUsage.failed(PlanUsage.CODEX, "'codex app-server' did not answer within " + timeout.toMillis()
                    + " ms",
                    System.currentTimeMillis())
                    : exitedWithoutAnswering(p);
        } catch (final IOException e) {
            return PlanUsage.failed(PlanUsage.CODEX, "cannot run '" + executable + "': " + e.getMessage(),
                    System.currentTimeMillis());
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return PlanUsage.failed(PlanUsage.CODEX, "interrupted", System.currentTimeMillis());
        } finally {
            if (p != null) {
                stop(p);
            }
        }
    }

    /**
     * The read from one line of the server's output: the windows when it is the answer to the read, why there are
     * none when it is an error answer, and null for any other line.
     */
    static PlanUsage answer(final String line, final long readAtMillis, final ZoneId zone) {
        JsonNode msg;
        try {
            msg = Json.readTree(line.strip());
        } catch (final JsonException _) {
            return null;
        }
        if (msg == null || !msg.isObject() || msg.path("id").asInt(-1) != 2) {
            return null;
        }
        if (msg.has("error")) {
            final String why = msg.path("error").path("message").asString("");
            return PlanUsage.failed(PlanUsage.CODEX,
                    Clip.keepStart(why.isBlank() ? "the rate-limit read failed" : why, 200), readAtMillis);
        }
        JsonNode limits = msg.path("result").path("rateLimits");
        // the account's bucket: limit id absent or "codex"; a model bucket does not describe the session or the week
        if (!isAccount(limits)) {
            limits = msg.path("result").path("rateLimitsByLimitId").path("codex");
        }
        final List<PlanUsage.Window> windows = new ArrayList<>();
        for (final String position : List.of("primary", "secondary")) {
            final JsonNode w = limits.path(position);
            if (!w.path("usedPercent").isNumber()) {
                continue;
            }
            final long resetsAtSeconds = w.path("resetsAt").asLong(0);
            final boolean reset = resetsAtSeconds > 0 && resetsAtSeconds * 1000 <= readAtMillis;
            final int percent = reset ? 0 : Math.clamp(Math.round(w.path("usedPercent").asDouble(0)),
                    Integer.MIN_VALUE, Integer.MAX_VALUE);
            windows.add(new PlanUsage.Window(name(w.path("windowDurationMins").asInt(0)), percent,
                    resetsAtSeconds > 0 ? RESETS.format(Instant.ofEpochSecond(resetsAtSeconds).atZone(zone)) : ""));
        }
        if (windows.isEmpty()) {
            return PlanUsage.failed(PlanUsage.CODEX, "no rate limits in Codex's answer", readAtMillis);
        }
        final JsonNode available = msg.path("result").path("rateLimitResetCredits").path("availableCount");
        return new PlanUsage(PlanUsage.CODEX, windows, readAtMillis, "", planName(limits.path("planType").asString("")),
                available.isNumber() ? available.asInt(PlanUsage.UNKNOWN) : PlanUsage.UNKNOWN);
    }

    /**
     * The plan's name as Codex shows it: "Pro" for "prolite"; another type capitalised, its underscores as spaces
     * ("Plus", "Edu plus"); empty for none and for Codex's catch-all "unknown", which names no plan.
     */
    static String planName(final String type) {
        final String known = PLAN_NAMES.get(type);
        if (known != null) {
            return known;
        }
        if (type.isEmpty() || type.equals("unknown")) {
            return "";
        }
        return Character.toUpperCase(type.charAt(0)) + type.substring(1).replace('_', ' ');
    }

    private static PlanUsage exitedWithoutAnswering(final Process p) {
        return PlanUsage.failed(PlanUsage.CODEX, "'codex app-server' exited with code " + p.exitValue()
                + " without answering",
                System.currentTimeMillis());
    }

    /** Closes the server's input; a server that already exited makes the close fail, which changes nothing. */
    private static void closeQuietly(final OutputStream in) {
        try {
            in.close();
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "closing the 'codex app-server' input failed [cause=" + e.getMessage()
                    + ']');
        }
    }

    /**
     * Gives the server 1 s to exit on its closed input, then SIGTERM, then SIGKILL 2 s later, to it and to the
     * processes it started. Those are read while it lives (the JDK finds descendants by pid, and an ended process's pid
     * may be another's); a handle keeps its process's start time, so a later signal reaches no other.
     */
    private static void stop(final Process p) {
        List<ProcessHandle> children = List.of();
        try {
            if (!p.waitFor(1, TimeUnit.SECONDS)) {
                children = Processes.descendants(p.toHandle());
                children.forEach(ProcessHandle::destroy);
                p.destroy();
                if (!p.waitFor(2, TimeUnit.SECONDS)) {
                    children.forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                }
            }
        } catch (final InterruptedException _) {
            if (children.isEmpty()) {
                children = Processes.descendants(p.toHandle());
            }
            children.forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isAccount(final JsonNode limits) {
        final JsonNode id = limits.path("limitId");
        return limits.isObject() && (id.isMissingNode() || id.isNull() || id.asString("").equals("codex"));
    }

    /** "Session" for the 5-hour window, as Claude Code names its own; "Week"; "Month" on the monthly plans. */
    private static String name(final int minutes) {
        return minutes >= MONTH_MINUTES ? "Month" : minutes >= WEEK_MINUTES ? "Week" : "Session";
    }
}
