package dev.marregui.comando.ui.widgets.transcript.render;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Folds a turn's steps: a turn that ended with a report folds what it did before the report to one row, which opens and
 * closes with a click on it. The row stays open while a call of the turn works, and where the reader is. EDT only.
 */
final class StepFolding {

    private final Finder finder;
    /** The turns' steps held open by a call that still works: each closes when its last one ends. */
    private final List<Items.StepsItem> heldOpen = new ArrayList<>();
    private final List<Item> items;
    private final LazyLayout layout;
    private final Map<Item, Item> parentOf;
    private final Runnable restructured;
    private final TextSelection selection;

    /**
     * Folds in {@code items}, the canvas's top-level items in order, whose nested items sit in {@code parentOf};
     * {@code restructured} runs when rows closed or opened on their own, so the canvas lays out and paints again.
     */
    StepFolding(
            final List<Item> items,
            final Map<Item, Item> parentOf,
            final LazyLayout layout,
            final TextSelection selection,
            final Finder finder,
            final Runnable restructured
    ) {
        this.items = items;
        this.parentOf = parentOf;
        this.layout = layout;
        this.selection = selection;
        this.finder = finder;
        this.restructured = restructured;
    }

    void clear() {
        heldOpen.clear();
    }

    /** {@code card} started or ended: its row opens when it works, and rows with no call left working close. */
    void runningChanged(final Items.ToolItem card) {
        if (card.isActive()) {
            openRowOf(card);
        }
        if (!heldOpen.isEmpty()) {
            closeHeld();
        }
    }

    /** {@code turn}, just appended, ended its turn: the turn's report takes its frame and the steps before it fold. */
    void turnEnded(final Items.TurnItem turn) {
        final int report = frameReport();
        if (report >= 0 && !turn.cutShort()) {
            foldSteps(report, turn.tookMillis());
        }
    }

    /** The calls of folds held open may have ended: the folds with none left close, unless the reader is on them. */
    private void closeHeld() {
        boolean closed = false;
        for (int k = heldOpen.size() - 1; k >= 0; k--) {
            final Items.StepsItem fold = heldOpen.get(k);
            if (!fold.working()) {
                heldOpen.remove(k);
                final int i = items.indexOf(fold);
                if (!layout.readerOn(i, i + 1) && !selection.meets(i, i + 1)) {
                    fold.fold().follow(false);
                }
                if (!fold.isOpen()) {
                    fold.foldChanged();
                    fold.dropSteps();
                    finder.folded(fold);
                    closed = true;
                }
            }
        }
        if (closed) {
            restructured.run();
        }
    }

    /**
     * What the turn did before its report goes on one row: the items since its prompt, or since the turn before when
     * it has none here, once a call or a text is among them, as a row of hook notes is no shorter folded. A turn that
     * failed or was stopped has no conclusion to stand for its steps, and does not get here. The row stays open
     * while a call of the turn works, and where the reader is: on those items with the view away from the end, or with
     * the selection in or across them. Prompts stay at the top level, so going from prompt to prompt is unchanged.
     */
    private void foldSteps(final int report, final long tookMillis) {
        int from = report;
        boolean steps = false;
        while (from > 0 && !(items.get(from - 1) instanceof Items.PromptItem
                || items.get(from - 1) instanceof Items.TurnItem)) {
            from--;
            steps |= items.get(from) instanceof Items.ToolItem || items.get(from) instanceof Items.TextItem;
        }
        if (!steps) {
            return;
        }
        final boolean readerThere = layout.readerOn(from, report) || selection.meets(from, report);
        final List<Item> run = items.subList(from, report);
        final Items.StepsItem fold = new Items.StepsItem(List.copyOf(run), tookMillis);
        final boolean working = fold.working();
        fold.fold().follow(working || readerThere);
        run.clear();
        items.add(from, fold);
        final List<Item> children = fold.children();
        for (int k = 0, n = children.size(); k < n; k++) {
            parentOf.put(children.get(k), fold);
        }
        layout.spliceTops(from, report, fold);
        if (working) {
            heldOpen.add(fold);
        }
        if (!fold.isOpen()) {
            fold.dropSteps();
        }
        finder.folded(fold);
    }

    /**
     * The turn just ended: its last text, when nothing but notes, hooks or thinking came after it, is its report and
     * takes the report's frame. A turn that ended on a tool call or a prompt has none. Returns the report's place, -1
     * when there is none.
     */
    private int frameReport() {
        for (int i = items.size() - 2; i >= 0; i--) {
            final Item item = items.get(i);
            if (item instanceof Items.TextItem text) {
                text.report(true);
                return i;
            }
            if (!(item instanceof Items.NoteItem || item instanceof Items.HookGroupItem
                    || item instanceof Items.ThinkingItem)) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * {@code card} works, and the row its turn folded to closed before anyone knew: a rebuilt transcript reads the
     * session's open tasks after its blocks. The row opens as it would have held, unless it was held and the user
     * closed it; a row a find opened is held as well, so the next find does not close it over the working card.
     */
    private void openRowOf(final Items.ToolItem card) {
        Item top = card;
        while (parentOf.get(top) != null) {
            top = parentOf.get(top);
        }
        if (top instanceof Items.StepsItem fold && (!fold.isOpen() || fold.fold().revealed())
                && !heldOpen.contains(fold)) {
            fold.fold().follow(true);
            heldOpen.add(fold);
            fold.foldChanged();
            finder.folded(fold);
            restructured.run();
        }
    }
}
