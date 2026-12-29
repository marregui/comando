package dev.marregui.comando.ui.widgets.changes;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.BoundedRangeModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollBar;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.BadLocationException;

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.ui.contract.Unmountable;
import dev.marregui.comando.ui.kit.action.ResourceActions;
import dev.marregui.comando.ui.kit.action.ToolButton;
import dev.marregui.comando.ui.kit.async.Debouncer;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.format.KeyText;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.MarkdownPage;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.text.ReadyPage;
import dev.marregui.comando.ui.kit.text.RenderedMarkdown;
import dev.marregui.comando.ui.kit.text.SplitDiff;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.kit.vcs.RepoChanges;

/**
 * A changed file beside its {@code HEAD} version, the comparison window's body: the two texts side by side with their
 * differences, or, for Markdown, both rendered as a panel's preview renders them, level on the blocks both keep: a
 * block one side lacks leaves a gap there of its height, and the sides scroll together. The working tree's side may be
 * edited: the differences are worked out again as it changes, undo and redo go back and forth through every edit made
 * here (⌘Z, ⌘⇧Z), and the text is written every second while it has edits, and on leaving the file (another file,
 * closing the window, quitting comando); beside the side's title it says "edited" until written, then "saved". Edits
 * whose write failed as the window left their file are kept and written again every second until a write succeeds;
 * the file shown again meanwhile shows them, not yet written. Of several writes of a file only the newest one's answer
 * counts. Roll back, in that side's menu, puts {@code HEAD}'s text in its place, as one edit that undo takes back,
 * saves it and takes the file out of the index; a file {@code HEAD} does not have, or one git renamed, goes back
 * through git, its version to the Trash. Remove moves the file to the Trash, from the same menu. Both wait for the
 * writes of the file under way, which would bring the file back, at most {@link #DROP_BOUND}: past that nothing is
 * done, and while such a write is awaited neither can be asked again, a notice saying so. A read of the file while it
 * has edits not yet written is left unshown: the edits win. Markdown that cannot be rendered goes back to its texts, a
 * notice saying why. EDT only.
 */
public final class ChangeEditor implements Unmountable {

    /** How long the line match may take before the texts are compared as a whole. */
    public static final long DIFF_MILLIS = 2_000;
    /**
     * How long a rollback or a removal waits for the file's writes under way: a file is written in milliseconds, so
     * one unanswered by then is on a disk that hangs, and the user is told rather than left waiting.
     */
    public static final Duration DROP_BOUND = Duration.ofSeconds(5);
    /** How long typing pauses before the differences are worked out again. */
    static final int RECOMPARE_MILLIS = 250;
    /** How often edits are written while they wait. */
    static final int AUTOSAVE_MILLIS = 1_000;
    /**
     * How long a side's size must hold before the sides are laid level again. Unmeasured: longer than the 150 ms
     * {@link HtmlPane} waits to size its pictures again, so its redraw comes first.
     */
    static final int LEVEL_MILLIS = 200;
    /**
     * How many times gaps are moved in one levelling: the first opens every gap, the next take up what a gap's height
     * missed. A page of 50 blocks, rows and items came level within three.
     */
    static final int LEVEL_PASSES = 3;
    private static final System.Logger LOG = System.getLogger(ChangeEditor.class.getName());
    /** How far apart, in pixels, the same block may sit on the two sides: a gap of a pixel is no block's height. */
    private static final int LEVEL_SLACK = 1;
    /**
     * The actions of a text pane whose keys are taken for a scroll: a page up or down, and the caret moved up, down, to
     * the text's beginning or to its end, each also as it extends the selection. The caret's other moves, by a
     * character, a word or within the line, select all and the steps from link to link are not among them.
     */
    private static final Pattern SCROLL_ACTION =
            Pattern.compile("(selection-)?page-(up|down)|(caret|selection)-(up|down|begin|end)");
    private static final String NOT_ROLLED_BACK = "Not rolled back";
    private static final String NOT_REMOVED = "Not removed";
    private static final String SAVE_TIP = "Saved every second, and when this window or comando closes";

    private final IntentSink intents;
    private final Writer writer;
    private final Renderer renderer;
    private final ResourceActions.Questions questions;
    private final SplitDiff diff = new SplitDiff();
    private final RenderedMarkdown headRendered = new RenderedMarkdown();
    private final RenderedMarkdown treeRendered = new RenderedMarkdown();
    private final JLabel title = new JLabel();
    private final JLabel count = new JLabel();
    private final JLabel note = new JLabel("", SwingConstants.CENTER);
    private final CardLayout cards = new CardLayout();
    private final JPanel center = new JPanel(cards);
    private final JPanel body = new JPanel(new BorderLayout());
    private final JButton previous;
    private final JButton next;
    private final JMenuItem rollBack;
    private final JMenuItem remove;
    private final JButton mode;
    private final Debouncer recompare;
    private final Debouncer relevel;
    private final Timer autosave;
    /** Stops hearing the theme chosen; the window is gone. */
    private final Runnable stopHearingTheme;
    /** The gaps open on {@code HEAD}'s rendered side, in points, by the line of the block below each. */
    private final Map<Integer, Integer> headGaps = new HashMap<>();
    /** The gaps open on the working tree's rendered side. */
    private final Map<Integer, Integer> treeGaps = new HashMap<>();
    /** The edits being written, and those of files no longer shown whose write failed. */
    private final PendingWrites writes = new PendingWrites();
    /** Holds a rollback or a removal until the file's writes have ended. */
    private final WriteGate gate;

    /** Tells whether a file is a symbolic link, from the disk: asked off the EDT. */
    private Predicate<Path> links = Files::isSymbolicLink;
    private Runnable gone = () -> {
    };
    /** Hears whether edits wait to be written: the window marks itself modified while they do. */
    private Consumer<Boolean> modified = _ -> {
    };

