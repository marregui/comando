package dev.marregui.comando.core.resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import dev.marregui.comando.core.model.Engine;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.InstanceName;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.StartMode;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.SessionState;

/**
 * Claude Code sessions as a resource kind. The dialog asks first the session's name, what it is for, then which
 * conversation it continues and how Claude runs, each default shown in its choice with where it comes from; the folder
 * it runs in and the checkpoint prompt are under More, as most sessions keep the kit's folder. The budget is not asked:
 * it only binds on API billing, and a stored one is kept. The permission mode is not asked either: the kit's
 * {@code settings.json} sets it for every session (record 7), and the dialog's context line shows it, read-only.
 */
public final class SessionKind implements ResourceKind<SessionSpec> {

    public static final SessionKind INSTANCE = new SessionKind();

    /**
     * The permission modes the kit's {@code settings.json} may set ({@code permissions.defaultMode}), with what each
     * does.
     */
    static final Map<String, String> PERMISSION_MODES = permissionModes();

    /**
     * Written by the application's start, before the server; read by the session dialog on the EDT and on MCP's virtual
     * threads.
     */
    private volatile Defaults defaults = Defaults.NONE;
    /**
     * The model Claude Code chose for a session that named none, as a session's start reported it; empty until then.
     * Written on the reducer's thread by the loop observer that sees the start; read by the session dialog on the EDT
     * and on MCP's virtual threads.
     */
    private volatile String cliModel = "";

    private SessionKind() {
    }

    /** The kit's defaults, as the application read them; {@link Defaults#NONE} until then. */
    public Defaults defaults() {
        return defaults;
    }

    /**
     * The kit's defaults, which the dialog names beside Model and Effort, and its permission mode, in its context line.
     */
    public void defaults(final Defaults d) {
        defaults = Objects.requireNonNullElse(d, Defaults.NONE);
    }

    /** The model Claude Code runs a session on when neither the session nor the kit names one, once a start said it. */
    public void cliModel(final String model) {
        cliModel = model == null ? "" : model.strip();
    }

    @Override
    public String noun() {
        return "session";
    }

    @Override
    public List<Attribute> attributes() {
        return attributes(defaults, cliModel);
    }

    /** The section More's name: what it holds is set once and seldom changed, not advanced. */
    @Override
    public String advancedLabel() {
        return "More";
    }

    /**
     * Where every session of this comando runs and how it asks: its kit, brain and instance, and the permission mode
     * the kit's {@code settings.json} sets, none of which a session chooses (records 7, 125).
     */
    @Override
    public String context() {
        final KitRoot root = KitRoot.current();
        final String brain = root.brain().map(b -> " · brain " + HomeDir.shorten(b.toString())).orElse("");
        return "Runs on " + (root.kit().isPresent() ? "kit " : "folder ") + HomeDir.shorten(root.dir().toString())
                + brain + " · instance " + InstanceName.display(InstanceName.current()) + " · " + permission(defaults);
    }

    @Override
    public Map<String, String> toAttributes(final SessionSpec s) {
        final Map<String, String> m = new LinkedHashMap<>();
        m.put("name", s.name());
        m.put("workDir", s.workDir());
        m.put("model", s.model());
        m.put("effort", s.effort());
        m.put("budgetUsd", s.budgetUsd() == 0.0 ? "0" : Double.toString(s.budgetUsd()));
        m.put("claudeSessionId", s.claudeSessionId());
        m.put("startMode", s.startMode().name());
        m.put("checkpoint", s.checkpoint());
        return m;
    }

    @Override
    public SessionSpec fromAttributes(final Map<String, String> a) {
        double budget;
        final String b = a.getOrDefault("budgetUsd", "").strip();
        try {
            budget = b.isEmpty() ? 0.0 : Double.parseDouble(b);
        } catch (final NumberFormatException _) {
            throw new IllegalArgumentException("budget is not a number: " + b);
        }
        final String id = a.getOrDefault("claudeSessionId", "").strip();
        final StartMode startMode = startMode(a.getOrDefault("startMode", ""), id);
        return new SessionSpec(
                a.getOrDefault("name", "").strip(),
                HomeDir.expand(a.getOrDefault("workDir", "").strip()),
                a.getOrDefault("model", "").strip(),
                a.getOrDefault("effort", "").strip(),
                budget,
                id,
                startMode,
                a.getOrDefault("checkpoint", ""),
                "");
    }

