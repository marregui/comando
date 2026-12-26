package dev.marregui.comando.claude;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.KitJob;
import dev.marregui.comando.core.model.KitJobs;

import static org.assertj.core.api.Assertions.assertThat;

/// [KitJobsCli]: the kit's jobs through the root's `install/kit.py`, here a stand-in that records what it was asked.
///
/// - `jobs --json` is read into [KitJobs], a daily job's empty day list as all seven days, an unknown load as null
/// - the list handed to `jobs set` is the manifest's form, defaults left out, and reaches the program's standard input
/// - `job run` names the job, and every call names the root
/// - a missing `kit.py`, a failing one and one that prints no list each give a [KitJobs] with the reason
@DisabledOnOs(OS.WINDOWS)
class KitJobsCliTest {

    static final String REPORT = """
            {"root": "/r", "platform": "macos", "scheduler": "launchd", "jobs": [
              {"name": "transcript-sweep", "description": "Old transcripts to the Trash", "schedule": {"daily": \
            "07:15"},
               "days": [], "time": "07:15", "command": ["bin/transcript-sweep"], "env": {}, "log": \
            ".transcript-sweep/log",
               "logPath": "/r/.transcript-sweep/log", "enabled": true, "installed": true, "current": true, "loaded": \
            true,
               "running": false, "pid": null, "last": {"start": "2026-10-28T19:49:59+01:00", "end": \
            "2026-10-28T19:49:59+01:00", "exit": 0},
               "next": "2026-10-29T07:15+01:00", "files": []},
              {"name": "daily-brief", "description": "", "schedule": {"weekly": "MON-FRI 10:15"},
               "days": ["MON", "TUE", "WED", "THU", "FRI"], "time": "10:15", "command": ["bin/daily-brief", "--x"],
               "env": {"T": "{scheduler}"}, "log": "", "logPath": "/r/.kit-jobs/daily-brief.log", "enabled": false,
               "installed": false, "current": false, "loaded": null, "running": false, "pid": null, "last": null,
               "next": null, "files": []}
            ]}
            """;

    /// [KitJobsCli#read] asks `jobs --json --root <root>` and maps every field: days, time, command, env, log, the
    /// scheduler's facts, the last run and the next; a daily job's empty day list is all seven days.
    @Test
    void theReportIsReadIntoTheJobs(@TempDir final Path root) throws IOException {
        final Path install = fake(root, REPORT, 0);
        final KitJobs jobs = new KitJobsCli(root).read();
        assertThat(Files.readString(install.resolve("argv.txt")).lines())
                .containsExactly("jobs", "--json", "--root", root.toString());
        assertThat(jobs.read()).isTrue();
        assertThat(jobs.error()).isEmpty();
        final KitJobs.Entry sweep = jobs.jobs().getFirst();
        assertThat(sweep.job().daily()).isTrue();
        assertThat(sweep.job().when()).isEqualTo("daily 07:15");
        assertThat(sweep.job().log()).isEqualTo(".transcript-sweep/log");
        assertThat(sweep.installed() && sweep.current() && Boolean.TRUE.equals(sweep.loaded())).isTrue();
        assertThat(sweep.lastExit()).isZero();
        assertThat(sweep.next()).isEqualTo("2026-10-29T07:15+01:00");
        final KitJobs.Entry brief = jobs.jobs().get(1);
        assertThat(brief.job().when()).isEqualTo("MON-FRI 10:15");
        assertThat(brief.job().command()).containsExactly("bin/daily-brief", "--x");
        assertThat(brief.job().env()).isEqualTo(Map.of("T", "{scheduler}"));
        assertThat(brief.job().enabled()).isFalse();
        assertThat(brief.loaded()).as("not known").isNull();
        assertThat(brief.lastExit()).isNull();
        assertThat(brief.next()).isEmpty();
        assertThat(brief.logPath()).isEqualTo("/r/.kit-jobs/daily-brief.log");
    }

    /// [KitJobsCli#save] hands `jobs set` the manifest's form on standard input: the schedule as `daily` or `weekly`,
    /// the time padded, an empty description, environment and log left out, `enabled` only when false; the answer's
    /// exit code and words come back.
    @Test
    void theListIsHandedOverInTheManifestsForm(@TempDir final Path root) throws IOException {
        final Path install = fake(root, "manifest: 2 job(s)\n", 1);
        final List<KitJob> jobs = List.of(
                new KitJob("a", "", KitJob.WEEKDAYS, "7:15", List.of("bin/a"), Map.of(), "", true),
                new KitJob("b", "Brief", List.of("MON", "TUE", "WED", "THU", "FRI"), "10:15", List.of("bin/b", "--x"),
                        Map.of("T", "{scheduler}"), "logs/b.log", false));
        final KitJobsCli.Result r = new KitJobsCli(root).save(jobs);
        assertThat(r.exit()).isEqualTo(1);
        assertThat(r.text()).contains("manifest: 2 job(s)").contains("said on stderr");
        assertThat(Files.readString(install.resolve("argv.txt")).lines())
                .containsExactly("jobs", "set", "--root", root.toString());
        final JsonNode sent = Json.readTree(Files.readString(install.resolve("stdin.txt")));
        assertThat(sent.get(0).toString())
                .isEqualTo("{\"name\":\"a\",\"schedule\":{\"daily\":\"07:15\"},\"command\":[\"bin/a\"]}");
        assertThat(sent.get(1).toString())
                .isEqualTo("{\"name\":\"b\",\"description\":\"Brief\",\"schedule\":{\"weekly\":\"MON-FRI 10:15\"},"
                + "\"command\":[\"bin/b\",\"--x\"],\"env\":{\"T\":\"{scheduler}\"},\"log\":\"logs/b.log\","
                + "\"enabled\":false}");
    }

