package dev.marregui.comando.ui.dialogs;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;

import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * A list beside the selected row's fields, as the folder tabs' folders window and the kit jobs window show it. It
 * holds the rows, the selection, the Add and Remove buttons under the list, what was refused, and whether the rows
 * differ from the ones it started from; what a row's fields are, and what is wrong with them, its {@link Fields} say.
 * EDT only.
 *
 * @param <R> a row as edited, changed in place by {@link Fields#store}
 */
public final class ListEditor<R> {

    private final JButton add;
    private final JPanel body = new JPanel(new BorderLayout(Theme.GAP, Theme.GAP));
    private final Fields<R> fields;
    private final DefaultListModel<R> rows = new DefaultListModel<>();
    private final JList<R> list = new JList<>(rows);
    private final JButton remove;
    /** How many rows the list started with. */
    private final int started;
    private Runnable changed = () -> {
    };
    /** True while code fills the fields, so filling them is not taken for an edit. */
    private boolean loading;
    /** What was refused, said in the message line until a field is edited; empty when nothing. */
    private String refused = "";

    /** Edits {@code initial}; {@code addTip} and {@code removeTip} say what the two buttons do. */
    public ListEditor(final List<R> initial, final Fields<R> fields, final String addTip, final String removeTip) {
        this.fields = fields;
        rows.addAll(initial);
        started = initial.size();
        add = FormRows.tool("add", addTip);
        remove = FormRows.tool("close", removeTip);
        add.addActionListener(_ -> fields.add());
        remove.addActionListener(_ -> fields.remove());
    }

    /** Adds {@code row} after the others, selected. */
    public void append(final R row) {
        rows.addElement(row);
        selectAndLoad(rows.size() - 1);
    }

    /**
     * Lays the list, named {@code name}, its cells drawn by {@code renderer}, in a {@code size} square scroll pane
     * over Add, Remove and {@code more}, beside {@code form}; then selects the first row and fills the fields.
     */
    public void build(final String name, final int size, final ListCellRenderer<? super R> renderer,
                      final JComponent form, final JButton... more) {
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setCellRenderer(renderer);
        list.getAccessibleContext().setAccessibleName(name);
        list.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                load();
            }
        });
        final JScrollPane scroll = new JScrollPane(list);
        scroll.setPreferredSize(new Dimension(size, size));
        final JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEADING, 2, 0));
        bar.add(add);
        bar.add(remove);
        for (final JButton b : more) {
            bar.add(b);
        }
        final JPanel side = new JPanel(new BorderLayout(0, Theme.GAP));
        side.add(scroll, BorderLayout.CENTER);
        side.add(bar, BorderLayout.SOUTH);
        body.setBorder(BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD, Theme.PAD, Theme.PAD));
        body.add(side, BorderLayout.WEST);
        body.add(form, BorderLayout.CENTER);
        if (!rows.isEmpty()) {
            list.setSelectedIndex(0);
        }
        load();
    }

    public JComponent component() {
        return body;
    }

    /** Whether the list differs from the one it started from. */
    public boolean dirty() {
        if (rows.size() != started) {
            return true;
        }
        for (int i = 0; i < started; i++) {
            if (!fields.unchanged(i, rows.get(i))) {
                return true;
            }
        }
        return false;
    }

    public JList<R> list() {
        return list;
    }

    /** Fills the fields with the selected row's, then checks it. */
    public void load() {
        final R row = selected();
        loading = true;
        try {
            remove.setEnabled(row != null);
            fields.load(row);
        } finally {
            loading = false;
        }
        refresh();
    }

    /** Moves the selected row {@code by} places, within the list. */
    public void move(final int by) {
        final int i = list.getSelectedIndex();
        final int j = i + by;
        if (i < 0 || j < 0 || j >= rows.size()) {
            return;
        }
        rows.add(j, rows.remove(i));
        list.setSelectedIndex(j);
        refresh();
    }

    /** Runs {@code r} whenever the list, a field or what is known of a row changes. */
    public void onChange(final Runnable r) {
        changed = r;
    }

    /** Adds {@code first}, in its order, before the others, its first row selected; nothing when it is empty. */
    public void prepend(final List<R> first) {
        if (!first.isEmpty()) {
            rows.addAll(0, first);
            selectAndLoad(0);
        }
    }

    /** The problems of the row at {@code index}, by field; empty when it passes or the list has no such row. */
    public Map<String, String> problems(final int index) {
        return index >= 0 && index < rows.size() ? fields.problems(index) : Map.of();
    }

    /** The problems of every row that has some, by its place in the list. */
    public Map<Integer, Map<String, String>> problemsOfAll() {
        final Map<Integer, Map<String, String>> out = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            final Map<String, String> p = fields.problems(i);
            if (!p.isEmpty()) {
                out.put(i, p);
            }
        }
        return out;
    }

    /** Checks the selected row again, shows how it stands and marks the list. */
    public void refresh() {
        final int i = list.getSelectedIndex();
        fields.show(i, selected(), problems(i), refused);
        list.repaint();
        changed.run();
    }

    /** Says {@code why} something was refused, until a field is edited; empty takes back what was said. */
    public void refuse(final String why) {
        refused = why;
        refresh();
    }

    /** Takes the selected row out of the list; the next one is selected. */
    public void removeSelected() {
        final int i = list.getSelectedIndex();
        if (i < 0) {
            return;
        }
        rows.remove(i);
        if (!rows.isEmpty()) {
            list.setSelectedIndex(Math.min(i, rows.size() - 1));
        }
        load();
    }

    /** The rows in the list's order; a copy. */
    public List<R> rows() {
        return Collections.list(rows.elements());
    }

    /** Selects the first row {@code which} accepts, if any. */
    public void select(final Predicate<R> which) {
        for (int i = 0; i < rows.size(); i++) {
            if (which.test(rows.get(i))) {
                list.setSelectedIndex(i);
                return;
            }
        }
    }

    /** The selected row, or null. */
    public R selected() {
        return list.getSelectedValue();
    }

    /** A field was edited: takes the fields into the selected row, unless code is filling them. */
    public void store() {
        final R row = selected();
        if (loading || row == null) {
            return;
        }
        refused = "";
        fields.store(row);
        refresh();
    }

    /** Whether every row passes, so the list can be saved. */
    public boolean valid() {
        return problemsOfAll().isEmpty();
    }

    private void selectAndLoad(final int index) {
        list.setSelectedIndex(index);
        list.ensureIndexIsVisible(index);
        load();
    }

    /** The fields beside the list, and the rules of what they edit. */
    public interface Fields<R> {

        /** The Add button was pressed. */
        void add();

        /** The Remove button was pressed. */
        void remove();

        /** Fills the fields with {@code row}'s values; with null, none selected, they are empty and off. */
        void load(R row);

        /** Takes the fields into {@code row}. */
        void store(R row);

        /** What is wrong with the row at {@code index}, by field; empty when it passes. */
        Map<String, String> problems(int index);

        /** Whether {@code row}, at {@code index}, equals the one the list started with there. */
        boolean unchanged(int index, R row);

        /**
         * Shows the selected row's {@code problems}, what was {@code refused} (empty when nothing) and what else
         * follows from the row, and enables what applies; with none selected {@code index} is -1, {@code row} null.
         */
        void show(int index, R row, Map<String, String> problems, String refused);
    }
}
