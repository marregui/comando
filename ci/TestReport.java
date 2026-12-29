import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the test tasks ran, per module and task, from the JUnit XML Gradle writes: tests, failures, errors and skips,
 * and the name of every test skipped. Printed, and appended to the job summary when {@code GITHUB_STEP_SUMMARY} names
 * one. Skips do not fail the step: the keychain test is opt-in, and the PostgreSQL test needs Docker, which macOS
 * runners lack; the list shows which ran where. A result file that cannot be read fails it, and so does a module with
 * tests that left no results, unless only {@code uiTest} ran: both are named. Given a task and the list of its shard's
 * classes, which {@code -PtestShard} and {@code -PuiShard} write, it asks for the results of each of those instead, and
 * fails without the list, which a build that stopped early did not write.
 *
 * <pre>
 *   java ci/TestReport.java [test build/unit-shard.txt | uiTest build/window-shard.txt]
 * </pre>
 */
public final class TestReport {

    private static final Pattern RESULTS = Pattern.compile("/build/test-results/(test|uiTest)/[^/]+\\.xml$");
    private static final Pattern SUITE = Pattern.compile(
            "<testsuite name=\"([^\"]*)\" tests=\"(\\d+)\" skipped=\"(\\d+)\" failures=\"(\\d+)\" errors=\"(\\d+)\"");
    private static final Pattern CASE =
            Pattern.compile("<testcase name=\"([^\"]*)\" classname=\"([^\"]*)\"[^>]*>\\s*<skipped");
    private static final Pattern INCLUDE = Pattern.compile("include\\(([^)]*)\\)");
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");

    public static void main(final String[] args) throws IOException {
        final Map<String, long[]> modules = new TreeMap<>();
        final List<String> skipped = new ArrayList<>();
        final List<String> unreadable = new ArrayList<>();
        final Path root = Path.of("");
        List<Path> reports;
        try (final Stream<Path> files = Files.walk(root, 6)) {
            reports = files.filter(p -> RESULTS.matcher("/" + p.toString().replace('\\', '/')).find()).sorted()
                    .toList();
        }
        for (final Path report : reports) {
            final String xml = read(report);
            final Matcher suite = SUITE.matcher(xml);
            // a file cut off while it was written has its totals but not its end
            if (!suite.find() || !xml.stripTrailing().endsWith("</testsuite>")) {
                unreadable.add(report.toString());
                continue;
            }
            final Path relative = root.toAbsolutePath().relativize(report.toAbsolutePath());
            final String task = relative.getName(3).toString();
            final String module = relative.getName(0) + (task.equals("test") ? "" : " (" + task + ")");
            final long[] counts = modules.computeIfAbsent(module, _ -> new long[4]);
            for (int i = 0; i < 4; i++) {
                counts[i] += Long.parseLong(suite.group(i + 2));
            }
            final Matcher c = CASE.matcher(xml);
            while (c.find()) {
                skipped.add(c.group(2) + " > " + c.group(1));
            }
        }
        final StringBuilder md = new StringBuilder("### Tests\n\n| Module | Tests | Skipped | Failures | Errors |\n"
                + "|---|---:|---:|---:|---:|\n");
        final long[] total = new long[4];
        for (final Map.Entry<String, long[]> e : modules.entrySet()) {
            final long[] v = e.getValue();
            md.append("| ").append(e.getKey()).append(" | ").append(v[0]).append(" | ").append(v[1]).append(" | ")
                    .append(v[2]).append(" | ").append(v[3]).append(" |\n");
            for (int i = 0; i < 4; i++) {
                total[i] += v[i];
            }
        }
        md.append("| **all** | **").append(total[0]).append("** | ").append(total[1]).append(" | ").append(total[2])
                .append(" | ").append(total[3]).append(" |\n");
        list(md, "Skipped", skipped);
        list(md, "Unreadable results", unreadable);
        final Path shard = args.length == 0 ? null : Path.of(args[1]);
        final boolean unlisted = shard != null && !Files.exists(shard);
        final List<String> missing = shard == null ? missing(reports)
                : unlisted ? List.of() : missing(reports, args[0], shard);
        list(md, shard == null ? "No results from these modules, which have tests"
                : "No results from these classes of the shard", missing);
        if (unlisted) {
            md.append("\nThe list of the shard's classes, `").append(shard).append("`, was not written.\n");
        }
        System.out.print(md);
        final String summary = System.getenv("GITHUB_STEP_SUMMARY");
        if (summary != null && !summary.isEmpty()) {
            Files.writeString(Path.of(summary), md + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        }
        if (modules.isEmpty()) {
            System.out.println("no test results found under */build/test-results/{test,uiTest}/");
            System.exit(1);
        }
        if (!unreadable.isEmpty() || !missing.isEmpty() || unlisted) {
            System.exit(1);
        }
    }

    /** The text of {@code report}, empty when it is not UTF-8: a file the JVM left half written. */
    private static String read(final Path report) throws IOException {
        try {
            return Files.readString(report, StandardCharsets.UTF_8);
        } catch (final CharacterCodingException _) {
            return "";
        }
    }

    /** The modules of the build with tests of which {@code reports} holds no {@code test} result; none if none ran. */
    private static List<String> missing(final List<Path> reports) throws IOException {
        final List<String> ran = reports.stream().filter(p -> p.getName(3).toString().equals("test"))
                .map(p -> p.getName(0).toString()).distinct().toList();
        final List<String> missing = new ArrayList<>();
        if (ran.isEmpty()) {
            return missing;
        }
        final String settings = Files.readString(Path.of("settings.gradle.kts"), StandardCharsets.UTF_8);
        final Matcher include = INCLUDE.matcher(settings);
        while (include.find()) {
            final Matcher module = QUOTED.matcher(include.group(1));
            while (module.find()) {
                final String name = module.group(1);
                if (Files.isDirectory(Path.of(name, "src", "test", "java")) && !ran.contains(name)) {
                    missing.add(name);
                }
            }
        }
        return missing;
    }

    /** The classes in {@code shard}, a {@code module/path/of/Class} a line, without a {@code task} result. */
    private static List<String> missing(
            final List<Path> reports,
            final String task,
            final Path shard
    ) throws IOException {
        final Set<String> ran = reports.stream().filter(p -> p.getName(3).toString().equals(task))
                .map(p -> p.getName(0) + "/" + p.getFileName()).collect(Collectors.toSet());
        final List<String> missing = new ArrayList<>();
        for (final String type : Files.readAllLines(shard, StandardCharsets.UTF_8)) {
            final int module = type.indexOf('/');
            if (!ran.contains(type.substring(0, module) + "/TEST-" + type.substring(module + 1).replace('/', '.')
                    + ".xml")) {
                missing.add(type);
            }
        }
        return missing;
    }

    private static void list(final StringBuilder md, final String title, final List<String> items) {
        if (!items.isEmpty()) {
            md.append('\n').append(title).append(":\n\n");
            for (final String item : items) {
                md.append("- `").append(item).append("`\n");
            }
        }
    }

    private TestReport() {
    }
}
