package dev.marregui.comando.claude.codex;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.McpGateway;

/**
 * What a Codex session starts with (ADR 0197): the checks that refuse a start, the command that runs the server, and
 * the thread's configuration, with the user's MCP servers turned off and the kit's guards on its commands.
 */
final class CodexConfig {

    private static final System.Logger LOG = System.getLogger(CodexConfig.class.getName());
    /** A Claude Code session's rights: the whole disk written, the network on, the kit's guards on commands. */
    private static final String PERMISSION_PROFILE = "peer";
    private static final String MCP_SERVERS = "mcp_servers";
    private static final String RULE_STRING = "(?:\"(?:[^\"\\\\\\r\\n]|\\\\[^\\r\\n])*+\""
            + "|'(?:[^'\\\\\\r\\n]|\\\\[^\\r\\n])*+')";
    private static final String RULE_TRIVIA = "(?:\\s++|#[^\\r\\n]*+)*+";
    private static final String RULE_STRINGS = ruleList(RULE_STRING);
    private static final String RULE_PATTERN = ruleList("(?:" + RULE_STRING + '|' + RULE_STRINGS + ')');
    private static final Pattern RULE_START = Pattern.compile(RULE_TRIVIA + "prefix_rule" + RULE_TRIVIA + "\\(");
    private static final Pattern RULE_END = Pattern.compile(RULE_TRIVIA + "\\)");
    private static final Pattern RULE_TAIL = Pattern.compile(RULE_TRIVIA);
    private static final Pattern RULE_ARGUMENT = Pattern.compile(RULE_TRIVIA
            + "(pattern|decision|justification|match|not_match)" + RULE_TRIVIA + '=' + RULE_TRIVIA
            + '(' + RULE_PATTERN + '|' + RULE_STRING + ')' + RULE_TRIVIA + "(?:,|(?=\\)))");
    private static final Set<String> RESTRICTIVE_DECISIONS = Set.of(
            "\"prompt\"", "'prompt'", "\"forbidden\"", "'forbidden'");
    /**
     * The kit's guards a session's commands pass, each at {@code <kit>/hooks/<name>/<name>.py}, with its arguments: the
     * ones the kit's settings run on a Claude session's shell commands, the commit gate among them (ADR 0197 §4).
     */
    private static final List<List<String>> GUARD_HOOKS = List.of(List.of("kill-guard"), List.of("instance-guard"),
            List.of("pr-assign-guard"), List.of("day-folder-guard"), List.of("standard-gate", "commit"));
    /** The tool names Codex gives its shell commands, as the probe of 2026-11-27 on 0.172.0 matched them. */
    private static final String SHELL_MATCHER = "Bash|shell|exec_command";
    private static final String PATCH_MATCHER = "^apply_patch$";
    private static final List<List<String>> PATCH_PRE_HOOKS = List.of(
            List.of("instance-guard"), List.of("day-folder-guard"), List.of("standard-gate", "pre"));
    private static final List<List<String>> PATCH_POST_HOOKS = List.of(
            List.of("standard-gate", "post"), List.of("brain-events", "post"),
            List.of("index-watch"), List.of("task-open"));
    /** Codex's limit on one guard run; the value the probe of 2026-11-27 ran kill-guard with. */
    private static final int HOOK_TIMEOUT_SECONDS = 5; // the kit's settings.json gives its guards 5 s
    /**
     * The tokens of hook context Codex shows whole before it keeps only the head and tail: the memory index (2,664
     * tokens on 2026-12-12) lost its middle at Codex 0.173.0's default of about 2,500 and arrived whole at 8000.
     */
    private static final int MEMORY_INDEX_CONTEXT_TOKENS = 8000;

    private CodexConfig() {
    }

