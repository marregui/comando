package dev.marregui.comando.app;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The logging rule (`docs/development.md`'s Apply section, part 11; G-5.3 and G-6.5), checked on the source trees of
/// every module's `src/main/java`. A log call is `LOG.log(`, `log.log(`, `logger.log(` or `LOGGER.log(`, or any
/// `.log(` whose first argument is a `Level` constant (`System.getLogger(...).log(Level.DEBUG, ...)`); its message is
/// its second argument, a supplier's `() ->` dropped. The message is split at its top-level `+` into operands, read
/// left to right with the depth of the `[` and `]` its string and char literals hold.
/// - `shape`: an operand that is not a literal (a variable, a call, `e.getMessage()`) at depth 0, a `{0}` placeholder
///   at depth 0, or a `%s`-style specifier at depth 0 in a literal passed to `formatted` or `String.format`. A
///   message that is one non-literal operand (`text`, `e.toString()`) is not read: it may be a message built
///   elsewhere; nor is a leading non-literal operand (`what + " again [n=" + n + ']'`): it is the verb phrase,
///   built elsewhere. A parenthesised choice between two literals counts as text. Inside a top-level `[...]`, read
///   as pairs split at its `,`, a value (a non-literal operand, a `{0}` placeholder or a specifier) in a pair with
///   no `key=` before it is reported, alone or beside keyed pairs (`"opened [" + path + "]"`,
///   `"opened [" + path + ", n=" + n + ']'`); a non-literal operand followed by a literal that opens with `=` is a
///   key held in a constant (`"[" + ENV + '=' + value + ']'`). So is a tail that holds a `key=` or a value before
///   any text (`"[file=" + path + "] opened"`). A tail of plain text (`"[cdb] started"`) is not read.
/// - `ascii`: a literal of the message holds a character outside ASCII.
/// - `cause`: a call at `WARNING`, `ERROR` or `SEVERE` inside a `catch` block whose parameter is named (not `_`)
///   neither passes the caught exception in an argument after the message (`e`, `e.getCause()`) nor carries it as a
///   value inside `[...]` (`[cause=" + e.getMessage() + "]`), nor says in its text before the tail that the
///   condition is handled, by one of the words `dropped`, `ignored`, `skipped`, `kept`, `closed`, `retrying`,
///   `trying again`, `falls back`, `fall back` or `instead` (`store closed, write dropped`): a handled
///   condition logs its message only. The innermost `catch` is read; a call whose level is not a constant is not.
///
/// Blind spots: a message built in a local or a helper, a value inside a leading phrase, a logger under another name,
/// a level held in a variable, and a failure whose text uses one of the handled words; a tail value that holds
/// `key=value` pairs built elsewhere (`"[" + context + ", times=" + n + ']'`) is reported, as the text cannot show
/// its keys, and so is a list written across literals (`"[names=" + a + ", " + b + ']'`), its `,` read as a new
/// pair. Every site that broke a check when the test was written, or when a check was made stricter, is in
/// `logging-baseline.txt`, one `path:check:message` line each, the message's whitespace collapsed and no line
/// number, so an edit elsewhere in the file does not move it. A new site fails its check, and so does a baseline line
/// no site matches any more: a fixed site leaves the baseline in the same change.
class LoggingRulesTest {

    private static final String BASELINE = "logging-baseline.txt";
    private static final String BASELINE_SOURCE = "app/src/test/resources/dev/marregui/comando/app/" + BASELINE;
    private static final Set<String> LOGGERS = Set.of("LOG", "log", "logger", "LOGGER");
    private static final Pattern LOUD = Pattern.compile("(?:^|\\.)(?:WARNING|ERROR|SEVERE)$");
    private static final Pattern LEVEL_CONSTANT = Pattern.compile(
            "(?:System\\.Logger\\.|java\\.util\\.logging\\.)?Level\\.[A-Z]+");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\d+}");
    private static final Pattern SPECIFIER = Pattern.compile("%[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z]");
    private static final Pattern HANDLED = Pattern.compile(
            "(?<!\\w)(?:dropped|ignored|skipped|kept|closed|retrying|trying again|falls? back|instead)(?!\\w)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final char DASH = (char) 0x2014;

    /// No log message carries a value outside its `[...]` tail, beyond the sites the baseline holds.
    @Test
    void everyLogMessageCarriesItsValuesInBrackets() throws IOException {
        assertMatchesBaseline("shape", "put each value inside the message's tail as `[key=value, key=value]`");
    }

    /// No log message holds a character outside ASCII, beyond the sites the baseline holds.
    @Test
    void everyLogMessageIsAscii() throws IOException {
        assertMatchesBaseline("ascii", "write the message in ASCII");
    }

    /// No warning or error logged in a `catch` block drops the caught exception, beyond the sites the baseline holds.
    @Test
    void everyFailureLoggedInACatchKeepsItsException() throws IOException {
        assertMatchesBaseline("cause", "pass the exception as the last argument, or carry a handled condition's "
                + "message as `[cause=...]`");
    }

    /// The checks read the shapes the class comment names: a bracketed tail, a plain message, a leading phrase, a
    /// passed or bracketed exception, a handled condition and a choice of two literals pass; a value outside the tail,
    /// a placeholder, a format specifier, a non-ASCII literal and a dropped exception are each reported once, under
    /// their check.
    @Test
    void theChecksTellAShapedMessageFromAnUnshapedOne() throws IOException {
        final String source = String.join("\n",
                "class Sample {",
                "    void run(final Path path, final int n) {",
                "        LOG.log(Level.INFO, \"opened [file=\" + path + \", n=\" + n + ']');",
                "        LOG.log(Level.INFO, \"store closed, write dropped\"); // \"cannot open \" + path",
                "        LOG.log(Level.INFO, \"closed \" + (n > 0 ? \"cleanly\" : \"early\"));",
                "        LOG.log(Level.INFO, () -> \"read [rows=\" + n + \"]\");",
                "        System.getLogger(\"x\").log(System.Logger.Level.DEBUG, \"cannot open \" + path);",
                "        LOG.log(Level.INFO, \"failed for {0}\", path);",
                "        LOG.log(Level.INFO, \"failed for %s\".formatted(path));",
                "        LOG.log(Level.INFO, \"read [file=%s]\".formatted(path));",
                "        LOG.log(Level.INFO, String.format(Locale.ROOT, \"failed for %s\", path));",
                "        LOG.log(Level.INFO, \"read \\u2014 done\");",
                "        LOG.log(Level.INFO, \"read " + DASH + " done\");",
                "        LOG.log(Level.INFO, text);",
                "        LOG.log(Level.INFO, what + \" again [n=\" + n + ']');",
                "        try {",
                "            open(path);",
                "        } catch (final IOException e) {",
                "            LOG.log(Level.WARNING, \"cannot open [file=\" + path + ']', e);",
                "            LOG.log(Level.WARNING, \"cannot open, kept [file=\" + path + \", cause=\"",
                "                    + e.getMessage() + ']');",
                "            LOG.log(Level.WARNING, \"cannot open, dropped [file=\" + path + ']');",
                "            LOG.log(Level.ERROR, \"cannot open [file=\" + path + ']');",
                "            LOG.log(Level.WARNING, \"cannot open\", e.getMessage());",
                "            LOG.log(Level.DEBUG, \"cannot open [file=\" + path + ']');",
                "        } catch (final RuntimeException _) {",
                "            LOG.log(Level.ERROR, \"cannot open\");",
                "        }",
                "    }",
                "}");
        final List<Site> sites = sites("Sample.java", source);
        assertThat(sites).extracting(Site::key).containsExactly(
                "Sample.java:shape:\"cannot open \" + path",
                "Sample.java:shape:\"failed for {0}\"",
                "Sample.java:shape:\"failed for %s\".formatted(path)",
                "Sample.java:shape:String.format(Locale.ROOT, \"failed for %s\", path)",
                "Sample.java:ascii:\"read \\u2014 done\"",
                "Sample.java:ascii:\"read " + DASH + " done\"",
                "Sample.java:cause:\"cannot open [file=\" + path + ']'",
                "Sample.java:cause:\"cannot open\"");
        assertThat(sites).extracting(Site::line).containsExactly(7, 8, 9, 11, 12, 13, 23, 24);
    }

    /// A value with no key of its own, in a concatenation or a format, alone in its tail or beside keyed pairs, and a
    /// tail placed before the text are each reported under `shape`; a keyed tail after the text, one key's value built
    /// from two parts, a key held in a constant and a tail of plain text pass.
    @Test
    void theShapeCheckReadsTheKeysAndThePlaceOfTheTail() throws IOException {
        final String source = String.join("\n",
                "class Sample {",
                "    void run(final Path path, final String name, final int n) {",
                "        LOG.log(Level.INFO, \"opened [\" + path + \"]\");",
                "        LOG.log(Level.INFO, \"[file=\" + path + \"] opened\");",
                "        LOG.log(Level.INFO, \"opened [%s]\".formatted(path));",
                "        LOG.log(Level.INFO, \"[file=%s] opened\".formatted(path));",
                "        LOG.log(Level.INFO, \"opened [file=\" + path + \", \" + name + ']');",
                "        LOG.log(Level.INFO, \"opened [\" + path + \", n=\" + n + \"]\");",
                "        LOG.log(Level.INFO, \"opened [%s, n=%d]\".formatted(path, n));",
                "        LOG.log(Level.INFO, \"opened [file=\" + path + \"/\" + name + ']');",
                "        LOG.log(Level.INFO, \"[cdb] started\");",
                "        LOG.log(Level.INFO, \"opened [file=%s, name=%s]\".formatted(path, name));",
                "        LOG.log(Level.INFO, \"opened [\" + NAME + '=' + path + ']');",
                "    }",
                "}");
        final List<Site> sites = sites("Sample.java", source);
        assertThat(sites).extracting(Site::key).containsExactly(
                "Sample.java:shape:\"opened [\" + path + \"]\"",
                "Sample.java:shape:\"[file=\" + path + \"] opened\"",
                "Sample.java:shape:\"opened [%s]\".formatted(path)",
                "Sample.java:shape:\"[file=%s] opened\".formatted(path)",
                "Sample.java:shape:\"opened [file=\" + path + \", \" + name + ']'",
                "Sample.java:shape:\"opened [\" + path + \", n=\" + n + \"]\"",
                "Sample.java:shape:\"opened [%s, n=%d]\".formatted(path, n)");
        assertThat(sites).extracting(Site::line).containsExactly(3, 4, 5, 6, 7, 8, 9);
    }

    /// Literals are read as javac reads them: a text block that holds an escaped `"""` ends at its own delimiter, so
    /// the calls below it are still checked.
    @Test
    void aCallBelowATextBlockWithEscapedQuotesIsChecked() throws IOException {
        final String source = String.join("\n",
                "class Sample {",
                "    static final String TEXT = \"\"\"",
                "            a \\\"\"\" b",
                "            \"\"\";",
                "    void run(final Path path) {",
                "        LOG.log(Level.INFO, \"cannot open \" + path);",
                "    }",
                "}");
        assertThat(sites("Sample.java", source)).extracting(Site::key)
                .containsExactly("Sample.java:shape:\"cannot open \" + path");
    }

    private static void assertMatchesBaseline(final String check, final String fix) throws IOException {
        final List<Site> found = new ArrayList<>();
        for (final Site site : mainSites()) {
            if (site.check().equals(check)) {
                found.add(site);
            }
        }
        final Map<String, Integer> expected = new TreeMap<>();
        for (final String line : baseline()) {
            if (line.split(":", 3)[1].equals(check)) {
                expected.merge(line, 1, Integer::sum);
            }
        }
        final List<String> fresh = new ArrayList<>();
        for (final Site site : found) {
            final Integer left = expected.get(site.key());
            if (left == null) {
                fresh.add(site.rel() + ":" + site.line() + ": " + site.message() + " -- " + fix + "; baseline line: "
                        + site.key());
            } else if (left == 1) {
                expected.remove(site.key());
            } else {
                expected.put(site.key(), left - 1);
            }
        }
        final List<String> stale = new ArrayList<>();
        expected.forEach((line, times) -> {
            for (int i = 0; i < times; i++) {
                stale.add(line + " -- no site matches it any more; remove the line from " + BASELINE_SOURCE);
            }
        });
        assertThat(fresh).withFailMessage("%d new log calls break the %s check, not in %s:%n%s", fresh.size(), check,
                BASELINE_SOURCE, String.join(System.lineSeparator(), fresh)).isEmpty();
        assertThat(stale).withFailMessage("%d stale lines of the %s check in the baseline:%n%s", stale.size(), check,
                String.join(System.lineSeparator(), stale)).isEmpty();
    }

    private static List<String> baseline() throws IOException {
        try (final InputStream in = LoggingRulesTest.class.getResourceAsStream(BASELINE)) {
            assertThat(in).as(BASELINE_SOURCE).isNotNull();
            final List<String> lines = new ArrayList<>();
            for (final String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    final String[] parts = line.split(":", 3);
                    assertThat(parts.length == 3 && List.of("shape", "ascii", "cause").contains(parts[1]))
                            .as("a baseline line is path:shape|ascii|cause:message, in %s: %s", BASELINE_SOURCE, line)
                            .isTrue();
                    lines.add(line);
                }
            }
            return lines;
        }
    }

    private static List<Site> mainSites() throws IOException {
        final List<Path> files = JavaSources.files("src/main/java");
        assertThat(files).as("this module's own sources, read from the repository's root")
                .contains(Path.of("app/src/main/java/dev/marregui/comando/app/App.java"));
        final List<Site> sites = new ArrayList<>();
        for (final JavaSources.Unit unit : JavaSources.parse(files)) {
            sites.addAll(sites(unit));
        }
        return sites;
    }

    private static List<Site> sites(final String rel, final String text) throws IOException {
        return sites(JavaSources.parse(rel, text));
    }

    /// The breaches of every check in one source, in the order of their calls.
    private static List<Site> sites(final JavaSources.Unit unit) {
        final CallScanner scanner = new CallScanner(unit);
        scanner.scan(unit.tree(), null);
        return scanner.sites;
    }

    private static boolean isLogCall(final MethodInvocationTree call) {
        if (!(call.getMethodSelect() instanceof MemberSelectTree select) || !select.getIdentifier().contentEquals("log")
                || call.getArguments().size() < 2) {
            return false;
        }
        final String receiver = switch (select.getExpression()) {
            case IdentifierTree i -> i.getName().toString();
            case MemberSelectTree m -> m.getIdentifier().toString();
            default -> "";
        };
        return LOGGERS.contains(receiver) || isLevel(call.getArguments().getFirst());
    }

    private static boolean isLevel(final Tree argument) {
        return LEVEL_CONSTANT.matcher(argument.toString()).matches();
    }

    /// The message of a log call: its second argument, or what a supplier there returns.
    private static Tree message(final MethodInvocationTree call) {
        final Tree argument = call.getArguments().get(1);
        return argument instanceof LambdaExpressionTree l && l.getParameters().isEmpty() ? l.getBody() : argument;
    }

    /// The operands of `message`, split at its top-level `+`, left to right.
    private static List<Operand> operands(final Tree message) {
        final List<Operand> operands = new ArrayList<>();
        Tree left = message;
        while (left instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
            operands.addFirst(Operand.of(b.getRightOperand()));
            left = b.getLeftOperand();
        }
        operands.addFirst(Operand.of(left));
        return operands;
    }

    private static boolean isAscii(final Tree message) {
        return !holds(message, t -> t instanceof LiteralTree l && l.getValue() != null
                && l.getValue().toString().chars().anyMatch(c -> c > 127));
    }

    private static boolean keepsCause(final MethodInvocationTree call, final List<Operand> operands,
            final String name) {
        // the thrown overload, log(level, message, thrown): the exception itself, not a part of it such as its
        // message, which a message without a placeholder never prints
        if (call.getArguments().stream().skip(2).anyMatch(a -> isName(a, name))) {
            return true;
        }
        final StringBuilder before = new StringBuilder();
        int depth = 0;
        for (final Operand operand : operands) {
            if (operand.content() == null) {
                if (depth > 0 && holds(operand.tree(), t -> isName(t, name))) {
                    return true;
                }
                continue;
            }
            for (final char c : operand.content().toCharArray()) {
                if (c == '[') {
                    depth++;
                } else if (c == ']') {
                    depth = Math.max(0, depth - 1);
                } else if (depth == 0) {
                    before.append(c);
                }
            }
        }
        return HANDLED.matcher(before).find();
    }

    private static boolean isName(final Tree tree, final String name) {
        return tree instanceof IdentifierTree i && i.getName().contentEquals(name);
    }

    /// Whether `tree` or a part of it passes `test`.
    private static boolean holds(final Tree tree, final Predicate<Tree> test) {
        return new TreeScanner<Boolean, Void>() {
            @Override
            public Boolean scan(final Tree node, final Void p) {
                return node != null && (test.test(node) || Boolean.TRUE.equals(super.scan(node, p)));
            }

            @Override
            public Boolean reduce(final Boolean a, final Boolean b) {
                return Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b);
            }
        }.scan(tree, null);
    }

    /// A log call that breaks `check`, at `line` of the file at `rel`.
    private record Site(String rel, int line, String check, String message) {

        String key() {
            return rel + ":" + check + ":" + message;
        }
    }

    /// One operand of a message: `content` holds the characters of a literal, or of the literal passed to `formatted`
    /// or `String.format` (`formats`), and is `null` for any other operand.
    private record Operand(Tree tree, String content, boolean formats) {

        static Operand of(final Tree tree) {
            if (tree instanceof MethodInvocationTree call
                    && call.getMethodSelect() instanceof MemberSelectTree select) {
                final String format = format(select, call.getArguments());
                return new Operand(tree, format, format != null);
            }
            return new Operand(tree, literal(tree), false);
        }

        /// A parenthesised choice between literals: `(n > 0 ? "cleanly" : "early")`.
        boolean isChoice() {
            return tree instanceof ParenthesizedTree p && p.getExpression() instanceof ConditionalExpressionTree c
                    && choosesText(c);
        }

        private static String format(final MemberSelectTree select, final List<? extends Tree> args) {
            if (select.getIdentifier().contentEquals("formatted")) {
                return literal(select.getExpression());
            }
            if (!select.getIdentifier().contentEquals("format") || !isName(select.getExpression(), "String")
                    || args.isEmpty()) {
                return null;
            }
            // String.format(Locale, format, args...) puts the format second
            final String first = literal(args.getFirst());
            return first != null || args.size() == 1 ? first : literal(args.get(1));
        }

        private static String literal(final Tree tree) {
            return tree instanceof LiteralTree l
                    && (l.getValue() instanceof String || l.getValue() instanceof Character)
                    ? l.getValue().toString()
                    : null;
        }

        private static boolean choosesText(final ConditionalExpressionTree choice) {
            return literal(choice.getTrueExpression()) != null && (literal(choice.getFalseExpression()) != null
                    || choice.getFalseExpression() instanceof ConditionalExpressionTree c && choosesText(c));
        }
    }

    /// Finds the log calls of one source and runs every check on each.
    private static final class CallScanner extends TreeScanner<Void, Void> {

        private final JavaSources.Unit unit;
        private final List<Site> sites = new ArrayList<>();
        // the named catch parameters around the node being read, the innermost first
        private final Deque<String> caught = new ArrayDeque<>();

        CallScanner(final JavaSources.Unit unit) {
            this.unit = unit;
        }

        @Override
        public Void visitCatch(final CatchTree node, final Void p) {
            final String name = node.getParameter().getName().toString();
            // javac gives an unnamed parameter an empty name
            if (name.isEmpty()) {
                return super.visitCatch(node, p);
            }
            caught.push(name);
            super.visitCatch(node, p);
            caught.pop();
            return null;
        }

        @Override
        public Void visitMethodInvocation(final MethodInvocationTree node, final Void p) {
            if (isLogCall(node)) {
                check(node);
            }
            return super.visitMethodInvocation(node, p);
        }

        private void check(final MethodInvocationTree call) {
            final Tree message = message(call);
            final List<Operand> operands = operands(message);
            if ((operands.size() > 1 || operands.getFirst().content() != null) && !new Shape().accepts(operands)) {
                report(call, "shape", message);
            }
            if (!isAscii(message)) {
                report(call, "ascii", message);
            }
            final Tree level = call.getArguments().getFirst();
            if (!caught.isEmpty() && isLevel(level) && LOUD.matcher(level.toString()).find()
                    && !keepsCause(call, operands, caught.peek())) {
                report(call, "cause", message);
            }
        }

        private void report(final MethodInvocationTree call, final String check, final Tree message) {
            sites.add(new Site(unit.path().replace('\\', '/'), unit.line(call), check,
                    WHITESPACE.matcher(unit.text(message)).replaceAll(" ")));
        }
    }

    /// The `shape` check, its state as the operands of one message are read left to right.
    private static final class Shape {

        private int depth;
        // a letter, a leading phrase or a choice at depth 0 so far: the text a tail must follow
        private boolean said;
        // the pair of the open top-level tail that a value would join holds its key=
        private boolean keyed;

        boolean accepts(final List<Operand> operands) {
            for (int i = 0; i < operands.size(); i++) {
                final Operand operand = operands.get(i);
                if (operand.content() != null) {
                    if (!acceptsText(operand)) {
                        return false;
                    }
                } else if (i == 0) {
                    said = true;
                } else if (!acceptsValue(operand, i + 1 < operands.size() ? operands.get(i + 1).content() : null)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean opens(final Pattern pattern, final String content, final int at) {
            return pattern.matcher(content).region(at, content.length()).lookingAt();
        }

        private static boolean isKeyChar(final char c) {
            return Character.isLetterOrDigit(c) || c == '_';
        }

        private boolean acceptsText(final Operand operand) {
            final String content = operand.content();
            for (int i = 0; i < content.length(); i++) {
                final char c = content.charAt(i);
                final boolean value = c == '{' && opens(PLACEHOLDER, content, i)
                        || c == '%' && operand.formats() && opens(SPECIFIER, content, i);
                final boolean key = c == '=' && i > 0 && isKeyChar(content.charAt(i - 1));
                if (value || key) {
                    if (!acceptsPart(value)) {
                        return false;
                    }
                } else {
                    move(c);
                }
            }
            return true;
        }

        /// A `key=`, or a placeholder or specifier where `value` is set, inside a literal.
        private boolean acceptsPart(final boolean value) {
            if (depth == 0) {
                return !value;
            }
            if (!said || value && !keyed) {
                return false;
            }
            keyed = true;
            return true;
        }

        private void move(final char c) {
            if (c == '[') {
                keyed = keyed && depth > 0;
                depth++;
            } else if (c == ']') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0 && Character.isLetter(c)) {
                said = true;
            } else if (depth == 1 && c == ',') {
                keyed = false;
            }
        }

        /// An operand that is no literal, before the literal `next`: a key held in a constant when that opens with `=`
        /// (`"[" + ENV + '=' + value + ']'`).
        private boolean acceptsValue(final Operand operand, final String next) {
            if (depth == 0) {
                said = true;
                return operand.isChoice();
            }
            if (!said || !keyed && (next == null || !next.startsWith("="))) {
                return false;
            }
            keyed = true;
            return true;
        }
    }
}