    @Override
    public String nameOf(final SessionSpec spec) {
        return spec.name();
    }

    @Override
    public SessionSpec withName(final SessionSpec spec, final String name) {
        return spec.withName(name);
    }

    /** A clone of a session that has a conversation forks it; a clone of a new session is new. */
    @Override
    public SessionSpec cloneOf(final SessionSpec spec, final String name) {
        final SessionSpec s = spec.withName(name);
        if (s.claudeSessionId().isEmpty()) {
            return s;
        }
        return new SessionSpec(name, s.workDir(), s.model(), s.effort(), s.budgetUsd(),
                s.claudeSessionId(), StartMode.FORK, s.checkpoint(), s.carried());
    }

    /** A new session runs in the root's folder, as the user's sessions do: the kit's, else Claude Code's own. */
    @Override
    public SessionSpec template(final String name) {
        return SessionSpec.fresh(name, KitRoot.current().dir().toString());
    }

    @Override
    public String noticeSubject(final String name) {
        return Notice.session(name);
    }

    @Override
    public String removalQuestion(final AppState s, final String name) {
        final List<String> parts = new ArrayList<>();
        final SessionState session = s.session(name).orElse(null);
        if (session != null && session.status() != Status.CLOSED && session.status() != Status.FAILED) {
            parts.add("stops it");
        }
        final int approvals = s.pendingApprovals(name);
        if (approvals > 0) {
            parts.add("denies " + ResourceKind.count(approvals, "waiting approval"));
        }
        // its own panel goes with it (record 88); documents attached to it stay, detached
        s.homePanel(name).or(() -> s.closedPanelOfSession(name))
                .ifPresent(p -> parts.add("removes its panel " + p.title() + " with its text"));
        final long documents = s.panelsBoundToSession(name).stream().filter(p -> p.document()).count();
        if (documents > 0) {
            parts.add("detaches " + ResourceKind.count((int) documents, "document"));
        }
        final StringBuilder q = new StringBuilder("Remove session ").append(name).append('?');
        if (!parts.isEmpty()) {
            q.append(" This ").append(ResourceKind.sentence(parts)).append('.');
        }
        if (session != null && !session.spec().claudeSessionId().isEmpty()) {
            q.append(" The conversation stays in ")
                    .append(HomeDir.shorten(HomeDir.claudeDir().resolve("projects").toString()))
                    .append(" and can be imported again.");
        }
        return q.toString();
    }

    @Override
    public boolean showAdvanced(final Map<String, String> values) {
        final String dir = values.getOrDefault("workDir", "").strip();
        return !dir.isEmpty() && !KitRoot.current().isRoot(HomeDir.expand(dir))
                || !values.getOrDefault("checkpoint", SessionSpec.DEFAULT_CHECKPOINT)
                .equals(SessionSpec.DEFAULT_CHECKPOINT);
    }

    @Override
    public String advice(final Map<String, String> values) {
        final String id = values.getOrDefault("claudeSessionId", "").strip();
        if (!id.isEmpty() && values.getOrDefault("startMode", "").strip().equalsIgnoreCase(StartMode.NEW.name())) {
            return "The next start begins a new conversation; the one before stays on disk";
        }
        return "";
    }

