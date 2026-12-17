package dev.marregui.comando.ui.widgets.transcript.render;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The text selected in the transcript and its copy. The selection's two ends are each a box, its place among the boxes
 * placed in reading order, and a character; the boxes are placed again, lazily, whenever they move. Select-all selects
 * every box, laid out or not, and its copy reads the blocks' text ({@link Item#findTexts}), so it lays out nothing.
 * EDT only.
 */
final class TextSelection {

    /** Nothing of a box selected. */
    static final int[] NONE = {0, 0};

    private final Finder finder;
    private final List<Item> items;
    private final LazyLayout layout;
    private final Map<Item, Item> parentOf;
    // selection and find work on the boxes in reading order, rebuilt lazily
    private final List<Placed> placed = new ArrayList<>();

    /**
     * Select-all: every box is selected, laid out or not, so nothing is laid out for it; its text is read from the
     * blocks. A click that starts another selection ends it.
     */
    private boolean allSelected;
    private TextBox anchorBox;
    private int anchorChar;
    /** Where {@link #anchorBox} is in {@link #placed}, -1 when nothing is selected or until it is placed again. */
    private int anchorIndex = -1;
    /** Where each top-level item's boxes start in {@link #placed}; the last entry, one past the items, is its size. */
    private int[] firstBox = {0};
    private TextBox focusBox;
    private int focusChar;
    /** Where {@link #focusBox} is in {@link #placed}, -1 when nothing is selected or until it is placed again. */
    private int focusIndex = -1;
    /** One past the box {@link #indexOf} last found: boxes are painted in the order they were placed. */
    private int nextBox;
    /** Whether {@link #placed} holds the boxes as laid out now; when not, it is placed again before it is read. */
    private boolean placedNow;

    /**
     * Selects in {@code items}, the canvas's top-level items in order, whose nested items sit in {@code parentOf}; the
     * boxes placed also feed {@code finder} its marks.
     */
    TextSelection(
            final List<Item> items,
            final Map<Item, Item> parentOf,
            final LazyLayout layout,
            final Finder finder
    ) {
        this.items = items;
        this.parentOf = parentOf;
        this.layout = layout;
        this.finder = finder;
    }

    /**
     * Where the box at {@code (x, y)} is among the placed boxes, -1 when none, or with {@code nearest} the last box
     * starting above it; only what is shown is laid out for it, the rest stays with the idle pass.
     */
    int boxAt(final int x, final int y, final boolean nearest) {
        layout.layOutShown();
        ensurePlaced();
        int best = -1;
        for (int k = 0, n = placed.size(); k < n; k++) {
            final Placed p = placed.get(k);
            if (p.contains(x, y) && x >= p.x() - 4 && x <= p.x() + p.box().width() + 4) {
                return k;
            }
            if (nearest && p.y() <= y) {
                best = k;
            }
        }
        return best;
    }

    void clear() {
        allSelected = false;
        anchorBox = focusBox = null;
        anchorIndex = focusIndex = -1;
        anchorChar = focusChar = 0;
    }

    /** True when the selection is a single place: a press that selected nothing. */
    boolean collapsed() {
        return anchorBox == focusBox && anchorChar == focusChar;
    }

    /** Whatever a press selects next replaces select-all. */
    void endAll() {
        allSelected = false;
    }

    /** Places the boxes of the laid-out items in reading order, if they moved, and finds the selection's ends again. */
    void ensurePlaced() {
        if (placedNow) {
            return;
        }
        placed.clear();
        finder.startPlacing();
        final int n = items.size();
        if (firstBox.length != n + 1) {
            firstBox = new int[n + 1];
        }
        for (int i = 0; i < n; i++) {
            final int from = placed.size();
            firstBox[i] = from;
            if (items.get(i).laidOut()) {
                items.get(i).collect(TranscriptCanvas.PAD_X, layout.top(i), placed);
                finder.placed(i, placed.subList(from, placed.size()));
            }
        }
        firstBox[n] = placed.size();
        anchorIndex = -1;
        focusIndex = -1;
        for (int k = 0, m = placed.size(); k < m; k++) {
            final TextBox box = placed.get(k).box();
            if (box == anchorBox) {
                anchorIndex = k;
            }
            if (box == focusBox) {
                focusIndex = k;
            }
        }
        nextBox = 0;
        placedNow = true;
        // an end of the selection is no longer placed; with nothing selected both are -1 and this clears nothing
        if (!allSelected && (anchorIndex < 0 || focusIndex < 0)) {
            clear();
        }
    }