    /** The texts on screen. */
    private ChangeTexts shown;
    private String root;
    private RepoStatus.FileChange change;
    /** The working tree's text as last read or written; null while a write is under way or failed. */
    private String saved = "";
    /** Whether the file is in the working tree, so the empty text of a removed file is not written. */
    private boolean onDisk;
    private boolean editable;
    private boolean markdown;
    /** Edits typed since the file was read or written. */
    private boolean edited;
    /** The rendered sides shown rather than the texts; kept from one Markdown file to the next. */
    private boolean rendering;
    /** True from another file's {@link #show} until its texts are on screen: the sides still hold the last file's. */
    private boolean arriving;
    /** True while code sets the texts, so setting them is not taken for an edit. */
    private boolean loading;
    /** True while one rendered side follows the other's scroll. */
    private boolean following;
    /**
     * Where the last render found each rendered side, to be shown again once the sides are level: until then a page
     * lacks its gaps and may be too short for the place. -1 once shown, and before the first render.
     */
    private int headPlace = -1;
    private int treePlace = -1;
    /** How many renders have not yet shown their place for the first time, in the event after their pages'. */
    private int placings;
    /** Whether the reader scrolled a rendered side, by wheel, bar or keys, since the sides were last rendered. */
    private boolean readerScrolled;
    /**
     * Whether one of those scrolls was on a bar, or by a key that moved the caret before the place was shown. The steps
     * a held bar repeats and the scroll to the caret come in events that are not the reader's input, so
     * {@link #readerMoved} lacks them: the view stays where they took it.
     */
    private boolean readerMovedUncounted;
    /**
     * How far the reader's own scrolls moved the rendered sides since they were last rendered: moves of the side
     * scrolled, made while the reader's input is dispatched. It goes for both sides, which move alike once level. The
     * page's own moves, the caret's scroll among them, are not in it.
     */
    private int readerMoved;
    /**
     * Whether that movement began at the end of a side, where a page too short for the place shows it on both until the
     * sides are level. From where the caret's scroll took the view it begins elsewhere.
     */
    private boolean readerMovedFromAnEnd;
    /**
     * Where each side's view was last put at an end since they were last rendered, by no scroll of the reader's: the
     * page may have grown below it before they scroll from there. -1 for none.
     */
    private int headEndShown = -1;
    private int treeEndShown = -1;
    /**
     * Where a thumb the reader placed, a link to a heading, or a key for the text's beginning or end put the sides
     * since they were last rendered, or the top the reader scrolled to from the end of a page too short for the place,
     * the reader's movement counted from there; -1 when none did.
     */
    private int readerPlaced = -1;
    /** Where each side's bar was last seen, so a move is measured from there. */
    private int headSeen;
    private int treeSeen;
    /** The heights of {@code HEAD}'s blocks as last levelled, by line: while they hold, the sides are level. */
    private Map<Integer, Integer> headHeights = Map.of();
    /** The heights of the working tree's blocks as last levelled. */
    private Map<Integer, Integer> treeHeights = Map.of();
    /** Where the blocks both sides keep sit on {@code HEAD}'s side, in order; empty until levelled. */
    private int[] headAnchors = {};
    /** Where those blocks sit on the working tree's side. */
    private int[] treeAnchors = {};
    /** Counts the comparisons asked for; only the newest is shown when its work ends. */
    private long asked;
    /** Counts the renders of the two sides asked for; only the newest's pages are shown. */
    private long rendersAsked;
    /** The sides on screen are not yet the pages asked for, so they are not of the comparison and are not levelled. */
    private boolean pagesAwaited;
    /** The next pages shown start from the top: a render that asked for it may be passed over by a newer one. */
    private boolean fromTop;
    private String counted = "";

    public ChangeEditor(final IntentSink intents, final Writer writer, final ResourceActions.Questions questions) {
        this(intents, writer, questions, MarkdownPage::render);
    }

    /** With what renders the Markdown sides; a test's may fail. */
    ChangeEditor(final IntentSink intents, final Writer writer, final ResourceActions.Questions questions,
                 final Renderer renderer) {
        this.intents = intents;
        this.writer = writer;
        this.questions = questions;
        this.renderer = renderer;
        gate = new WriteGate(intents, DROP_BOUND);
        previous = arrow("↑", KeyText.of("Previous difference (⇧F7)"), diff::previous);
        next = arrow("↓", "Next difference (F7)", diff::next);
        rollBack = IconMenus.item("Roll back to HEAD", "rollback", this::rollBack);
        remove = IconMenus.item("Move to the Trash…", "trash", this::remove);
        mode = ToolButton.of("preview", "", this::toggleRendered);
        recompare = new Debouncer(RECOMPARE_MILLIS, this::recompare);
        relevel = new Debouncer(LEVEL_MILLIS, this::level);
        autosave = new Timer(AUTOSAVE_MILLIS, _ -> {
            if (edited) {
                save();
            }
            writeUnsaved();
        });
        autosave.start();
        build();
        showMode();
        updateButtons();
        stopHearingTheme = Theme.onTint(this::shadeAgain);
    }

    public JComponent component() {
        return body;
    }

    /** What runs when the file shown goes: removed, or rolled back out of the working tree; the window closes. */
    public void onGone(final Runnable gone) {
        this.gone = gone;
    }

    public String root() {
        return root;
    }

    public RepoStatus.FileChange change() {
        return change;
    }

    public ChangeTexts shown() {
        return shown;
    }

    public SplitDiff diff() {
        return diff;
    }

    /** Whether edits typed here wait to be written. */
    public boolean edited() {
        return edited;
    }

    public boolean rendering() {
        return rendering;
    }

    /** What is said beside the working tree's title: edited, saved, not saved, or nothing. */
    public String status() {
        return diff.rightStatus();
    }

    /** Hears whether edits wait to be written. */
    public void onModified(final Consumer<Boolean> modified) {
        this.modified = modified;
    }

    /** Stops writing every second; the window is gone. */
    @Override
    public void unmount() {
        autosave.stop();
        recompare.stop();
        relevel.stop();
        stopHearingTheme.run();
    }

    /**
     * Shows {@code texts}. {@code again}: a new read of the file shown, which keeps the place the user scrolled to and
     * is left unshown while edits wait to be written; else another file, whose edits are written first. The comparison
     * is worked out off the event thread, at most {@link #DIFF_MILLIS} for the line match.
     */
    public void show(final ChangeTexts texts, final boolean again) {
        if (again && edited) {
            return;
        }
        if (!again) {
            save();
        }
        final RepoStatus.FileChange c = texts.change();
        // edits of this file not known to be on disk win over the text read from it
        final PendingWrites.Edits kept = writes.latest(Path.of(texts.root()).resolve(c.path()));
        final String after = kept == null ? texts.after() : kept.text();
        // a side not editable is shown afresh: whether it may be edited is found with the comparison
        final boolean same = again && editable && !arriving && texts.note().isEmpty()
                && diff.left().getText().equals(texts.before()) && diff.right().getText().equals(after);
        shown = texts;
        root = texts.root();
        change = c;
        saved = kept == null ? texts.after() : null;
        edited = false;
        arriving |= !again;
        if (!same) {
            say(Said.NOTHING);
        }
        onDisk = c.kind() != RepoStatus.Kind.DELETED;
        markdown = isMarkdown(c.path());
        // another file may be edited once its comparison shows; one read again stays as it was until then
        editable &= !arriving && texts.note().isEmpty();
        // the window's title names the file
        title.setText(Plain.text(RepoChanges.describe(c.kind()) + (c.from().isEmpty() ? "" : " from " + c.from())
                + "   · " + Labels.shortPath(texts.root())));
        title.setForeground(RepoChanges.color(c.kind()));
        if (!texts.note().isEmpty()) {
            // a comparison or a render still under way is of a text no longer shown
            asked++;
            rendersAsked++;
            arriving = false;
            note.setText(Plain.text(texts.note()));
            counted = "";
            cards.show(center, "note");
            showMode();
            updateButtons();
            return;
        }
        if (same) {
            // the texts on screen, as after a save or a change of kind: the caret, the place and the undo history stay
            showMode();
            updateButtons();
            return;
        }
        counted = "comparing…";
        updateButtons();
        if (arriving) {
            // what is typed now would be typed into the last file's text
            diff.editable(false);
        }
        final long mine = ++asked;
        final String before = texts.before();
        final Path file = file();
        final Predicate<Path> isLink = links;
        UiErrands.start("diff-compute", () -> {
            final boolean link = isLink.test(file);
            final SplitDiff.Model m = SplitDiff.compute(before, after, DIFF_MILLIS);
            Edt.later(() -> {
                if (mine == asked) {
                    apply(c, m, after, again, !link);
                }
            });
        });
    }

