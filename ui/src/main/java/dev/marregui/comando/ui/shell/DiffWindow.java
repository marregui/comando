package dev.marregui.comando.ui.shell;

import java.awt.Component;
import java.awt.Dialog;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.KeyEvent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.SplitDiff;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.widgets.changes.ChangeEditor;

/**
 * A changed file compared with its {@code HEAD} version, side by side ({@link ChangeEditor}), in a window of its own
 * that floats over comando's: one window, reused for every file compared, so moving through the Changes view moves it
 * along. It takes the keyboard when a file is opened, not when it follows the selection. While it shows, the file is
 * read again every {@link #REREAD_MILLIS}, so edits made meanwhile (by a session, say) show where the user scrolled
 * to. Its edits are written every second, when it closes, when it moves to another file and when comando quits. F7
 * and ⇧F7 go to the next and the previous difference, ⌘⇧M switches a Markdown file to its rendered sides, Esc and ⌘W
 * close it.
 */
final class DiffWindow {

    /** How often the file shown is read again. */
    static final int REREAD_MILLIS = 3_000;
    /** How long quitting waits for the window's edits to be written. */
    static final Duration SAVE_AT_QUIT = Duration.ofSeconds(2);

    private static final System.Logger LOG = System.getLogger(DiffWindow.class.getName());

    private final Window owner;
    private final IntentSink intents;
    private final ResourceActions.Questions questions;
    private final Timer reread;
    private final ChangeEditor editor;
    /** Stops hearing the theme chosen. */
    private final Runnable stopHearingTheme;
    private JDialog dialog;

    /**
     * {@code reread} asks for the file shown again, every {@link #REREAD_MILLIS} while the window shows;
     * {@code writer} writes the file edited.
     */
    DiffWindow(final Window owner, final Runnable reread, final IntentSink intents, final ChangeEditor.Writer writer,
            final ResourceActions.Questions questions) {
        this.owner = owner;
        this.intents = intents;
        this.questions = questions;
        this.editor = new ChangeEditor(intents, writer, questions);
        editor.onGone(this::close);
        // macOS draws the window's close button with a dot while its document has unsaved changes
        editor.onModified(m -> {
            if (dialog != null) {
                dialog.getRootPane().putClientProperty("Window.documentModified", m);
            }
        });
        this.reread = new Timer(REREAD_MILLIS, _ -> {
            if (isShowing()) {
                reread.run();
            }
        });
        stopHearingTheme = Theme.followWithoutWindow(editor.component());
    }

    /** Whether a comparison is on screen. */
    boolean isShowing() {
        return dialog != null && dialog.isVisible();
    }

    /** Whether the comparison on screen is of {@code path} in {@code root}. */
    boolean shows(final String root, final String path) {
        return isShowing() && Objects.equals(editor.root(), root) && editor.change() != null
                && editor.change().path().equals(path);
    }

    String root() {
        return editor.root();
    }

    RepoStatus.FileChange change() {
        return editor.change();
    }

    SplitDiff diff() {
        return editor.diff();
    }

    ChangeEditor editor() {
        return editor;
    }

    boolean holds(final Component c) {
        return dialog != null && SwingUtilities.getWindowAncestor(c) == dialog;
    }

    /**
     * Shows {@code texts} as {@code ask} says: an opened file comes forward and takes the keyboard; a file the
     * selection moved to shows in place, after the one shown is saved; a file read again shows only while the window
     * still shows it, so a read asked for before the selection moved never takes the window back.
     */
    void show(final ChangeTexts texts, final ChangeAsk ask) {
        final RepoStatus.FileChange c = texts.change();
        if (ask == ChangeAsk.REFRESH && !shows(texts.root(), c.path())) {
            return;
        }
        if (isShowing() && texts.equals(editor.shown())) {
            if (ask == ChangeAsk.OPEN) {
                dialog.toFront();
            }
            return;
        }
        editor.show(texts, shows(texts.root(), c.path()));
        final JDialog d = dialog();
        d.setTitle(c.path() + " — compared with HEAD");
        if (!d.isVisible()) {
            place(d);
            d.setVisible(true);
            reread.restart();
        }
        if (ask == ChangeAsk.OPEN) {
            d.toFront();
            editor.diff().right().requestFocusInWindow();
        }
    }

    /** Hides the window; its edits are written as it hides. */
    void close() {
        if (dialog != null) {
            dialog.setVisible(false);
        }
    }