    /** Moves the selection's focus to the character {@code at} of the placed box {@code k}. */
    void extend(final int k, final int at) {
        focusBox = placed.get(k).box();
        focusIndex = k;
        focusChar = at;
    }

    /** True when the selection starts or ends in the items from {@code from} up to {@code to}, or runs across them. */
    boolean meets(final int from, final int to) {
        if (allSelected) {
            return true;
        }
        if (anchorBox == null && focusBox == null) {
            return false;
        }
        boolean before = false;
        boolean after = false;
        for (int i = 0; i < items.size(); i++) {
            if (selects(items.get(i))) {
                if (i >= from && i < to) {
                    return true;
                }
                before |= i < from;
                after |= i >= to;
            }
        }
        return before && after;
    }

    /** The placed box {@code k}, as {@link #boxAt} found it. */
    Placed placedAt(final int k) {
        return placed.get(k);
    }

    /**
     * The selection inside {@code box}, one of the boxes of the top-level item {@code item}; {@link #NONE} when that
     * item is -1, or when {@code box} is not among that item's placed boxes.
     */
    int[] range(final int item, final TextBox box) {
        if (allSelected) {
            return new int[]{0, box.length()};
        }
        if (anchorIndex < 0 || focusIndex < 0 || item < 0) {
            return NONE;
        }
        final int a = anchorIndex;
        final int f = focusIndex;
        final boolean forward = a < f || (a == f && anchorChar <= focusChar);
        final int startBox = forward ? a : f;
        final int endBox = forward ? f : a;
        final int from = firstBox[item];
        final int to = firstBox[item + 1];
        if (to <= startBox || from > endBox) {
            return NONE; // the item's boxes lie before or after the selection
        }
        final int i = indexOf(box, from, to);
        if (i < startBox || i > endBox) {
            return NONE;
        }
        final int startChar = forward ? anchorChar : focusChar;
        final int endChar = forward ? focusChar : anchorChar;
        return new int[]{i == startBox ? startChar : 0, i == endBox ? endChar : box.length()};
    }

    /** Selects every box of the conversation, laying out none. */
    void selectAll() {
        anchorBox = focusBox = null;
        anchorIndex = focusIndex = -1;
        allSelected = true;
    }

    /** Selects the word around the character {@code at} of the placed box {@code k}. */
    void selectWord(final int k, final int at) {
        final Placed p = placed.get(k);
        final String t = p.box().text();
        int s = Math.min(at, t.length());
        int e = s;
        while (s > 0 && Character.isLetterOrDigit(t.charAt(s - 1)) || s > 0 && t.charAt(s - 1) == '_') {
            s--;
        }
        while (e < t.length() && (Character.isLetterOrDigit(t.charAt(e)) || t.charAt(e) == '_')) {
            e++;
        }
        anchorBox = focusBox = p.box();
        anchorIndex = focusIndex = k;
        anchorChar = s;
        focusChar = e;
    }

    /** True when the selection starts or ends in {@code item}'s text. */
    boolean selects(final Item item) {
        if (anchorBox == null && focusBox == null || !item.laidOut()) {
            return false; // nothing selected, or never laid out, so never selected
        }
        final List<Placed> boxes = new ArrayList<>();
        item.collect(0, 0, boxes);
        for (int k = 0, n = boxes.size(); k < n; k++) {
            final TextBox box = boxes.get(k).box();
            if (box == anchorBox || box == focusBox) {
                return true;
            }
        }
        return false;
    }

    /** Starts a selection at the character {@code at} of the placed box {@code k}. */
    void start(final int k, final int at) {
        anchorBox = focusBox = placed.get(k).box();
        anchorIndex = focusIndex = k;
        anchorChar = focusChar = at;
    }

    /** True when a selection has been started. */
    boolean started() {
        return anchorBox != null;
    }