    /**
     * Why a Codex session must not start in {@code workDir}, empty when it may (ADR 0197): a configuration it cannot
     * read, whose MCP servers it then cannot turn off, or an execpolicy rule, which runs a command outside the sandbox
     * and which {@code codex app-server}, unlike {@code codex exec --ignore-rules}, cannot be told to skip.
     */
    static String unsafe(final Path config, final Path workDir) {
        for (final Path file : configLayers(config, workDir)) {
            if (!Files.isReadable(file) || Files.isDirectory(file)) {
                return "cannot read the Codex configuration " + file + ", so its MCP servers cannot be turned off";
            }
        }
        // read whatever CODEX_HOME names: the user's own among them when the project is under the home folder
        final List<Path> projectRules = new ArrayList<>();
        for (Path dir = workDir.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            projectRules.add(dir.resolve(".codex").resolve("rules"));
        }
        final Set<Path> ruleDirs = new LinkedHashSet<>();
        if (config != null && config.toAbsolutePath().getParent() != null) {
            ruleDirs.add(config.toAbsolutePath().getParent().resolve("rules"));
        }
        ruleDirs.addAll(projectRules);
        for (final Path dir : ruleDirs) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (final Stream<Path> files = Files.list(dir)) {
                for (final Path file : files.filter(p -> p.toString().endsWith(".rules")).toList()) {
                    if (!restrictiveRules(Mapped.text(file))) {
                        return "cannot show that the Codex execpolicy rules in " + file + " only restrict commands; "
                                + (projectRules.contains(dir)
                                ? "keep only literal prompt/forbidden rules there: another CODEX_HOME does not "
                                + "leave them out, as the session's folder is in " + dir.getParent().getParent()
                                : "use an isolated CODEX_HOME or keep only literal prompt/forbidden rules there");
                    }
                }
            } catch (final IOException e) {
                return "cannot read the Codex rules in " + dir + ": " + e.getMessage();
            }
        }
        return "";
    }

    /**
     * The names of the MCP servers Codex would start in {@code workDir}: those {@code config} and every
     * {@code .codex/config.toml} from {@code workDir} up declare, comando's left out. A file that cannot be read
     * declares none here; {@link #unsafe} refuses the start before.
     */
    static List<String> mcpServers(final Path config, final Path workDir) {
        final Set<String> names = new LinkedHashSet<>();
        for (final Path file : configLayers(config, workDir)) {
            try {
                for (final String name : serverNames(Mapped.text(file))) {
                    if (!"comando".equals(name)) {
                        names.add(name);
                    }
                }
            } catch (final IOException e) {
                LOG.log(System.Logger.Level.WARNING, "cannot read a Codex configuration [file=" + file + ']', e);
            }
        }
        return List.copyOf(names);
    }

    /**
     * The MCP servers a {@code config.toml} declares, in the order they first appear: in a table header
     * ({@code [mcp_servers.x]}, {@code [ mcp_servers."a.b" ]}, a comment after it), a dotted key
     * ({@code mcp_servers.x.command = ...}), a key of the {@code [mcp_servers]} table, or a key of an inline table
     * given to {@code mcp_servers}. Only as much TOML as finds them: values are skipped whole, strings and arrays over
     * lines included, never read.
     */
    static List<String> serverNames(final String text) {
        final Set<String> names = new LinkedHashSet<>();
        final TomlText toml = new TomlText(text);
        // the current table's key path; null after a header this reader cannot read, whose keys it then skips
        List<String> table = List.of();
        while (!toml.atEnd()) {
            toml.skipSpace();
            if (toml.atLineEnd()) {
                toml.nextLine();
                continue;
            }
            if (toml.peek() == '[') {
                table = toml.header();
                if (table != null && table.size() >= 2 && MCP_SERVERS.equals(table.getFirst())) {
                    names.add(table.get(1));
                }
                toml.nextLine();
                continue;
            }
            final List<String> key = toml.keyPath();
            if (key == null || !toml.take('=')) {
                toml.nextLine();
                continue;
            }
            toml.skipSpace();
            final int value = toml.position();
            if (table != null) {
                final List<String> full = new ArrayList<>(table);
                full.addAll(key);
                final boolean inline = !toml.atEnd() && toml.peek() == '{';
                if (MCP_SERVERS.equals(full.getFirst())) {
                    if (full.size() >= 3 || full.size() == 2 && inline) {
                        names.add(full.get(1));
                    } else if (full.size() == 1 && inline) {
                        names.addAll(toml.inlineKeys());
                        toml.moveTo(value);
                    }
                }
            }
            toml.skipValue();
            toml.nextLine();
        }
        return List.copyOf(names);
    }

    /** The parameters of {@code thread/start}, and of {@code thread/resume} beside its thread id. */
    static ObjectNode threadParams(
            final CodexSettings settings,
            final Path ideaConfig,
            final String model,
            final SessionSpec spec,
            final List<String> serverNames,
            final McpGateway.Ticket ticket
    ) {
        final ObjectNode params = Json.object();
        params.put("model", model);
        params.put("cwd", spec.workDir());
        params.put("approvalPolicy", "never");
        final String instructions = CodexInstructions.forThread(settings.developerInstructions(), settings.kitRoot());
        final ObjectNode config = params.putObject("config");
        config.put("model_reasoning_effort", effortOf(spec.effort()));
        config.put("default_permissions", PERMISSION_PROFILE);
        final ObjectNode profile = config.putObject("permissions").putObject(PERMISSION_PROFILE);
        final ObjectNode filesystem = profile.putObject("filesystem");
        filesystem.put(":root", "write");
        profile.putObject("network").put("enabled", true);
        config.putObject("features").put("plugins", false).put("apps", false);
        final ObjectNode environment = Json.object();
        if (settings.kitRoot() != null) {
            environment.put("CLAUDE_CONFIG_DIR", settings.kitRoot().toString());
        }
        if (settings.dataRoot() != null) {
            environment.put("COMANDO_HOME", settings.dataRoot().toString());
        }
        if (!environment.isEmpty()) {
            config.putObject("shell_environment_policy").set("set", environment);
        }
        kitHooks(settings, config);
        final ObjectNode servers = config.putObject(MCP_SERVERS);
        for (final String name : serverNames) {
            if (!"comando".equals(name)) {
                servers.putObject(name).put("enabled", false);
            }
        }
        final String ideaName = addIdeaServer(settings, ideaConfig, servers);
        params.put("developerInstructions", ideaName.isEmpty() || "idea".equals(ideaName) ? instructions
                : instructions + "\nThe kit's IntelliJ MCP server is named " + ideaName + " in this session.");
        if (ticket != null) {
            final ObjectNode comando = servers.putObject("comando");
            comando.put("url", ticket.url());
            comando.putObject("http_headers").put("Authorization", "Bearer " + ticket.token());
            // Let the card's deadline expire first, as with Claude Code's MCP timeout.
            comando.put("tool_timeout_sec", McpGateway.APPROVAL_TIMEOUT.toSeconds() + TimeUnit.MINUTES.toSeconds(5));
            // approval is never, so a tool that needs one fails; comando's write tools ask the user through its cards
            comando.put("default_tools_approval_mode", "approve");
        }
        return params;
    }

    /** The command that runs {@code codex app-server}, through the kit's tool path when the kit has one. */
    static List<String> serverCommand(final CodexSettings settings) {
        final Path kit = settings.kitRoot();
        if (kit != null && File.separatorChar != '\\') {
            final Path launcher = kit.resolve("bin/kit-exec");
            final Path python = kit.resolve("bin/kit-python");
            final Path environment = kit.resolve("hooks/tool-path/tool-path.py");
            if (Files.isRegularFile(launcher) && Files.isExecutable(python) && Files.isRegularFile(environment)) {
                return List.of("/usr/bin/env", "CLAUDE_CONFIG_DIR=" + kit, python.toString(), environment.toString(),
                        "--exec", settings.codexExecutable(), "app-server");
            }
        }
        return List.of(settings.codexExecutable(), "app-server");
    }

    /** The kit's skills folder, which Codex lists beside its own; null when the kit has none. */
    static Path skillsRoot(final CodexSettings settings) {
        final Path kit = settings.kitRoot();
        if (kit == null) {
            return null;
        }
        final Path skills = kit.resolve("skills");
        return Files.isDirectory(skills) ? skills : null;
    }

    /** The effort a turn runs at: empty is Codex's default, and Claude's {@code max} is Codex's {@code xhigh}. */
    static String effortOf(final String effort) {
        final String e = effort == null ? "" : effort.strip();
        if (e.isEmpty()) {
            return Engine.CODEX_EFFORT;
        }
        return "max".equals(e) ? "xhigh" : e;
    }

    /** {@code $CODEX_HOME/config.toml}, else {@code ~/.codex/config.toml}: where the Codex CLI reads its settings. */
    static Path userCodexConfig() {
        final String home = System.getenv("CODEX_HOME");
        if (home != null && !home.isBlank()) {
            return Path.of(home, "config.toml");
        }
        return Path.of(System.getProperty("user.home"), ".codex", "config.toml");
    }

    /** The same IntelliJ endpoint source as the kit's code-reading guard. */
    static Path userIdeaConfig() {
        final String configured = System.getenv("CODE_INTEL_CONFIG");
        final Path home = Path.of(System.getProperty("user.home"));
        if (configured == null || configured.isBlank()) {
            return home.resolve(".claude.json");
        }
        return configured.startsWith("~/") ? home.resolve(configured.substring(2)) : Path.of(configured);
    }

    private static String ruleList(final String element) {
        return "\\[" + RULE_TRIVIA + "(?:" + element + RULE_TRIVIA + "," + RULE_TRIVIA + ")*+"
                + "(?:" + element + RULE_TRIVIA + ")?\\]";
    }

    /** Proves the decision of each literal rule. The CLI checks the rule grammar and its example commands. */
    private static boolean restrictiveRules(final String rules) {
        final Matcher start = RULE_START.matcher(rules);
        final Matcher argument = RULE_ARGUMENT.matcher(rules);
        final Matcher end = RULE_END.matcher(rules);
        int cursor = 0;
        while (start.region(cursor, rules.length()).lookingAt()) {
            cursor = start.end();
            final Set<String> seen = new LinkedHashSet<>();
            while (argument.region(cursor, rules.length()).lookingAt()) {
                final String name = argument.group(1);
                if (!seen.add(name) || "decision".equals(name) && !RESTRICTIVE_DECISIONS.contains(argument.group(2))) {
                    return false;
                }
                cursor = argument.end();
            }
            if (!seen.contains("pattern") || !seen.contains("decision")
                    || !end.region(cursor, rules.length()).lookingAt()) {
                return false;
            }
            cursor = end.end();
        }
        return RULE_TAIL.matcher(rules).region(cursor, rules.length()).matches();
    }

    /** The configuration files Codex reads for {@code workDir}: the user's, then each project layer that exists. */
    private static List<Path> configLayers(final Path config, final Path workDir) {
        final List<Path> files = new ArrayList<>();
        if (config != null && Files.exists(config)) {
            files.add(config);
        }
        for (Path dir = workDir.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            final Path project = dir.resolve(".codex").resolve("config.toml");
            if (Files.exists(project)) {
                files.add(project);
            }
        }
        return files;
    }

    /** {@code text} as one POSIX shell word: single-quoted, each {@code '} written {@code '\\''}. */
    private static String shellQuoted(final String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    private static void addHookGroup(
            final ArrayNode groups, final String matcher, final List<String> commands, final int timeoutSeconds
    ) {
        addHookGroup(groups, matcher, commands, timeoutSeconds, 0);
    }

    /** As above; a positive {@code contextTokens} raises the tokens of context Codex shows whole from each hook. */
    private static void addHookGroup(
            final ArrayNode groups,
            final String matcher,
            final List<String> commands,
            final int timeoutSeconds,
            final int contextTokens
    ) {
        if (commands.isEmpty()) {
            return;
        }
        final ArrayNode hooks = groups.addObject().put("matcher", matcher).putArray("hooks");
        for (final String command : commands) {
            final ObjectNode hook = hooks.addObject().put("type", "command").put("command", command)
                    .put("timeout", timeoutSeconds);
            if (contextTokens > 0) {
                hook.put("additionalContextLimit", contextTokens);
            }
        }
    }

    /** Adds the read-only IntelliJ tools shared with the kit's non-interactive Codex runner. */
    private static String addIdeaServer(final CodexSettings settings, final Path ideaConfig, final ObjectNode servers) {
        final Path kit = settings.kitRoot();
        if (kit == null || ideaConfig == null || !Files.isRegularFile(ideaConfig)) {
            return "";
        }
        final Path allowlist = kit.resolve("hooks/code-intel/idea-read-tools.txt");
        if (!Files.isRegularFile(allowlist)) {
            return "";
        }
        try {
            final JsonNode source = Json.tryReadTree(Mapped.text(ideaConfig));
            if (source == null) {
                return "";
            }
            final String url = source.path("mcpServers").path("idea").path("url").asString("").strip();
            final List<String> tools = Mapped.lines(allowlist).stream().map(String::strip)
                    .filter(tool -> !tool.isEmpty()).toList();
            if (!url.isEmpty() && !tools.isEmpty()) {
                String name = "idea";
                for (int suffix = 1; !servers.path(name).isMissingNode(); suffix++) {
                    // The app-server merges MCP tables with the user's configuration.
                    name = "comando_idea_" + suffix;
                }
                final ObjectNode idea = servers.putObject(name).put("url", url).put("enabled", true);
                idea.put("default_tools_approval_mode", "approve");
                final ArrayNode allowed = idea.putArray("enabled_tools");
                for (final String tool : tools) {
                    allowed.add(tool);
                }
                return name;
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot configure IntelliJ MCP [file=" + ideaConfig + ']', e);
        }
        return "";
    }

    /** Routes Codex shell, IntelliJ reads and file edits through the active kit's hooks. */
    private static void kitHooks(final CodexSettings settings, final ObjectNode config) {
        final ObjectNode hooks = Json.object();
        final ArrayNode pre = hooks.putArray("PreToolUse");
        addHookGroup(pre, SHELL_MATCHER, guardCommands(settings, GUARD_HOOKS, false), HOOK_TIMEOUT_SECONDS);
        addHookGroup(pre, SHELL_MATCHER + "|^mcp__(idea|comando_idea_[0-9]+)__read_file$",
                guardCommands(settings, List.of(List.of("code-intel")), false), 10);
        addHookGroup(pre, PATCH_MATCHER, guardCommands(settings, PATCH_PRE_HOOKS, true), 15);
        addHookGroup(pre, SHELL_MATCHER, guardCommands(settings, List.of(List.of("standard-gate", "pre")), true), 15);
        addHookGroup(pre, SHELL_MATCHER, guardCommands(settings, List.of(List.of("brain-events", "pre")), false), 10);
        final ArrayNode post = hooks.putArray("PostToolUse");
        addHookGroup(post, PATCH_MATCHER, guardCommands(settings, PATCH_POST_HOOKS, true), 120);
        addHookGroup(post, SHELL_MATCHER, guardCommands(settings, List.of(List.of("standard-gate", "post")), true),
                120);
        addHookGroup(post, SHELL_MATCHER, guardCommands(settings,
                List.of(List.of("brain-events", "post"), List.of("index-watch"), List.of("task-open")), false), 10);
        final ArrayNode start = hooks.putArray("SessionStart");
        addHookGroup(start, "^compact$", guardCommands(settings, List.of(List.of("standard-gate", "reset")), true),
                15);
        // Claude Code loads the memory index itself; a Codex thread gets it from this hook at every start
        addHookGroup(start, "", guardCommands(settings, List.of(List.of("memory-index")), false), 10,
                MEMORY_INDEX_CONTEXT_TOKENS);
        final ArrayNode stop = hooks.putArray("Stop");
        final Path kit = settings.kitRoot();
        final boolean bridgedStop = kit != null && Files.isRegularFile(kit.resolve("bin/kit-exec"));
        addHookGroup(stop, "", guardCommands(settings, List.of(List.of("standard-gate", "stop")), bridgedStop), 15);
        if (pre.size() + post.size() + start.size() + stop.size() > 0) {
            // These are active kit hooks installed by comando's launcher.
            config.put("bypass_hook_trust", true);
            config.set("hooks", hooks);
        }
    }

    /** Builds commands for the present kit scripts, optionally through the native file-hook adapter. */
    private static List<String> guardCommands(
            final CodexSettings settings,
            final List<List<String>> guards,
            final boolean adaptEdits
    ) {
        final Path kit = settings.kitRoot();
        final List<String> commands = new ArrayList<>();
        if (kit == null) {
            return commands;
        }
        final Path launcher = kit.resolve("bin").resolve("kit-python");
        final Path adapter = kit.resolve("hooks/codex-edit/codex-edit.py");
        if (adaptEdits && !Files.isRegularFile(adapter)) {
            return commands;
        }
        // without the kit's launcher the guard still runs, on the PATH's python3, rather than failing open in Codex
        final String python = Files.isExecutable(launcher) ? shellQuoted(launcher.toString()) : "python3";
        for (final List<String> guard : guards) {
            final String name = guard.getFirst();
            final Path script = kit.resolve("hooks").resolve(name).resolve(name + ".py");
            if (Files.isRegularFile(script)) {
                final StringBuilder command = new StringBuilder("CLAUDE_CONFIG_DIR=")
                        .append(shellQuoted(kit.toString())).append(' ');
                if (settings.dataRoot() != null) {
                    command.append("COMANDO_HOME=").append(shellQuoted(settings.dataRoot().toString())).append(' ');
                }
                command.append(python).append(' ');
                if (adaptEdits) {
                    command.append(shellQuoted(adapter.toString())).append(' ').append(name);
                } else {
                    command.append(shellQuoted(script.toString()));
                }
                for (final String arg : guard.subList(1, guard.size())) {
                    command.append(' ').append(arg);
                }
                commands.add(command.toString());
            }
        }
        return commands;
    }

    /** The text of a TOML file, read from a position: keys, table headers, and the extent of values, nothing more. */
    private static final class TomlText {
        /** The byte order mark an editor may put first, which TOML lets a file start with. */
        private static final char BYTE_ORDER_MARK = (char) 0xFEFF;
        /** The most quotes that end a multi-line string: up to two of the string's own, then its three. */
        private static final int MOST_CLOSING_QUOTES = 5;
        private final String text;
        private int pos;

        TomlText(final String text) {
            this.text = text;
            this.pos = !text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK ? 1 : 0;
        }

        boolean atEnd() {
            return pos >= text.length();
        }

        /** True at the end of the line: its newline, a comment, or the end of the text. */
        boolean atLineEnd() {
            return atEnd() || peek() == '\n' || peek() == '#';
        }

        char peek() {
            return text.charAt(pos);
        }

        int position() {
            return pos;
        }

        void moveTo(final int position) {
            pos = position;
        }

        /** Moves past the next newline, or to the end of the text. */
        void nextLine() {
            final int newline = text.indexOf('\n', pos);
            pos = newline < 0 ? text.length() : newline + 1;
        }

        /** Skips the spaces of one line; a carriage return counts as one, so lines may end in CRLF. */
        void skipSpace() {
            while (!atEnd() && (peek() == ' ' || peek() == '\t' || peek() == '\r')) {
                pos++;
            }
        }

        /** Skips spaces, then {@code c} if it comes next. */
        boolean take(final char c) {
            skipSpace();
            if (!atEnd() && peek() == c) {
                pos++;
                return true;
            }
            return false;
        }

        /** The key path of a {@code [table]} or {@code [[array]]} header at the position; null when it is none. */
        List<String> header() {
            pos++;
            final boolean array = !atEnd() && peek() == '[';
            if (array) {
                pos++;
            }
            final List<String> path = keyPath();
            if (path == null || !take(']') || array && !take(']')) {
                return null;
            }
            skipSpace();
            return atLineEnd() ? path : null;
        }

        /** A dotted key, each part bare, quoted or literal; null when there is none at the position. */
        List<String> keyPath() {
            final List<String> path = new ArrayList<>();
            do {
                skipSpace();
                final String key = key();
                if (key == null) {
                    return null;
                }
                path.add(key);
            } while (take('.'));
            return path;
        }

        /** The first key of each entry of the inline table at the position. */
        List<String> inlineKeys() {
            final List<String> keys = new ArrayList<>();
            pos++;
            while (!take('}')) {
                final List<String> key = keyPath();
                if (key == null || !take('=')) {
                    break;
                }
                keys.add(key.getFirst());
                skipSpace();
                skipValue();
                if (!take(',')) {
                    break;
                }
            }
            return keys;
        }

        /**
         * Moves to what ends the value at the position: a newline, comment, comma or closing bracket outside its
         * strings, arrays and inline tables, or the end of the text.
         */
        void skipValue() {
            int open = 0;
            while (!atEnd()) {
                final char c = peek();
                if (c == '"' || c == '\'') {
                    skipString();
                    continue;
                }
                if (open == 0 && (c == '\n' || c == '#' || c == ',' || c == ']' || c == '}')) {
                    return;
                }
                if (c == '#') {
                    nextLine();
                    continue;
                }
                if (c == '[' || c == '{') {
                    open++;
                } else if (c == ']' || c == '}') {
                    open--;
                }
                pos++;
            }
        }

        private String key() {
            if (atEnd()) {
                return null;
            }
            final char c = peek();
            if (c == '"' || c == '\'') {
                return quoted(c);
            }
            final int start = pos;
            while (!atEnd() && (Character.isLetterOrDigit(peek()) && peek() < 128 || peek() == '_' || peek() == '-')) {
                pos++;
            }
            return pos == start ? null : text.substring(start, pos);
        }

        /** A one-line basic string, its escapes read, or a literal one; null when it does not close on its line. */
        private String quoted(final char quote) {
            final StringBuilder sb = new StringBuilder();
            pos++;
            while (!atEnd() && peek() != '\n') {
                final char c = text.charAt(pos++);
                if (c == quote) {
                    return sb.toString();
                }
                if (c == '\\' && quote == '"' && !atEnd()) {
                    final char escaped = text.charAt(pos++);
                    switch (escaped) {
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case 'r' -> sb.append('\r');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'e' -> sb.append((char) 0x1B);
                        case 'u', 'U' -> {
                            final int codePoint = codePoint(escaped == 'u' ? 4 : 8);
                            if (codePoint < 0) {
                                return null;
                            }
                            sb.appendCodePoint(codePoint);
                        }
                        default -> sb.append(escaped);
                    }
                } else {
                    sb.append(c);
                }
            }
            return null;
        }

        /** The code point the {@code digits} hex digits at the position give, moved past; -1 when they give none. */
        private int codePoint(final int digits) {
            if (pos + digits > text.length()) {
                return -1;
            }
            int codePoint = 0;
            for (int i = 0; i < digits; i++) {
                final int digit = Character.digit(text.charAt(pos + i), 16);
                if (digit < 0) {
                    return -1;
                }
                codePoint = codePoint * 16 + digit;
            }
            if (!Character.isValidCodePoint(codePoint)) {
                return -1;
            }
            pos += digits;
            return codePoint;
        }

        /**
         * Moves past the string at the position: a one-line one to its closing quote or its line's end, a multi-line
         * one to its closing quotes or the end of the text. A backslash escapes the next character in a basic string.
         */
        private void skipString() {
            final char quote = peek();
            final boolean basic = quote == '"';
            final boolean multiLine = text.startsWith(String.valueOf(quote).repeat(3), pos);
            pos += multiLine ? 3 : 1;
            while (!atEnd()) {
                final char c = peek();
                if (c == '\\' && basic) {
                    pos += 2;
                } else if (c == '\n' && !multiLine) {
                    return;
                } else if (c == quote) {
                    final int run = quotes(quote);
                    if (!multiLine) {
                        pos++;
                        return;
                    }
                    if (run >= 3) {
                        pos += Math.min(run, MOST_CLOSING_QUOTES);
                        return;
                    }
                    pos += run;
                } else {
                    pos++;
                }
            }
            pos = Math.min(pos, text.length());
        }

        /** How many {@code quote} characters run from the position. */
        private int quotes(final char quote) {
            int end = pos;
            while (end < text.length() && text.charAt(end) == quote) {
                end++;
            }
            return end - pos;
        }
    }
}