    /**
     * Drops the window's edits of {@code files}, changed elsewhere, and closes it when it shows one of them; a folder
     * stands for every file inside it. Completes, on any thread, once their writes under way have answered: a file
     * removed or rolled back before then can be written again by one of them.
     */
    CompletableFuture<Void> drop(final Collection<Path> files) {
        final CompletableFuture<Void> answered = editor.forget(files);
        final Path shown = editor.file();
        if (shown != null && files.stream().anyMatch(shown::startsWith)) {
            editor.discard();
            close();
        }
        return answered;
    }

    /**
     * {@link #drop}, then {@code then} on the event thread once the writes under way have ended, as
     * {@link ChangeEditor#afterWrites} says; {@code notDone} starts the notice of an ask not carried out.
     */
    void dropThen(final Collection<Path> files, final String notDone, final Runnable then) {
        editor.afterWrites(Set.copyOf(files), notDone, () -> drop(files), then);
    }

    /** As {@link #dropThen(Collection, String, Runnable)} for {@code paths} of the repository at {@code root}. */
    void dropThen(final String root, final Collection<String> paths, final String notDone, final Runnable then) {
        dropThen(paths.stream().map(Path.of(root)::resolve).toList(), notDone, then);
    }

    /**
     * Writes the window's edits, those of files it showed before among them, waiting at most {@link #SAVE_AT_QUIT}.
     * Edits not written by then are logged and told in a notice, whose text this returns; null when all were written,
     * or when the wait was interrupted.
     */
    String saveNow() {
        String problem;
        try {
            final String reason = editor.saveAll().get(SAVE_AT_QUIT.toMillis(), TimeUnit.MILLISECONDS);
            if (reason == null) {
                return null;
            }
            LOG.log(System.Logger.Level.WARNING, "cannot save the comparison window's edits [reason=" + reason + ']');
            problem = "Cannot save the comparison window's edits: " + reason;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return null;
        } catch (final ExecutionException | TimeoutException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot save the comparison window's edits in time", e);
            problem = "The comparison window's edits were not saved in time, and may be lost";
        }
        intents.dispatch(new Intent.Notify(Notice.Level.ERROR, problem, false));
        return problem;
    }

    /**
     * {@link #saveNow} for a quit the user asked for: edits not written are also told in a dialog, which the quit waits
     * for, as the closing window shows no more notices.
     */
    void saveAtQuit() {
        final String problem = saveNow();
        if (problem != null) {
            questions.ask(owner, Plain.text(problem), "Edits not saved", new Object[] {"Quit"});
        }
    }

    void dispose() {
        stopHearingTheme.run();
        reread.stop();
        editor.unmount();
        if (dialog != null) {
            dialog.dispose();
            dialog = null;
        }
    }

    private static void bind(final JComponent c, final KeyStroke key, final String name, final Runnable r) {
        c.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(key, name);
        c.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                r.run();
            }
        });
    }

    private JDialog dialog() {
        if (dialog != null) {
            return dialog;
        }
        final JDialog d = new JDialog(owner, "", Dialog.ModalityType.MODELESS);
        d.setDefaultCloseOperation(JDialog.HIDE_ON_CLOSE);
        d.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentHidden(final ComponentEvent e) {
                reread.stop();
                editor.save();
            }
        });
        d.setContentPane(editor.component());
        final JComponent root = d.getRootPane();
        final int shortcut = Platform.menuShortcutMask();
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "close", this::close);
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_W, shortcut), "close", this::close);
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_S, shortcut), "save", editor::save);
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_M, shortcut | KeyEvent.SHIFT_DOWN_MASK), "rendered",
                editor::toggleRendered);
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_F7, 0), "next", editor.diff()::next);
        bind(root, KeyStroke.getKeyStroke(KeyEvent.VK_F7, KeyEvent.SHIFT_DOWN_MASK), "previous",
                editor.diff()::previous);
        dialog = d;
        return d;
    }

    /** The first time: most of comando's window, centred on it. Later the user's own size and place stay. */
    private void place(final JDialog d) {
        if (d.getWidth() > 0) {
            return;
        }
        final Rectangle o = owner.getBounds();
        final int w = Math.max(800, (int) (o.width * 0.9));
        final int h = Math.max(500, (int) (o.height * 0.85));
        d.setBounds(o.x + (o.width - w) / 2, o.y + (o.height - h) / 2, w, h);
    }
}