    /**
     * The selected text; boxes are joined by newlines. Empty when nothing is selected. After select-all, the text of
     * every box as the blocks give it ({@link Item#findTexts}), so copying all lays out nothing.
     */
    String text() {
        if (allSelected) {
            // each item's text read from its block, on every core: what lies far from the view needs no layout
            final String[] parts = new String[items.size()];
            Forks.each("transcript-copy", parts.length, i -> {
                final List<String> texts = new ArrayList<>();
                items.get(i).findTexts(texts);
                final StringBuilder sb = new StringBuilder();
                for (int k = 0, n = texts.size(); k < n; k++) {
                    if (!texts.get(k).isEmpty()) {
                        appendLine(sb, texts.get(k));
                    }
                }
                parts[i] = sb.toString();
            });
            final StringBuilder sb = new StringBuilder();
            for (final String part : parts) {
                if (!part.isEmpty()) {
                    appendLine(sb, part);
                }
            }
            return sb.toString();
        }
        if (anchorBox == null) {
            return "";
        }
        if (layout.behind()) {
            layout.ensureLaidOut(); // blocks appended since the last layout
        }
        ensurePlaced();
        final int a = anchorIndex;
        final int f = focusIndex;
        if (a < 0 || f < 0) {
            return "";
        }
        // the items between the selection's ends are selected whole: a laid-out one gives its boxes, one that is not
        // (scrolled past, or let go far from the view) its text as the blocks give it
        final int from = topIndex(placed.get(Math.min(a, f)).item());
        final int to = topIndex(placed.get(Math.max(a, f)).item());
        if (from < 0 || to < 0) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        final List<Placed> boxes = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            copy(i, items.get(i), sb, boxes, texts);
        }
        return sb.toString();
    }

    /** The boxes moved or went: they are placed again before they are next read, the selection's ends found again. */
    void unplace() {
        placedNow = false;
        anchorIndex = -1;
        focusIndex = -1;
    }

    private static void appendLine(final StringBuilder sb, final String text) {
        if (!sb.isEmpty()) {
            sb.append('\n');
        }
        sb.append(text);
    }

    /**
     * Adds what the selection takes of {@code item}: a laid-out item its boxes, one that is not its text as the blocks
     * give it; an open row step by step, as its steps below the view may not be laid out yet. {@code top} is the
     * top-level item that holds {@code item}.
     */
    private void copy(
            final int top,
            final Item item,
            final StringBuilder sb,
            final List<Placed> boxes,
            final List<String> texts
    ) {
        if (item instanceof Items.StepsItem row && row.isOpen() && row.laidOut()) {
            final List<Item> steps = row.children();
            for (int k = 0, n = steps.size(); k < n; k++) {
                copy(top, steps.get(k), sb, boxes, texts);
            }
        } else if (item.laidOut()) {
            boxes.clear();
            item.collect(0, 0, boxes);
            for (int k = 0, n = boxes.size(); k < n; k++) {
                final TextBox box = boxes.get(k).box();
                final int[] r = range(top, box);
                if (r[0] < r[1]) {
                    appendLine(sb, box.text().substring(r[0], r[1]));
                }
            }
        } else {
            texts.clear();
            item.findTexts(texts);
            for (int k = 0, n = texts.size(); k < n; k++) {
                if (!texts.get(k).isEmpty()) {
                    appendLine(sb, texts.get(k));
                }
            }
        }
    }

    /**
     * Where {@code box} is in {@link #placed}, looked for from {@code from} up to {@code to}; -1 when it is not there.
     * The search starts after the box found last, as an item paints its boxes in the order it placed them.
     */
    private int indexOf(final TextBox box, final int from, final int to) {
        final int start = nextBox > from && nextBox < to ? nextBox : from;
        for (int k = start; k < to; k++) {
            if (placed.get(k).box() == box) {
                nextBox = k + 1;
                return k;
            }
        }
        for (int k = from; k < start; k++) {
            if (placed.get(k).box() == box) {
                nextBox = k + 1;
                return k;
            }
        }
        return -1;
    }

    /** The index of the top-level item {@code item} sits in, at any depth. */
    private int topIndex(final Item item) {
        Item top = item;
        while (parentOf.get(top) != null) {
            top = parentOf.get(top);
        }
        return items.indexOf(top);
    }
}
