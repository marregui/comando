package dev.marregui.comando.ui.shell;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import javax.swing.JFrame;
import javax.swing.JOptionPane;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.KitRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.model.Status;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.text.Plain;

/**
 * The kit in the window: its name and version in the status bar, its upgrade, which a session in the root does when
 * the user says so, and the backups of the brain and of the kit, only on the user's click. The version is read at
 * start and every six hours by the application; git runs off the EDT. EDT only, but for {@link #show}.
 */
final class KitActions {

    static final String UPGRADE = "Upgrade the kit…";
    static final String BACK_UP = "Back up the brain";
    static final String BACK_UP_KIT = "Back up the kit";
    static final String REPAIR = "Repair comando-kit.json…";
    private static final System.Logger LOG = System.getLogger(KitActions.class.getName());

    private final ComandoUi.Dependencies deps;
    private final Supplier<JFrame> frame;
    /** Sends an intent that brings a panel forward, with its window. */
    private final IntentSink forward;
    /** Sessions stopped to start again on the new kit, started once they have stopped. */
    private final Set<String> restarting = new LinkedHashSet<>();
    private BiConsumer<Path, String> release;
    private Setup.Status shown = Setup.Status.NONE;
    /** The newest release a notice said is out, so each is said once. */
    private String announced = "";
    /** The upgrade sent to the kit's session, until the session has reported; null when none. */
    private Upgrade upgrade;
    /**
     * A repair of {@code comando-kit.json} is under way or has rewritten it: the entries read at the start are no
     * longer the file's, so Repair is not offered again until the next start reads it; a repair that failed offers it
     * again.
     */
    private boolean repaired;

    KitActions(final ComandoUi.Dependencies deps, final Supplier<JFrame> frame, final IntentSink forward) {
        this.deps = deps;
        this.frame = frame;
        this.forward = forward;
    }

    /** Where the kit's newer release shows, the Kit tab's KIT row (record 119), once the window is built. */
    void attach(final BiConsumer<Path, String> release) {
        this.release = release;
        paint();
    }

