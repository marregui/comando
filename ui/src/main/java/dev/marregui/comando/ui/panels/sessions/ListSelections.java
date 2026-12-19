package dev.marregui.comando.ui.panels.sessions;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import javax.swing.DefaultListModel;
import javax.swing.DefaultListSelectionModel;
import javax.swing.JList;
import javax.swing.ListSelectionModel;

import dev.marregui.comando.core.state.SessionState;



/**
 * A sidebar list's selection: kept by name while the list's rows change under it, and the band put on one row.
 */
final class ListSelections {

    private ListSelections() {
    }

    /** Selects the first row of {@code list} that {@code which} accepts; with none, no row. */
    static <T> void band(final JList<T> list, final Predicate<T> which) {
        for (int i = 0; i < list.getModel().getSize(); i++) {
            if (which.test(list.getModel().getElementAt(i))) {
                list.setSelectedIndex(i);
                return;
            }
        }
        list.clearSelection();
    }

    /**
     * Shows {@code items} in {@code list}, its selection kept by name: every selected row still listed stays selected
     * wherever it moved, and so do the range's anchor and lead, so a render between two clicks that pick rows drops
     * none and a ⇧-click still extends from where the range started.
     */
    static <T> void sync(final DefaultListModel<T> model, final List<T> items, final JList<T> list) {
        final ListSelectionModel selection = list.getSelectionModel();
        final Set<String> selected =
                Set.copyOf(list.getSelectedValuesList().stream().map(ListSelections::name).toList());
        final String anchor = nameAt(model, selection.getAnchorSelectionIndex());
        final String lead = nameAt(model, selection.getLeadSelectionIndex());
        if (model.size() != items.size()) {
            model.clear();
            model.addAll(items);
        } else {
            for (int i = 0; i < items.size(); i++) {
                if (!Objects.equals(model.get(i), items.get(i))) {
                    model.set(i, items.get(i));
                }
            }
        }
        final int[] kept =
                IntStream.range(0, model.size()).filter(i -> selected.contains(name(model.get(i)))).toArray();
        if (kept.length == 0) {
            return;
        }
        if (!Arrays.equals(kept, list.getSelectedIndices())) {
            list.setSelectedIndices(kept);
        }
        final int a = indexOf(model, anchor);
        if (a >= 0 && a != selection.getAnchorSelectionIndex()) {
            selection.setAnchorSelectionIndex(a);
        }
        final int l = indexOf(model, lead);
        if (l >= 0 && l != selection.getLeadSelectionIndex() && selection instanceof DefaultListSelectionModel d) {
            // moves the lead alone: setLeadSelectionIndex would select or clear the rows from the anchor to it
            d.moveLeadSelectionIndex(l);
        }
    }

    /** The name of {@code model}'s row at {@code index}; null for none, as an anchor or lead of no selection. */
    private static <T> String nameAt(final DefaultListModel<T> model, final int index) {
        return index >= 0 && index < model.size() ? name(model.get(index)) : null;
    }

    /** The index of {@code model}'s row named {@code name}; -1 for none. */
    private static <T> int indexOf(final DefaultListModel<T> model, final String name) {
        for (int i = 0; name != null && i < model.size(); i++) {
            if (name(model.get(i)).equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private static String name(final Object o) {
        return o instanceof SessionState s ? s.name() : String.valueOf(o);
    }
}