    /// A service, `"schedule": {"service": "always"}`, reads as a service and is handed back to `jobs set` as one.
    @Test
    void aServiceIsReadAndHandedBackAsAService(@TempDir final Path root) throws IOException {
        fake(root, """
                {"root": "/r", "platform": "macos", "scheduler": "launchd", "jobs": [
                  {"name": "cdb-serve", "description": "", "schedule": {"service": "always"}, "days": [], "time": "",
                   "command": ["tools/cdb-serve/cdb-serve", "run"], "env": {}, "log": "",
                   "logPath": "/r/.kit-jobs/cdb-serve.log",
                   "enabled": true, "installed": true, "current": true, "loaded": true, "running": true, "pid": 7,
                   "last": null, "next": null, "files": []}
                ]}
                """, 0);
        final KitJob service = new KitJobsCli(root).read().jobs().getFirst().job();
        assertThat(service.service()).isTrue();
        assertThat(service.when()).isEqualTo("service");
        final JsonNode sent = KitJobsCli.manifestJobs(List.of(service)).get(0);
        assertThat(sent.path("schedule").path("service").asString("")).isEqualTo("always");
        assertThat(sent.path("schedule").has("daily") || sent.path("schedule").has("weekly")).isFalse();
    }

    /// `"awake": true` from `jobs --json` is read and handed back to `jobs set`, so a save keeps the Mac awake for the
    /// job; a job without it is handed back without the key.
    @Test
    void awakeIsReadAndHandedBack(@TempDir final Path root) throws IOException {
        fake(root, """
                {"root": "/r", "platform": "macos", "scheduler": "launchd", "jobs": [
                  {"name": "dream", "description": "", "schedule": {"daily": "02:00"}, "days": [], "time": "02:00",
                   "command": ["tools/dream/dream"], "env": {}, "log": "", "logPath": "/r/.kit-jobs/dream.log",
                   "enabled": true, "awake": true, "installed": true, "current": true, "loaded": true,
                   "running": false, "pid": null, "last": null, "next": "2026-11-16T02:00+01:00", "files": []}
                ]}
                """, 0);
        final KitJob dream = new KitJobsCli(root).read().jobs().getFirst().job();
        assertThat(dream.awake()).isTrue();
        assertThat(KitJobsCli.manifestJobs(List.of(dream)).get(0).path("awake").asBoolean(false)).isTrue();
        final KitJob asleep = new KitJob("a", "", KitJob.WEEKDAYS, "07:15", List.of("bin/a"), Map.of(), "", true);
        assertThat(KitJobsCli.manifestJobs(List.of(asleep)).get(0).has("awake")).isFalse();
    }

    /// [KitJobsCli#run] asks `job run <name>` and returns its answer.
    @Test
    void runNamesTheJob(@TempDir final Path root) throws IOException {
        final Path install = fake(root, "job a: started (launchd)\n", 0);
        final KitJobsCli.Result r = new KitJobsCli(root).run("a");
        assertThat(r.exit()).isZero();
        assertThat(r.text()).isEqualTo("job a: started (launchd)");
        assertThat(Files.readString(install.resolve("argv.txt")).lines())
                .containsExactly("job", "run", "a", "--root", root.toString());
    }

    /// A root with no `install/kit.py` whose manifest lists jobs, a `kit.py` that fails and one that prints no list
    /// each read as no jobs with the reason: the row then says they cannot be read. A kit with neither the tool nor a
    /// job has nothing to read and nothing wrong.
    @Test
    void whatCannotBeReadSaysWhy(@TempDir final Path root) throws IOException {
        assertThat(new KitJobsCli(root).read()).as("no manifest, no tool").isEqualTo(KitJobs.NONE);
        Files.writeString(root.resolve("comando-kit.json"), "{\"kit\": 1, \"name\": \"k\"}");
        assertThat(new KitJobsCli(root).read()).as("a manifest without jobs").isEqualTo(KitJobs.NONE);
        Files.writeString(root.resolve("comando-kit.json"),
                "{\"kit\": 1, \"name\": \"k\", \"jobs\": [{\"name\": \"a\", "
                + "\"schedule\": {\"daily\": \"07:00\"}, \"command\": [\"bin/a\"]}]}");
        assertThat(new KitJobsCli(root).read().error()).contains("no install/kit.py");
        fake(root, "", 2);
        assertThat(new KitJobsCli(root).read().error()).isEqualTo("said on stderr");
        fake(root, "{\"nothing\": 1}", 0);
        assertThat(new KitJobsCli(root).read().error()).contains("gave no jobs");
        assertThat(new KitJobsCli(root, List.of("no-such-python-here")).read().error()).isNotEmpty();
    }

    /** A stand-in {@code kit.py}: writes its arguments and input beside it, prints {@code out}, exits {@code code}. */
    private static Path fake(final Path root, final String out, final int code) throws IOException {
        final Path install = Files.createDirectories(root.resolve("install"));
        Files.writeString(install.resolve("report.json"), out);
        final Path script = install.resolve("kit.py");
        Files.writeString(script, """
                import sys, pathlib
                here = pathlib.Path(__file__).parent
                (here / "argv.txt").write_text("\\n".join(sys.argv[1:]))
                (here / "stdin.txt").write_text(sys.stdin.read())
                sys.stdout.write((here / "report.json").read_text())
                sys.stderr.write("said on stderr\\n" if %d else "")
                sys.exit(%d)
                """.formatted(code, code));
        return install;
    }
}