    /** Shows what git says of the kit now; says once that a newer release is out. Any thread. */
    void show(final Setup.Status now) {
        Edt.later(() -> {
            shown = now;
            paint();
            final KitRoot root = deps.setup().root();
            final Optional<String> newest = now.version().newest();
            if (root.kit().isPresent() && newest.isPresent() && !newest.get().equals(announced)) {
                announced = newest.get();
                deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, now.version().label(root.name())
                        + ": " + UPGRADE + " in the KIT row's menu of the Kit tab or the palette", false));
            }
        });
    }

    /** Whether a newer release of the kit is out. */
    boolean canUpgrade() {
        return deps.setup().root().kit().isPresent() && !shown.version().newer().isEmpty();
    }

    /** Whether the brain is a git repository of its own with a remote. */
    boolean canBackUp() {
        return deps.setup().root().brain().isPresent() && shown.canBackUp();
    }

    /** Whether the kit's root is a git repository with a remote. */
    boolean canBackUpKit() {
        return deps.setup().root().kit().isPresent() && shown.canBackUpKit();
    }

    /**
     * Whether the kit's {@code comando-kit.json} has entries comando left out at the start, which {@link #repair} can
     * take out of the file, and no repair has taken them out since.
     */
    boolean canRepair() {
        final KitRoot root = deps.setup().root();
        return root.kit().isPresent() && !root.problems().isEmpty() && !repaired;
    }

    /**
     * Asks the user, naming each entry comando left out of {@code comando-kit.json} and why, whether to rewrite the
     * file without them (record 133); on yes, rewrites it off the EDT, the old file kept beside it. A notice says what
     * was taken out, or why the file was left as it is.
     */
    void repair() {
        final KitRoot root = deps.setup().root();
        if (!canRepair()) {
            return;
        }
        final Path file = root.dir().resolve(KitRoot.FILE);
        final String where = HomeDir.shorten(file.toString());
        final int answer = JOptionPane.showConfirmDialog(frame.get(),
                Plain.text("comando left these entries of " + where + " out:\n\n- "
                        + String.join("\n- ", root.problems())
                        + "\n\nRewrite the file without them? The old file stays beside it as "
                        + KitRoot.FILE + ".bak-<time>; the change shows at the next start."),
                REPAIR.replace("…", ""), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer != JOptionPane.OK_OPTION) {
            return;
        }
        rewrite(where);
    }

    /**
     * Rewrites the manifest at {@code where} off the EDT, saying what was taken out; Repair is off from now on, and on
     * again only when the rewrite failed.
     */
    void rewrite(final String where) {
        repaired = true;
        UiErrands.start("kit-repair", () -> {
            try {
                deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, repaired(where, deps.setup().repairKit()),
                        false));
            } catch (final IOException | RuntimeException e) {
                Edt.later(() -> repaired = false);
                deps.intents().dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                        where + " was left as it is: " + e.getMessage(), e));
            }
        });
    }

    /** What a repair of the manifest at {@code where} says: each entry it took out, as the question named them. */
    static String repaired(final String where, final List<String> out) {
        return out.isEmpty() ? where + " needed no repair"
                : where + " rewritten without " + (out.size() == 1 ? "this entry" : "these " + out.size() + " entries")
                        + ": "
                + String.join("; ", out) + "; restart comando to read it";
    }

    /** The prompt the kit's session is sent. */
    static String prompt(final Path root, final String tag) {
        return "Upgrade the kit at " + root + " to " + tag + ", following " + root.resolve("INSTALL.md")
                + " section Upgrade. Report what changed.";
    }

    /**
     * Asks which release (newest first), then opens the session {@value KitRoot#UPGRADE_SESSION} in the root, making
     * it first, and sends it the upgrade. The session runs on the user's own Claude Code folder, so it can replace the
     * kit.
     */
    void upgrade() {
        final KitRoot root = deps.setup().root();
        final List<String> tags = shown.version().newer();
        if (root.kit().isEmpty() || tags.isEmpty()) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.INFO, "The kit has no newer release to upgrade to",
                    false));
            return;
        }
        final Object pick = JOptionPane.showInputDialog(frame.get(),
                "Upgrade the kit " + root.name() + " " + shown.version().shown() + " at "
                        + HomeDir.shorten(root.dir().toString()) + " to:",
                "Upgrade the kit", JOptionPane.QUESTION_MESSAGE, null,
                tags.toArray(), tags.getFirst());
        if (pick == null) {
            return;
        }
        send(deps.state().get(), root, pick.toString());
    }

    /** Sends the upgrade to {@code tag} to the kit's session, made in the root when there is none. */
    void send(final AppState s, final KitRoot root, final String tag) {
        final String name = KitRoot.UPGRADE_SESSION;
        final Optional<SessionState> session = s.session(name);
        if (session.isPresent() && !root.isRoot(session.get().spec().workDir())) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.ERROR,
                    "The session " + name + " works in " + session.get().spec().workDir()
                    + "; the kit's upgrade runs in " + HomeDir.shorten(root.dir().toString())
                    + ": rename or remove that session", false,
                    Notice.session(name)));
            return;
        }
        if (session.isEmpty()) {
            deps.intents().dispatch(new Intent.SaveSession("", SessionSpec.fresh(name, root.dir().toString())));
        }
        forward.dispatch(new Intent.OpenSession(name, s.focused(), PanelId.random()));
        deps.intents().dispatch(new Intent.SessionCommand(name, prompt(root.dir(), tag)));
        upgrade = new Upgrade(tag, false);
        LOG.log(System.Logger.Level.INFO, "kit upgrade sent [tag=" + tag + ", root=" + root.dir() + ']');
    }

    /**
     * Follows the kit's session until it has reported, then offers the restarts; starts each restarted one once
     * stopped.
     */
    void render(final AppState s) {
        if (upgrade != null) {
            final SessionState kit = s.session(KitRoot.UPGRADE_SESSION).orElse(null);
            final Optional<Upgrade> next = upgrade.next(kit);
            if (next.isEmpty()) {
                final String tag = upgrade.tag();
                upgrade = null;
                final boolean answered = kit != null && kit.status().isUsable();
                final String error = kit == null ? "" : kit.lastTurnError();
                // told after this render, not inside it: a question asked here would run newer renders inside this one,
                // which then finishes with the state it started with
                Edt.later(() -> reported(tag, answered, error));
            } else {
                upgrade = next.get();
            }
        }
        for (final String name : List.copyOf(restarting)) {
            final SessionState x = s.session(name).orElse(null);
            if (x == null || x.status() == Status.FAILED) {
                restarting.remove(name);
            } else if (x.status() == Status.CLOSED) {
                restarting.remove(name);
                deps.intents().dispatch(new Intent.StartSession(name));
            }
        }
    }

    /** The sessions running on the old kit: every open one but the kit's own; busy ones are left to the user. */
    static List<String> toRestart(final AppState s) {
        return s.sessions().stream()
                .filter(x -> x.status() == Status.OPEN && !x.isBusy() && !x.name().equals(KitRoot.UPGRADE_SESSION))
                .map(SessionState::name).toList();
    }

    /** Stops each session; each starts again once it has stopped, resuming its conversation. */
    void restart(final List<String> names) {
        for (final String name : names) {
            restarting.add(name);
            deps.intents().dispatch(new Intent.StopSession(name));
        }
    }

    /** Reads the kit's version again, off the EDT. */
    void refresh() {
        UiErrands.start("kit-status", () -> show(deps.setup().status()));
    }

    /** Commits and pushes the brain, off the EDT; the notice names the commit, or why it failed. Never on its own. */
    void backUp() {
        deps.setup().root().brain()
                .ifPresent(brain -> backUp("Brain", brain, "brain-backup", () -> deps.setup().backUpBrain()));
    }

    /** Commits and pushes the kit's root, off the EDT, as {@link #backUp()} does the brain. */
    void backUpKit() {
        final KitRoot root = deps.setup().root();
        if (root.kit().isPresent()) {
            backUp("Kit", root.dir(), "kit-backup", () -> deps.setup().backUpKit());
        }
    }

    private void paint() {
        if (release == null) {
            return;
        }
        final KitRoot root = deps.setup().root();
        release.accept(root.kit().isEmpty() ? null : root.dir(),
                root.kit().isEmpty() ? "" : shown.version().newest().orElse(""));
    }

    /**
     * The kit's session has reported on the upgrade to {@code tag}: stopped first, or its turn failed with
     * {@code error}, it is told and nothing restarts; else the kit's version is read again, and only a kit now at
     * {@code tag} offers to restart the sessions running on the old one.
     */
    private void reported(final String tag, final boolean answered, final String error) {
        if (!answered || !error.isEmpty()) {
            refresh();
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN, !answered
                    ? "The kit's session stopped before it reported on the upgrade to " + tag
                    : "The kit's session reported an error on the upgrade to " + tag + ": " + error
                            + "; no session was restarted",
                    false, Notice.session(KitRoot.UPGRADE_SESSION)));
            return;
        }
        UiErrands.start("kit-status", () -> {
            final Setup.Status now = deps.setup().status();
            show(now);
            Edt.later(() -> offerRestarts(tag, now.version().shown()));
        });
    }

    /** Offers the restarts once the kit reads {@code version}, the release asked for; else says what it reads. */
    private void offerRestarts(final String tag, final String version) {
        if (!version.equals(tag)) {
            deps.intents().dispatch(new Intent.Notify(Notice.Level.WARN,
                    "The kit's session has reported on the upgrade to " + tag
                    + ", but the kit reads " + (version.isEmpty() ? "no version" : version)
                    + "; no session was restarted",
                    false, Notice.session(KitRoot.UPGRADE_SESSION)));
            return;
        }
        final List<String> names = toRestart(deps.state().get());
        if (names.isEmpty() || frame.get() == null) {
            return;
        }
        final Object[] options = {"Restart them", "Not now"};
        final int pick = JOptionPane.showOptionDialog(frame.get(), "The kit is at " + tag + ".\nRestart the "
                        + (names.size() == 1 ? "session" : names.size() + " sessions") + " running on the old kit ("
                        + String.join(", ", names)
                        + ")? Each resumes its conversation on the new kit; a session busy now is left as it is.",
                "Kit upgraded to " + tag, JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options,
                options[0]);
        if (pick == 0) {
            restart(names);
        }
    }

    private void backUp(final String what, final Path dir, final String thread, final Backup backup) {
        final String where = HomeDir.shorten(dir.toString());
        UiErrands.start(thread, () -> {
            try {
                final String done = backup.run();
                deps.intents()
                        .dispatch(new Intent.Notify(Notice.Level.INFO, what + " at " + where + ": " + done, false));
            } catch (final IOException | RuntimeException e) {
                deps.intents().dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                        "The " + what.toLowerCase(Locale.ROOT) + " at " + where
                        + " was not backed up: " + e.getMessage(), e));
            }
        });
    }

    /** An upgrade under way: the release asked for, and whether the kit's session has taken the prompt. */
    record Upgrade(String tag, boolean running) {

        /**
         * Where the upgrade is once the kit's session is in {@code session}'s state: waiting until the session takes
         * the prompt (a state rendered before the prompt was sent says nothing), then until its turn and the work it
         * left running have ended; empty once it has reported, or stopped.
         */
        Optional<Upgrade> next(final SessionState session) {
            final boolean working = session != null && (session.isBusy() || session.isWaiting());
            if (!running) {
                return Optional.of(working ? new Upgrade(tag, true) : this);
            }
            return working ? Optional.of(this) : Optional.empty();
        }
    }

    /** What a backup does: {@code IOException} when a step of git fails. */
    private interface Backup {
        String run() throws IOException;
    }
}