    /**
     * Writes the text as edited, when it was edited; completes with null once written (or when there was nothing to
     * write), else with why not, which a notice says too. A file removed from the working tree stays removed while its
     * text is empty.
     */
    public CompletableFuture<String> save() {
        if (!editable || !edited || change == null || arriving) {
            return CompletableFuture.completedFuture(null);
        }
        final String text = diff.right().getText();
        edited = false;
        updateButtons();
        if (text.equals(saved) || !onDisk && text.isEmpty() && !writes.underWay(file())) {
            say(text.equals(saved) ? Said.SAVED : Said.NOTHING);
            return CompletableFuture.completedFuture(null);
        }
        // until the write answers, the disk may hold either text
        saved = null;
        return write(new PendingWrites.Edits(root, change, text));
    }

    /**
     * Writes the edits of the file shown and every edit of another file still waiting to be written; completes with
     * null once all are written, those whose write was under way already included, else with why the first was not. For
     * quitting.
     */
    public CompletableFuture<String> saveAll() {
        save();
        writeUnsaved();
        final List<CompletableFuture<String>> answers = writes.answers();
        return CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new))
                .thenApply(_ -> answers.stream().map(CompletableFuture::join).filter(Objects::nonNull)
                        .findFirst().orElse(null));
    }

    /** Drops the edits not yet written, as when the file is rolled back or removed from elsewhere. */
    public void discard() {
        edited = false;
        if (change != null) {
            writes.forget(file());
        }
        updateButtons();
        say(Said.NOTHING);
    }

    /**
     * Drops the edits waiting to be written of {@code files}, changed elsewhere, and of every file inside one that is
     * a folder. Completes, on any thread, once the writes of them under way have answered: a file removed or rolled
     * back before then is written again.
     */
    public CompletableFuture<Void> forget(final Collection<Path> files) {
        return CompletableFuture.allOf(files.stream().flatMap(f -> writes.inside(f).stream()).map(writes::forget)
                .toArray(CompletableFuture[]::new));
    }

    /**
     * Runs {@code drop}, which drops the edits of {@code files}, then {@code then} once their writes under way have
     * ended, failed ones too; {@code drop} runs again before it, as more may have been typed meanwhile. A write that
     * has not ended within {@link #DROP_BOUND} can still bring its file back, so {@code then} does not run, now or
     * later: a notice that starts with {@code notDone} says why, and another how the write ended. Until a file's
     * writes have ended, a further call for it runs nothing, and a notice says so.
     */
    public void afterWrites(final Set<Path> files, final String notDone, final Runnable drop, final Runnable then) {
        gate.afterWrites(files, notDone, drop, then);
    }

    /** Switches a Markdown file between its texts compared and both sides rendered. */
    public void toggleRendered() {
        if (!markdown || shown == null || !shown.note().isEmpty()) {
            return;
        }
        rendering = !rendering;
        if (rendering) {
            renderSides(false);
        }
        cards.show(center, rendering ? "rendered" : "diff");
        showMode();
        updateButtons();
        if (!rendering) {
            diff.right().requestFocusInWindow();
        }
    }

    /** The file shown, in the working tree; null before the first. */
    public Path file() {
        return root == null ? null : Path.of(root).resolve(change.path());
    }

    /** For tests: what tells whether a file is a symbolic link, in place of the disk. */
    @TestOnly
    void linksToldBy(final Predicate<Path> links) {
        this.links = links;
    }

    /** For tests: whether the pages asked for are still being rendered. */
    @TestOnly
    boolean pagesAwaited() {
        return pagesAwaited;
    }

    /** For tests: levels the sides now, as when a side's size has held for {@link #LEVEL_MILLIS}. */
    @TestOnly
    void sizeHeld() {
        relevel.stop();
        level();
    }

    /** For tests: what the count beside the buttons says. */
    @TestOnly
    String countShown() {
        return count.getText();
    }

    /** For tests: what the header says of the file shown. */
    @TestOnly
    String titleShown() {
        return title.getText();
    }

    /** For tests: whether the switch to the rendered sides is offered, and whether Roll back and Remove are on. */
    @TestOnly
    boolean offered(final String action) {
        return switch (action) {
            case "rendered" -> mode.isVisible();
            case "rollback" -> rollBack.isEnabled();
            case "remove" -> remove.isEnabled();
            default -> throw new IllegalArgumentException(action);
        };
    }

    /** For tests: the rendered sides, HEAD's then the working tree's. */
    @TestOnly
    List<RenderedMarkdown> sides() {
        return List.of(headRendered, treeRendered);
    }

    void undo() {
        final RSyntaxTextArea r = diff.right();
        if (editable && r.canUndo()) {
            r.undoLastAction();
        }
        updateButtons();
    }

    void redo() {
        final RSyntaxTextArea r = diff.right();
        if (editable && r.canRedo()) {
            r.redoLastAction();
        }
        updateButtons();
    }

    /**
     * A changed or removed file whose text is shown takes {@code HEAD}'s text as one edit, which undo takes back, is
     * saved and leaves the index. Any other goes back through git, after a question: its version to the Trash, and a
     * file {@code HEAD} does not have, or a renamed one, leaves the window. Nothing is done while a rollback or a
     * removal of the file waits for its write.
     */
    void rollBack() {
        if (change == null) {
            return;
        }
        final RepoStatus.Kind kind = change.kind();
        final boolean inHead = kind == RepoStatus.Kind.MODIFIED || kind == RepoStatus.Kind.DELETED;
        if (inHead && arriving) {
            // not known yet whether its text may be edited
            return;
        }
        final Path file = file();
        if (gate.refuses(Set.of(file), NOT_ROLLED_BACK)) {
            return;
        }
        if (inHead && editable) {
            final RSyntaxTextArea r = diff.right();
            r.beginAtomicEdit();
            try {
                r.replaceRange(diff.left().getText(), 0, r.getDocument().getLength());
            } finally {
                r.endAtomicEdit();
            }
            if (renderedShown()) {
                renderSides(true);
            }
            save();
            intents.dispatch(new Intent.Unstage(root, List.of(change.path())));
            return;
        }
        final String name = file.getFileName().toString();
        final boolean leaves = !inHead && kind != RepoStatus.Kind.CONFLICTED;
        final Intent back = new Intent.RollBack(root, List.of(change));
        final String question = kind == RepoStatus.Kind.UNTRACKED || kind == RepoStatus.Kind.ADDED
                ? name + " is not in HEAD: rolling it back moves it to the Trash."
                : "Roll back " + name + " to HEAD? The version you have goes to the Trash.";
        if (questions.ask(body, question, "Roll back", new Object[] {"Roll back", "Cancel"}) != 0) {
            return;
        }
        afterWrites(Set.of(file), NOT_ROLLED_BACK, () -> dropEdits(file, leaves), () -> intents.dispatch(back));
    }

    /** Moves the file to the Trash, after a question; the window closes. */
    void remove() {
        if (change == null || change.kind() == RepoStatus.Kind.DELETED) {
            return;
        }
        final Path file = file();
        if (gate.refuses(Set.of(file), NOT_REMOVED)) {
            return;
        }
        final String name = file.getFileName().toString();
        final Intent away = new Intent.RemoveFiles(root, List.of(change.path()));
        if (questions.ask(body, "Move " + name + " to the Trash? It can be put back from there.", "Remove",
                new Object[] {"Move to Trash", "Cancel"}) != 0) {
            return;
        }
        afterWrites(Set.of(file), NOT_REMOVED, () -> dropEdits(file, true), () -> intents.dispatch(away));
    }

    /** The lines and words of one side that {@code m} found changed: the newer side's when {@code gained}. */
    static MarkdownHtml.Marks marks(final SplitDiff.Model m, final boolean gained) {
        final Set<Integer> lines = new HashSet<>();
        for (final SplitDiff.Chunk c : m.chunks()) {
            for (int i = gained ? c.rightStart() : c.leftStart(); i < (gained ? c.rightEnd() : c.leftEnd()); i++) {
                lines.add(i);
            }
        }
        return new MarkdownHtml.Marks(lines, gained ? m.rightWords() : m.leftWords(), gained);
    }

    /**
     * Where a scroll to {@code value} on one side falls on the other: at one of the blocks both keep, {@code here} on
     * this side and {@code there} on the other, at that block; between two, the same share of the way. Each end of the
     * scroll is one more such place, so with no block the position is the same share of the length. A block past what
     * either side can scroll to, or out of order, is passed over.
     */
    static int across(final int[] here, final int[] there, final int value, final int fromSpan, final int toSpan) {
        if (fromSpan <= 0) {
            return 0;
        }
        int x = 0;
        int y = 0;
        for (int i = 0; i <= here.length; i++) {
            final int nextX = i < here.length ? here[i] : fromSpan;
            final int nextY = i < here.length ? there[i] : toSpan;
            if (nextX > x && nextX <= fromSpan && nextY >= y && nextY <= toSpan) {
                if (value <= nextX) {
                    return y + (int) Math.round((value - x) * (double) (nextY - y) / (nextX - x));
                }
                x = nextX;
                y = nextY;
            }
        }
        return toSpan;
    }

    /**
     * Runs {@code r} on {@code key} while {@code c} has the keyboard; the Changes view's tree binds its keys so too.
     */
    static void bind(final JComponent c, final KeyStroke key, final String name, final Runnable r) {
        c.getInputMap(JComponent.WHEN_FOCUSED).put(key, name);
        c.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                r.run();
            }
        });
    }

    /**
     * Brings a block {@code by} points back to its match: out of the gap above the block on the {@code lower} side as
     * far as there is one, the rest into the gap above its match on the {@code higher} side.
     */
    private static void moveGap(final Map<Integer, Integer> lower, final int lowerLine,
                                final Map<Integer, Integer> higher, final int higherLine, final int by) {
        final int open = lower.getOrDefault(lowerLine, 0);
        final int taken = Math.min(open, by);
        if (open == taken) {
            lower.remove(lowerLine);
        } else {
            lower.put(lowerLine, open - taken);
        }
        if (by > taken) {
            higher.merge(higherLine, by - taken, Integer::sum);
        }
    }

    private static boolean isMarkdown(final String path) {
        final String p = path.toLowerCase(Locale.ROOT);
        return p.endsWith(".md") || p.endsWith(".markdown");
    }

    /** Why a write that ended with {@code failure} was not made, as its notice says it. */
    private static String reason(final Throwable failure) {
        return (failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure)
                .toString();
    }

    private static int span(final BoundedRangeModel m) {
        return m.getMaximum() - m.getExtent() - m.getMinimum();
    }

    private static JButton arrow(final String text, final String tip, final Runnable r) {
        final JButton b = new JButton(text);
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        b.setToolTipText(tip);
        b.getAccessibleContext().setAccessibleName(tip);
        b.setFocusable(false);
        b.addActionListener(_ -> r.run());
        return b;
    }

    private static JComponent titled(final String name, final JComponent c) {
        final JPanel p = new JPanel(new BorderLayout());
        final JLabel l = new JLabel(name);
        l.setForeground(Theme.MUTED_STRONG);
        l.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        p.add(l, BorderLayout.NORTH);
        p.add(c, BorderLayout.CENTER);
        return p;
    }

    /**
     * Shows a comparison worked out for {@code c}, whose working tree's side is {@code after} and may be edited when
     * {@code writable}.
     */
    private void apply(final RepoStatus.FileChange c, final SplitDiff.Model m, final String after,
                       final boolean again, final boolean writable) {
        final PendingWrites.Edits newest = writes.latest(file());
        if (!arriving && (edited || newest != null && !newest.text().equals(after))) {
            // typed while the file read again was compared: the edits win
            recompare.request();
            return;
        }
        arriving = false;
        edited = false;
        editable = writable && m.compared();
        if (!m.compared()) {
            // not editable here: edits whose write failed wait to be written as they did
            rendersAsked++;
            note.setText(Plain.text(m.note()));
            counted = "";
            cards.show(center, "note");
            showMode();
            updateButtons();
            return;
        }
        loading = true;
        try {
            diff.show(c.path(), "HEAD" + (c.from().isEmpty() ? "" : " · " + c.from()), "Working tree", m, again);
            diff.editable(editable);
            diff.right().discardAllEdits();
        } finally {
            loading = false;
        }
        count(m);
        if (writes.underWay(file())) {
            say(Said.EDITED);
        } else if (editable && writes.take(file()) != null) {
            edited = true;
            say(Said.FAILED);
        }
        showMode();
        if (renderedShown()) {
            renderSides(again);
        }
        cards.show(center, renderedShown() ? "rendered" : "diff");
        updateButtons();
    }

    private void count(final SplitDiff.Model m) {
        final int n = m.chunks().size();
        counted = (n == 0 ? "no differences" : n == 1 ? "1 difference" : n + " differences")
                + (m.note().isEmpty() ? "" : " · " + m.note());
    }

    /** The differences of the text as edited, once typing pauses; dropped when more was typed meanwhile. */
    private void recompare() {
        if (shown == null || !shown.note().isEmpty() || arriving) {
            return;
        }
        final long mine = ++asked;
        final String before = diff.left().getText();
        final String after = diff.right().getText();
        UiErrands.start("diff-compute", () -> {
            final SplitDiff.Model m = SplitDiff.compute(before, after, DIFF_MILLIS);
            Edt.later(() -> {
                if (mine == asked) {
                    diff.remark(m);
                    count(m);
                    if (renderedShown()) {
                        renderSides(true);
                    }
                    updateButtons();
                }
            });
        });
    }

    /** Writes {@code edits}, the newest of their file; completes with null once written, else with why not. */
    private CompletableFuture<String> write(final PendingWrites.Edits edits) {
        final CompletableFuture<String> answer = writer.write(edits.file(), edits.text()).handle((reason, failure) -> {
            if (failure == null) {
                return reason;
            }
            LOG.log(System.Logger.Level.WARNING, "a write ended with an exception [file=" + edits.file() + ']',
                    failure);
            return reason(failure);
        });
        final long number = writes.begin(edits, answer);
        gate.began(edits.file(), answer);
        answer.thenAccept(reason -> Edt.later(() -> answered(number, edits, reason)));
        return answer;
    }

    /** Takes the answer of a write; one that a newer write of the file followed changes nothing on screen. */
    private void answered(final long number, final PendingWrites.Edits edits, final String reason) {
        final boolean here = edits.file().equals(file());
        if (here && reason == null) {
            onDisk = true;
        }
        if (!writes.answered(number, edits, reason == null)) {
            return;
        }
        if (reason != null) {
            intents.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                    "Cannot save " + edits.file().getFileName() + ": " + reason, null));
            if (here && editable && !arriving) {
                // the side holds these edits or newer ones; those of a file not on screen wait in the pending writes
                writes.take(edits.file());
                edited = true;
                updateButtons();
                say(Said.FAILED);
            }
            return;
        }
        if (here) {
            saved = edits.text();
            if (shown.note().isEmpty()) {
                shown = new ChangeTexts(edits.root(), change, shown.before(), edits.text(), "");
            }
            if (!edited && !arriving) {
                say(Said.SAVED);
            }
        }
    }

    /**
     * Drops the edits of {@code file}, those whose write may yet fail included: they are not written again. The file
     * still shown goes from the window when it {@code leaves} the working tree.
     */
    private void dropEdits(final Path file, final boolean leaves) {
        writes.forget(file);
        if (file.equals(file())) {
            discard();
            if (leaves) {
                gone.run();
            }
        }
    }

    /**
     * Writes again the edits of files no longer shown whose write failed; one that succeeds is done, one that fails
     * again waits for the next second, with a notice as each failed write of the file shown has.
     */
    private void writeUnsaved() {
        for (final PendingWrites.Edits edits : writes.waiting()) {
            write(edits);
        }
    }

    private void say(final Said said) {
        switch (said) {
            case NOTHING -> diff.rightStatus("", Theme.MUTED, SAVE_TIP);
            case EDITED -> diff.rightStatus("● edited", Theme.ATTENTION, SAVE_TIP);
            case SAVED -> diff.rightStatus("✓ saved", Theme.OK, SAVE_TIP);
            case FAILED -> diff.rightStatus("✗ not saved", Theme.DANGER,
                    "Writing the file failed; the notice says why, and it is tried again");
        }
        modified.accept(said == Said.EDITED || said == Said.FAILED);
    }

    /** Whether the rendered sides show: chosen, and the file is Markdown. */
    private boolean renderedShown() {
        return rendering && markdown;
    }

    /**
     * Renders both sides, each shaded as its text is: the blocks whose lines the comparison found changed, and the
     * words inside them, red on {@code HEAD}'s side, green on the working tree's. Without a comparison of the texts
     * shown, not yet worked out or refused for a line too long, nothing is shaded and nothing lies level: the sides
     * scroll by the share of their length. With one, they scroll by the same distance until they are level. The view
     * stays where it was when {@code keepPlace}, else starts from the top. Rendering runs off the EDT and only the
     * newest pages are shown; levelling follows in events of its own. Sides that cannot be rendered give way to the
     * texts.
     */
    private void renderSides(final boolean keepPlace) {
        final Path file = file();
        final Path folder = file.getParent();
        final String before = diff.left().getText();
        final String after = diff.right().getText();
        final boolean current = comparisonShown();
        final MarkdownHtml.Marks lost = current ? marks(diff.model(), false) : MarkdownHtml.Marks.NONE;
        final MarkdownHtml.Marks gained = current ? marks(diff.model(), true) : MarkdownHtml.Marks.NONE;
        final MarkdownHtml.Anchors anchors = current ? MarkdownHtml.Anchors.gaps(Map.of()) : MarkdownHtml.Anchors.NONE;
        fromTop |= !keepPlace;
        pagesAwaited = true;
        final long mine = ++rendersAsked;
        UiErrands.start("changes-render", () -> {
            final MarkdownPage head;
            final MarkdownPage tree;
            try {
                head = renderer.render(before, folder, lost, anchors);
                tree = renderer.render(after, folder, gained, anchors);
            } catch (final RuntimeException | StackOverflowError e) {
                Edt.later(() -> {
                    if (mine == rendersAsked && renderedShown() && !arriving) {
                        notRendered(file, e);
                    }
                });
                return;
            }
            Edt.later(() -> {
                // texts that changed meanwhile are compared again, which renders them
                final BooleanSupplier wanted = () -> mine == rendersAsked && renderedShown()
                        && before.equals(diff.left().getText()) && after.equals(diff.right().getText());
                if (wanted.getAsBoolean()) {
                    // both sides change in one event, a long one once it is built
                    headRendered.pane().prepare(head, headReady -> treeRendered.pane().prepare(tree, treeReady -> {
                        if (wanted.getAsBoolean()) {
                            showSides(headReady, treeReady);
                        }
                    }));
                }
            });
        });
    }

    /** Goes back to the texts of {@code file}, whose sides could not be rendered: they would show an older page. */
    private void notRendered(final Path file, final Throwable failure) {
        rendering = false;
        pagesAwaited = false;
        cards.show(center, "diff");
        showMode();
        updateButtons();
        intents.dispatch(Intent.Notify.logged(LOG, Notice.Level.ERROR,
                "Cannot show " + file.getFileName() + " rendered, its texts are shown: " + failure, failure));
    }

    private void showSides(final ReadyPage head, final ReadyPage tree) {
        final boolean keepPlace = !fromTop;
        fromTop = false;
        pagesAwaited = false;
        final JScrollBar headBar = headRendered.scroll().getVerticalScrollBar();
        final JScrollBar treeBar = treeRendered.scroll().getVerticalScrollBar();
        // asked before the pages change: a side whose view has not yet been put back is not where its bar says
        headPlace = keepPlace ? placeOf(headRendered, headPlace) : 0;
        treePlace = keepPlace ? placeOf(treeRendered, treePlace) : 0;
        headGaps.clear();
        treeGaps.clear();
        headHeights = Map.of();
        treeHeights = Map.of();
        headAnchors = new int[0];
        treeAnchors = new int[0];
        headRendered.show(head);
        treeRendered.show(tree);
        // a new page shows its top, and opening a gap keeps the view where it is: the view goes back once they are
        // open, unless the reader scrolled meanwhile, whose place wins
        readerScrolled = false;
        readerMovedUncounted = false;
        readerMoved = 0;
        readerMovedFromAnEnd = false;
        headEndShown = -1;
        treeEndShown = -1;
        readerPlaced = -1;
        placings++;
        // levelling starts behind the events the render queued, the new page's first layout and paint among them: a
        // scroll queued while they ran comes before the first gap opens, which keeps the place it scrolled to. The
        // place, the top for a page that starts there, is shown before then, so a scroll made while the sides level
        // starts from it, and a page drawn again meanwhile keeps it
        Edt.later(() -> {
            // a side the reader scrolled before the place is shown again, before or after the caret's scroll moved it:
            // the place, or where the reader placed the thumb, plus how far the reader moved it
            placings--;
            if (!backAtHeading()) {
                keep(headBar, movedFrom(headPlace), treeBar, movedFrom(treePlace));
            }
            Edt.later(this::level);
        });
    }

    /**
     * The reader's place on {@code side}: the one the last render still waits to show, {@code waiting}, with the
     * reader's movement since, unless it is negative; else where the page keeps its view.
     */
    private int placeOf(final RenderedMarkdown side, final int waiting) {
        return waiting >= 0 && !readerMovedUncounted ? movedFrom(waiting) : side.pane().keptPlace();
    }

    /** Where the reader is who was at {@code place} when the sides were last rendered. */
    private int movedFrom(final int place) {
        return (readerPlaced >= 0 ? readerPlaced : place) + readerMoved;
    }

    /**
     * Shows the last render's place, moved as the reader scrolled it since, now that the sides are level and as long as
     * the place needs. Until the event that shows it for the first time has run, it is shown again there. A reader
     * taken to a heading since the render stays at the heading.
     */
    private void showPlace() {
        if (headPlace >= 0 && !readerMovedUncounted && !backAtHeading()) {
            final JScrollBar headBar = headRendered.scroll().getVerticalScrollBar();
            final JScrollBar treeBar = treeRendered.scroll().getVerticalScrollBar();
            // a page too short for the place showed it nearer the top: a reader who scrolled to the top from there is
            // at the top, not that far above the place
            final boolean top = placings == 0 && readerMoved < 0 && headBar.getValue() == 0 && treeBar.getValue() == 0;
            final int headAt = top ? 0 : readerScrolled ? movedFrom(headPlace) : headPlace;
            final int treeAt = top ? 0 : readerScrolled ? movedFrom(treePlace) : treePlace;
            // the gaps just opened lengthen the pages, which are laid out in a later event: shorter, they would cut
            // the place
            headRendered.scroll().getViewport().doLayout();
            treeRendered.scroll().getViewport().doLayout();
            headBar.setValue(headAt);
            treeBar.setValue(treeAt);
            headRendered.pane().viewPlaced();
            treeRendered.pane().viewPlaced();
        }
        if (placings == 0) {
            headPlace = -1;
            treePlace = -1;
        }
    }

    /**
     * Whether the reader was taken to a heading since the sides were last rendered and scrolled no further. A view
     * the caret's scroll took from there goes back first, and a waiting put-back keeps the heading from now on.
     */
    private boolean backAtHeading() {
        if (!atHeading() && readerPlaced >= 0 && readerMoved == 0) {
            keep(headRendered.scroll().getVerticalScrollBar(), readerPlaced,
                    treeRendered.scroll().getVerticalScrollBar(), readerPlaced);
        }
        if (!atHeading()) {
            return false;
        }
        headRendered.pane().viewPlaced();
        treeRendered.pane().viewPlaced();
        return true;
    }

    /** Whether the reader was taken to a heading of either side and its view is there. */
    private boolean atHeading() {
        return headRendered.pane().isAtHeading() || treeRendered.pane().isAtHeading();
    }

    /** Puts each side's view at its place, neither following the other: until the sides level, no block lies level. */
    private void keep(final JScrollBar headBar, final int headAt, final JScrollBar treeBar, final int treeAt) {
        following = true;
        try {
            headBar.setValue(headAt);
            treeBar.setValue(treeAt);
        } finally {
            following = false;
        }
        headRendered.pane().viewPlaced();
        treeRendered.pane().viewPlaced();
    }

    /** Whether the comparison worked out is of the texts shown. */
    private boolean comparisonShown() {
        final SplitDiff.Model m = diff.model();
        return m.compared() && m.before().equals(diff.left().getText()) && m.after().equals(diff.right().getText());
    }

    /**
     * Lays the rendered sides level: measures where the blocks both keep sit, and opens a gap above each that sits
     * higher than its match. A block one side lacks is what stands between, so the gap is that block's height. What a
     * gap's height missed is taken up by measuring again; a later change of width or a picture arriving, by coming back
     * here. A page with no size yet is levelled once it has one.
     */
    private void level() {
        level(LEVEL_PASSES);
    }

    /**
     * The passes of levelling, each in an event of its own: each draws a page again, and on a long page the passes in
     * one event would hold the EDT past its budget. A pass waits for the pages the one before it drew, which takes some
     * events for a long page. {@code passes} are left.
     */
    private void level(final int passes) {
        headRendered.pane().whenBuilt(() -> treeRendered.pane().whenBuilt(() -> {
            if (levelled(passes)) {
                showPlace();
            } else {
                Edt.later(() -> level(passes - 1));
            }
        }));
    }

    /** One pass of levelling, one of {@code passes} left; true when no other is needed. */
    private boolean levelled(final int passes) {
        if (!renderedShown() || pagesAwaited || !comparisonShown()) {
            return true;
        }
        final HtmlPane head = headRendered.pane();
        final HtmlPane tree = treeRendered.pane();
        final NavigableMap<Integer, Integer> a = head.anchorHeights();
        final NavigableMap<Integer, Integer> b = tree.anchorHeights();
        if (a.isEmpty() || b.isEmpty() || (a.equals(headHeights) && b.equals(treeHeights))) {
            return true;
        }
        final int end = MarkdownHtml.Anchors.END;
        final List<SplitDiff.Pair> pairs =
                new ArrayList<>(SplitDiff.pairs(diff.model().chunks(), a.headMap(end).keySet(), b.keySet()));
        pairs.add(new SplitDiff.Pair(end, end));
        final Map<Integer, Integer> headBefore = Map.copyOf(headGaps);
        final Map<Integer, Integer> treeBefore = Map.copyOf(treeGaps);
        if (passes > 0 && moveGaps(pairs, a, b)) {
            if (!headGaps.equals(headBefore)) {
                head.anchors(MarkdownHtml.Anchors.gaps(headGaps));
            }
            if (!treeGaps.equals(treeBefore)) {
                tree.anchors(MarkdownHtml.Anchors.gaps(treeGaps));
            }
            return false;
        }
        headHeights = a;
        treeHeights = b;
        headAnchors = pairs.stream().mapToInt(p -> a.get(p.left())).toArray();
        treeAnchors = pairs.stream().mapToInt(p -> b.get(p.right())).toArray();
        // a side that went along with its heading as the pages changed took the other by where the blocks were before
        final BoundedRangeModel headBar = headRendered.scroll().getVerticalScrollBar().getModel();
        final BoundedRangeModel treeBar = treeRendered.scroll().getVerticalScrollBar().getModel();
        if (head.isAtHeading()) {
            follow(headBar, treeBar);
        } else if (tree.isAtHeading()) {
            follow(treeBar, headBar);
        }
        return true;
    }

    /**
     * Moves the gaps so each of {@code pairs} sits level, from the top of the page, given the heights {@code a} and
     * {@code b} measured with the gaps as they stand; false when each already is.
     */
    private boolean moveGaps(final List<SplitDiff.Pair> pairs, final Map<Integer, Integer> a,
                             final Map<Integer, Integer> b) {
        // how far the gaps moved so far have lowered HEAD's side against the working tree's
        int moved = 0;
        boolean any = false;
        for (final SplitDiff.Pair p : pairs) {
            final int apart = a.get(p.left()) - b.get(p.right()) + moved;
            if (Math.abs(apart) > LEVEL_SLACK) {
                if (apart > 0) {
                    moveGap(headGaps, p.left(), treeGaps, p.right(), apart);
                } else {
                    moveGap(treeGaps, p.right(), headGaps, p.left(), -apart);
                }
                moved -= apart;
                any = true;
            }
        }
        return any;
    }

    /** The theme chosen shades the comparison on screen: the texts' marks and the rendered sides are drawn again. */
    private void shadeAgain() {
        diff.remark(diff.model());
        headRendered.pane().followTheme();
        treeRendered.pane().followTheme();
    }

    private void showMode() {
        mode.setVisible(markdown && shown != null && shown.note().isEmpty());
        mode.setIcon(Icons.get(rendering ? "edit" : "preview"));
        final String tip = KeyText.of(
                rendering ? "Compare and edit the texts (⌘⇧M)" : "Show both sides rendered (⌘⇧M)");
        mode.setToolTipText(tip);
        mode.getAccessibleContext().setAccessibleName(rendering ? "Compare the texts" : "Show rendered");
    }

    private void updateButtons() {
        final boolean text = shown != null && shown.note().isEmpty() && !renderedShown();
        previous.setEnabled(text);
        next.setEnabled(text);
        rollBack.setEnabled(change != null);
        remove.setEnabled(change != null && change.kind() != RepoStatus.Kind.DELETED);
        count.setText(counted);
    }

    private void build() {
        final JPanel top = new JPanel(new BorderLayout());
        top.setBorder(BorderFactory.createEmptyBorder(Theme.SPACE_S, Theme.SPACE_M, Theme.SPACE_S, Theme.SPACE_S));
        title.setFont(title.getFont().deriveFont(Font.BOLD));
        top.add(title, BorderLayout.CENTER);
        final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        count.setForeground(Theme.MUTED_STRONG);
        count.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, Theme.SPACE_S));
        buttons.add(count);
        for (final JButton b : List.of(previous, next, mode)) {
            buttons.add(b);
        }
        top.add(buttons, BorderLayout.EAST);
        note.setForeground(Theme.MUTED_STRONG);
        center.add(diff.component(), "diff");
        center.add(rendered(), "rendered");
        center.add(note, "note");
        body.add(top, BorderLayout.NORTH);
        body.add(center, BorderLayout.CENTER);

        diff.right().getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                typed();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                typed();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
            }
        });
        final JPopupMenu menu = diff.right().getPopupMenu();
        if (menu != null) {
            menu.addSeparator();
            menu.add(rollBack);
            menu.add(remove);
        }
        final int shortcut = Platform.menuShortcutMask();
        bind(diff.right(), KeyStroke.getKeyStroke(KeyEvent.VK_Z, shortcut), "comando-undo", this::undo);
        bind(diff.right(), KeyStroke.getKeyStroke(KeyEvent.VK_Z, shortcut | KeyEvent.SHIFT_DOWN_MASK), "comando-redo",
                this::redo);
        bind(diff.right(), KeyStroke.getKeyStroke(KeyEvent.VK_Y, shortcut), "comando-redo", this::redo);
    }

    private void typed() {
        if (loading) {
            return;
        }
        edited = true;
        recompare.request();
        updateButtons();
        say(Said.EDITED);
        // the undo manager hears of the edit after the document's listeners: Undo is offered once it has
        Edt.later(this::updateButtons);
    }

    /** The two rendered sides, each titled, scrolled together on the blocks both keep. */
    private JComponent rendered() {
        final JPanel sides = new JPanel(new GridLayout(1, 2, 1, 0));
        sides.setBackground(Theme.CARD_BORDER);
        sides.add(titled("HEAD", headRendered.component()));
        sides.add(titled("Working tree", treeRendered.component()));
        final BoundedRangeModel a = headRendered.scroll().getVerticalScrollBar().getModel();
        final BoundedRangeModel b = treeRendered.scroll().getVerticalScrollBar().getModel();
        headSeen = a.getValue();
        treeSeen = b.getValue();
        a.addChangeListener(_ -> {
            final int now = a.getValue();
            final int seen = headSeen;
            headSeen = now;
            if (countReaderMove(seen, now, headEndShown)) {
                headEndShown = now;
            }
            if (now != seen || !staysAsItsLengthChanges(headRendered)) {
                follow(a, b);
            }
        });
        b.addChangeListener(_ -> {
            final int now = b.getValue();
            final int seen = treeSeen;
            treeSeen = now;
            if (countReaderMove(seen, now, treeEndShown)) {
                treeEndShown = now;
            }
            if (now != seen || !staysAsItsLengthChanges(treeRendered)) {
                follow(b, a);
            }
        });
        // the reader's own scrolls, told from the moves levelling makes: a scroll by wheel or trackpad, on the bar, or
        // by the keys taken for one, on the page, which holds the keyboard; any other key is no scroll
        final MouseAdapter onBar = new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                readerScrolled = true;
                readerMovedUncounted = true;
            }
        };
        final KeyAdapter onKeys = new KeyAdapter() {
            @Override
            public void keyPressed(final KeyEvent e) {
                if (scrollsThePage(e)) {
                    readerScrolled = true;
                }
            }
        };
        for (final RenderedMarkdown side : List.of(headRendered, treeRendered)) {
            side.scroll().addMouseWheelListener(_ -> readerScrolled = true);
            side.scroll().getVerticalScrollBar().addMouseListener(onBar);
            side.pane().addKeyListener(onKeys);
            side.pane().addCaretListener(_ -> followCaret(side));
        }
        // first shown, at another width, or grown by the pictures that arrived: the blocks have moved
        final ComponentAdapter resized = new ComponentAdapter() {
            @Override
            public void componentResized(final ComponentEvent e) {
                relevel.request();
            }
        };
        headRendered.pane().addComponentListener(resized);
        treeRendered.pane().addComponentListener(resized);
        return sides;
    }

    /**
     * Has the view follow the caret a key has just moved on {@code side} while the place waits to be shown: the caret's
     * own scroll comes in a later event, which does not count as the reader's. A key that leaves the caret where it is,
     * or in view, scrolls nothing. A view not yet back at the place is not where the reader sees the caret from: the
     * caret's own scroll is left to come once it is.
     */
    private void followCaret(final RenderedMarkdown side) {
        final HtmlPane pane = side.pane();
        if (headPlace < 0 || !(EventQueue.getCurrentEvent() instanceof KeyEvent key) || !scrollsThePage(key)
                || scrollsByAPage(key)) {
            return;
        }
        final BoundedRangeModel bar = side.scroll().getVerticalScrollBar().getModel();
        if (placings > 0 || bar.getValue() != Math.min(pane.keptPlace(), span(bar))) {
            readerMovedUncounted = true;
            return;
        }
        final int caret = pane.getCaretPosition();
        // a step up or down that finds no line puts the caret at -1
        if (caret < 0) {
            return;
        }
        try {
            final Rectangle2D at = pane.modelToView2D(caret);
            if (at != null) {
                pane.scrollRectToVisible(at.getBounds());
            }
        } catch (final BadLocationException e) {
            throw new IllegalStateException("cannot find the caret [caret=" + caret + ", length="
                    + pane.getDocument().getLength() + ']', e);
        }
    }

    /**
     * Counts a side's move from {@code seen} to {@code now} when the reader made it, on that side; its view was last
     * put at an end at {@code endShown}. True when the reader did not make the move and it puts the view at an end.
     */
    private boolean countReaderMove(final int seen, final int now, final int endShown) {
        // a press that only sets the bar adjusting moves nothing
        if (!following && now != seen && EventQueue.getCurrentEvent() instanceof InputEvent input) {
            // a click or a key that is no scroll moves the view by following a link to a heading
            if (HtmlPane.placesTheThumb(input) || input.getID() == MouseEvent.MOUSE_CLICKED
                    || input instanceof KeyEvent key && !scrollsByAStep(key)) {
                readerPlaced = now;
                readerMoved = 0;
            } else {
                readerMovedFromAnEnd |= readerMoved == 0 && (seen == endShown || atAnEnd(seen));
                readerMoved += now - seen;
                if (now == 0 && readerMovedFromAnEnd && readerPlaced < 0) {
                    readerPlaced = 0;
                    readerMoved = 0;
                }
            }
            return false;
        }
        return now != seen && now > 0 && atAnEnd(now);
    }

    /** Whether {@code place} is as far down as one of the sides goes. */
    private boolean atAnEnd(final int place) {
        return place == span(headRendered.scroll().getVerticalScrollBar().getModel())
                || place == span(treeRendered.scroll().getVerticalScrollBar().getModel());
    }

    /**
     * Whether {@code key} is taken for a scroll of a rendered side: Page Up, Page Down, Up, Down, Home or End, with
     * any modifiers, or a key the look and feel binds to a {@link #SCROLL_ACTION}, as it does the keypad's Up and Down,
     * and on macOS Ctrl+V, Ctrl+N and Ctrl+P.
     */
    private boolean scrollsThePage(final KeyEvent key) {
        return switch (key.getKeyCode()) {
            case KeyEvent.VK_PAGE_UP, KeyEvent.VK_PAGE_DOWN, KeyEvent.VK_UP, KeyEvent.VK_DOWN, KeyEvent.VK_HOME,
                 KeyEvent.VK_END -> true;
            default -> SCROLL_ACTION.matcher(actionOf(key)).matches();
        };
    }

    /** Whether {@code key} scrolls by a page, in its own event; the caret's keys scroll in a later one. */
    private boolean scrollsByAPage(final KeyEvent key) {
        final String action = actionOf(key);
        return key.getKeyCode() == KeyEvent.VK_PAGE_UP || key.getKeyCode() == KeyEvent.VK_PAGE_DOWN
                || action.endsWith("page-up") || action.endsWith("page-down");
    }

    /** Whether {@code key} scrolls from where the view is, not to the text's beginning or end. */
    private boolean scrollsByAStep(final KeyEvent key) {
        final String action = actionOf(key);
        return scrollsThePage(key) && !action.endsWith("-begin") && !action.endsWith("-end");
    }

    /** The name of the action a rendered side binds {@code key} to, the same on both sides; empty when none. */
    private String actionOf(final KeyEvent key) {
        return headRendered.pane().getInputMap().get(KeyStroke.getKeyStrokeForEvent(key)) instanceof String name
                ? name : "";
    }

    /**
     * Whether the other side stays where it is when {@code side}'s page only grows or shrinks. Sides not compared
     * follow each other by the share of their length, which is another at the same place then. Compared, the blocks say
     * where the other side belongs, which a page levelled again may have moved; but a page laid out before its view is
     * put back is still at its caret, no place of the reader's.
     */
    private boolean staysAsItsLengthChanges(final RenderedMarkdown side) {
        return side.pane().awaitsPutBack() || headAnchors.length == 0 && !comparisonShown();
    }

    private void follow(final BoundedRangeModel from, final BoundedRangeModel to) {
        final boolean fromHead = from == headRendered.scroll().getVerticalScrollBar().getModel();
        // a side drawn again scrolls to its caret and back: the other, taken along, would lose a scroll the reader
        // makes on it meanwhile
        if (following || (fromHead ? headRendered : treeRendered).pane().movedByItsChange()) {
            return;
        }
        following = true;
        try {
            final int value = from.getValue() - from.getMinimum();
            final int[] here = fromHead ? headAnchors : treeAnchors;
            final int[] there = fromHead ? treeAnchors : headAnchors;
            // sides compared but not yet level have no block to go by, and a block one side lacks makes a share of the
            // length another place: the same distance down both. Sides not compared go by that share, end to end
            final boolean levelling = here.length == 0 && comparisonShown();
            to.setValue(to.getMinimum()
                    + (levelling ? value : across(here, there, value, span(from), span(to))));
            // the reader's input moved this side by following, not by a scroll of its own: a side drawn again
            // that waits to be put back keeps the place followed to, and does not add the way there to its own
            (fromHead ? treeRendered : headRendered).pane().viewPlaced();
        } finally {
            following = false;
        }
    }

    /** Writes a file's text; completes with null once written, or with why it was not. */
    @FunctionalInterface
    public interface Writer {
        CompletableFuture<String> write(Path file, String text);
    }

    /** Renders one Markdown side, off the EDT. */
    @FunctionalInterface
    interface Renderer {
        MarkdownPage render(String markdown, Path folder, MarkdownHtml.Marks marks, MarkdownHtml.Anchors anchors);
    }

    /** What the working tree's side says of its edits. */
    private enum Said { NOTHING, EDITED, SAVED, FAILED }
}