    static List<Attribute> attributes(final Defaults d, final String cliModel) {
        final String model = !d.model().isEmpty() ? d.model() + " · the kit's default"
                : cliModel.isEmpty() ? "Claude Code's default" : cliModel + " · Claude Code's default";
        final String effort = d.effort().isEmpty() ? "Claude Code's default" : d.effort() + " · the kit's default";
        final String follows = "the default follows the kit; a choice here holds for this session";
        return List.of(
                Attribute.of("name", "Name", Attribute.Kind.TEXT, true,
                        "what this session is for: it names its panel and its ongoing conversation")
                        .about("A session is one ongoing line of work: you stop it, resume it, checkpoint it. Its name "
                                + "is how you find it again, in its panel, the sidebar and Claude Code. "
                                + "Name it by purpose: app-release, reviews."),
                // one row for the conversation: picked by title, folder and age, never typed as an id (record 125)
                Attribute.of("claudeSessionId", "Conversation", Attribute.Kind.CONVERSATION, false,
                                "a new one, or one stored on disk to continue or copy")
                        .about("What the session talks in. A new conversation starts empty. A stored one, which Claude "
                                + "Code keeps on disk, is continued where it left off, or copied so the original stays "
                                + "as it was; the session then runs in its folder. After a session's first start, its "
                                + "own conversation is the one listed first."),
                Attribute.openChoice("model", "Model", orDefault(Engine.sessionModels()), follows)
                        .about("The model the session uses. The default follows the kit's settings.json, so a "
                                + "later change there reaches the session; a model picked here holds for this session. "
                                + "sol, astra and luna run the session on Codex: the kit's "
                                + "guards load, and its own commands and edits ask for no approval.")
                        .whenEmpty(model),
                Attribute.choice("effort", "Effort", orDefault(SessionSpec.EFFORTS), follows)
                        .about("How much the model thinks before answering: higher is slower and more thorough. The "
                                + "default follows the kit's settings.json; the effort chip changes it while the "
                                + "session runs.")
                        .whenEmpty(effort),
                Attribute.of("workDir", "Working directory", Attribute.Kind.DIRECTORY, true,
                                "this folder's CLAUDE.md and git branch; the kit's by default")
                        .about("The folder the session starts in: its CLAUDE.md, git branch and stored conversation "
                                + "come from there. Keep the kit's unless the session needs a project's own CLAUDE.md "
                                + "and branch.")
                        .inAdvanced(),
                Attribute.of("checkpoint", "Checkpoint prompt", Attribute.Kind.TEXT, false,
                                "what Reflect sends; empty hides Reflect")
                        .about("What Reflect sends, the kit's /reflect by default; the automatic checkpoint sends it, "
                                + "then compacts the same conversation (/compact), so a long session goes on light "
                                + "again.")
                        .inAdvanced());
    }

    /** The permission mode every session runs in, as the kit's {@code settings.json} sets it, with what it does. */
    static String permission(final Defaults d) {
        return d.permissionMode().isEmpty() ? "permissions: default, asks before each tool (the kit's settings.json)"
                : "permissions: " + d.permissionMode() + ", " + PERMISSION_MODES.getOrDefault(d.permissionMode(),
                        "as Claude Code defines it")
                + " (the kit's settings.json)";
    }

    private static Map<String, String> permissionModes() {
        final Map<String, String> m = new LinkedHashMap<>();
        m.put("default", "asks before each tool");
        m.put("acceptEdits", "edits files without asking and asks for the rest");
        m.put("plan", "plans only and changes nothing");
        m.put("auto", "decides when to ask");
        m.put("dontAsk", "refuses what the settings do not allow, without asking");
        m.put("bypassPermissions", "runs every tool unasked");
        return Collections.unmodifiableMap(m);
    }

    /** The choices with the empty one, the CLI's default, first. */
    private static List<String> orDefault(final List<String> choices) {
        final List<String> all = new ArrayList<>(choices.size() + 1);
        all.add("");
        all.addAll(choices);
        return List.copyOf(all);
    }

    private static StartMode startMode(final String value, final String id) {
        final String mode = value.strip();
        if (mode.isEmpty()) {
            return id.isEmpty() ? StartMode.NEW : StartMode.RESUME;
        }
        StartMode m;
        try {
            m = StartMode.valueOf(mode.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("Conversation must be NEW, RESUME or FORK", e);
        }
        if (m != StartMode.NEW && id.isEmpty()) {
            throw new IllegalArgumentException("Conversation " + m + " needs a stored conversation; choose NEW for an "
                    + "empty one");
        }
        return m;
    }

    /**
     * What a session gets when it names no model or effort, and the permission mode every session runs in: the kit's
     * {@code settings.json} ({@code model}, {@code effortLevel}, {@code permissions.defaultMode}), as the application
     * read it; empty for what it names none of.
     */
    public record Defaults(String model, String effort, String permissionMode) {

        public static final Defaults NONE = new Defaults("", "", "");

        public Defaults {
            model = model == null ? "" : model.strip();
            effort = effort == null ? "" : effort.strip();
            permissionMode = permissionMode == null ? "" : permissionMode.strip();
        }
    }
}
