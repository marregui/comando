package dev.marregui.comando.ui.dialogs.sessions;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRootPane;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.result.Formats;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.SessionState;
import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.overlay.Overlay;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * Lists the conversations stored on disk, newest first, and imports the selected ones as sessions that
 * resume them. Names come from the conversation's title, or its directory and id.
 */
public final class ImportSessionsDialog {

    private static final String[] COLUMNS = {"Title", "Directory", "Branch", "Last prompt", "Modified", "Size"};

    private final Window owner;
    private final JPanel content = new JPanel(new BorderLayout(0, Theme.GAP));
    private final JButton importButton = new JButton("Import selected");
    private final IntentSink intents;
    private final Supplier<List<StoredConversation>> catalogue;
    private final Model model = new Model();
    private final JTable table = new JTable(model);
    private final Overlay overlay = new Overlay(new JScrollPane(table));
    private final JTextField filter = new JTextField(24);
    private final JLabel info = new JLabel(" ");
    private JDialog dialog;
    private List<StoredConversation> all = List.of();
    /** What the filter looks in for each of {@link #all}, in lower case. */
    private List<String> searched = List.of();
    private Set<String> known = Set.of();
    private Set<String> knownNames = Set.of();

    public ImportSessionsDialog(final Window owner, final IntentSink intents,
            final Supplier<List<StoredConversation>> catalogue) {
        this.intents = intents;
        this.catalogue = catalogue;
        this.owner = owner;
        Theme.followWithoutWindow(content);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        // titles and prompts come from stored conversations: shown as text, never as HTML
        for (final Class<?> type : new Class<?>[]{Object.class, String.class}) {
            if (table.getDefaultRenderer(type) instanceof JComponent r) {
                Plain.only(r);
            }
        }
        table.setAutoCreateRowSorter(true);
        table.setRowHeight(Theme.rowHeight(table.getFontMetrics(table.getFont()).getHeight()));
        filter.putClientProperty("JTextField.placeholderText", "Filter by title, directory, branch or prompt");
        filter.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                applyFilter();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                applyFilter();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
                applyFilter();
            }
        });
        importButton.putClientProperty("JButton.buttonType", "default");
        importButton.addActionListener(_ -> importSelected());
        final JButton close = new JButton("Close");
        close.addActionListener(_ -> hide());
        final JPanel top = new JPanel(new BorderLayout(Theme.GAP, 0));
        top.add(filter, BorderLayout.CENTER);
        final JPanel south = new JPanel(new BorderLayout());
        info.setForeground(Theme.MUTED);
        final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(close);
        buttons.add(importButton);
        south.add(info, BorderLayout.CENTER);
        south.add(buttons, BorderLayout.EAST);
        content.setBorder(BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD, Theme.PAD, Theme.PAD));
        content.add(top, BorderLayout.NORTH);
        content.add(overlay, BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);
        content.setPreferredSize(new Dimension(1100, 560));
        final int[] widths = {220, 220, 120, 360, 80, 60};
        for (int i = 0; i < widths.length; i++) {
            table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
    }

    /** Opens the dialog and reads the stored conversations off the EDT; those already imported are marked ✓. */
    public void show(final AppState s) {
        if (dialog == null) {
            dialog = new JDialog(owner, "Import stored conversations");
            dialog.setContentPane(content);
            install(dialog.getRootPane());
            dialog.pack();
        }
        known = new HashSet<>();
        knownNames = new HashSet<>();
        for (final SessionState x : s.sessions()) {
            known.add(x.spec().claudeSessionId());
            knownNames.add(x.name());
        }
        overlay.showLoading("Reading stored conversations");
        if (!dialog.isVisible()) {
            dialog.setLocationRelativeTo(dialog.getOwner());
        }
        dialog.setVisible(true);
        UiErrands.start("read-conversations", () -> {
            try {
                final List<StoredConversation> read = catalogue.get();
                final List<String> texts = read.stream()
                        .map(c -> (c.title() + ' ' + c.cwd() + ' ' + c.branch() + ' ' + c.lastPrompt())
                                .toLowerCase(Locale.ROOT))
                        .toList();
                Edt.later(() -> {
                    all = read;
                    searched = texts;
                    applyFilter();
                    if (all.isEmpty()) {
                        overlay.showEmpty("No stored conversations found under "
                                + HomeDir.shorten(HomeDir.claudeDir().resolve("projects").toString()) + ".");
                    } else {
                        overlay.showContent();
                    }
                });
            } catch (final RuntimeException e) {
                Edt.later(() -> overlay.showError("Cannot read the conversations: " + e.getMessage()));
            }
        });
    }

    /** ⏎ imports the selection (or the only row the filter leaves); Esc closes. */
    void install(final JRootPane rootPane) {
        rootPane.setDefaultButton(importButton);
        rootPane.registerKeyboardAction(_ -> hide(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    /** The session name of {@code c}: its title, else its folder and the first 8 characters of its id; at most 48. */
    static String nameFor(final StoredConversation c) {
        final String base = c.title().isBlank()
                ? folderName(c.cwd()) + " " + c.sessionId().substring(0, Math.min(8, c.sessionId().length()))
                : c.title().strip();
        return base.length() > 48 ? base.substring(0, 48).strip() : base;
    }

    /** The last name of a conversation's folder; "session" for the root, an empty folder or one that is no path. */
    private static String folderName(final String cwd) {
        try {
            final Path name = Path.of(cwd).getFileName();
            return name == null || name.toString().isBlank() ? "session" : name.toString();
        } catch (final InvalidPathException _) {
            return "session";
        }
    }

    private static String uniqueName(final String base, final Set<String> taken) {
        String name = base;
        for (int i = 2; taken.contains(name); i++) {
            name = base + " " + i;
        }
        return name;
    }

    private void hide() {
        if (dialog != null) {
            dialog.setVisible(false);
        }
    }

    private void applyFilter() {
        final String q = filter.getText().strip().toLowerCase(Locale.ROOT);
        final List<StoredConversation> rows = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            if (q.isEmpty() || searched.get(i).contains(q)) {
                rows.add(all.get(i));
            }
        }
        model.rows = rows;
        model.fireTableDataChanged();
        info.setText(rows.size() + " of " + all.size() + " conversations; already imported ones are marked ✓");
    }

    private void importSelected() {
        int[] selected = table.getSelectedRows();
        if (selected.length == 0 && table.getRowCount() == 1) {
            selected = new int[]{0};
        }
        final List<SessionSpec> specs = new ArrayList<>();
        // a title equal to an existing session's name gets a number, so the import is not skipped as a duplicate
        final Set<String> names = new HashSet<>(knownNames);
        for (final int viewRow : selected) {
            final StoredConversation c = model.rows.get(table.convertRowIndexToModel(viewRow));
            final String name = uniqueName(nameFor(c), names);
            names.add(name);
            specs.add(SessionSpec.imported(name, c.cwd(), c.sessionId()));
        }
        if (!specs.isEmpty()) {
            intents.dispatch(new Intent.ImportSessions(specs));
            hide();
        }
    }

    private final class Model extends AbstractTableModel {
        List<StoredConversation> rows = List.of();

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(final int c) {
            return COLUMNS[c];
        }

        @Override
        public Object getValueAt(final int r, final int c) {
            final StoredConversation x = rows.get(r);
            return switch (c) {
                case 0 -> (known.contains(x.sessionId()) ? "✓ " : "")
                        + (x.title().isEmpty() ? x.sessionId() : x.title());
                case 1 -> Labels.shortPath(x.cwd());
                case 2 -> x.branch();
                case 3 -> x.lastPrompt();
                case 4 -> new Sortable(x.modifiedMillis(), Labels.ago(x.modifiedMillis(), System.currentTimeMillis()));
                default -> new Sortable(x.sizeBytes(), Formats.bytes(x.sizeBytes()));
            };
        }

        @Override
        public Class<?> getColumnClass(final int c) {
            return c >= 4 ? Sortable.class : String.class;
        }
    }

    /** A cell shown as text and sorted by its number: "3 h" before "2 d", "900 KB" before "2 MB". */
    record Sortable(long key, String text) implements Comparable<Sortable> {
        @Override
        public int compareTo(final Sortable o) {
            return Long.compare(key, o.key);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
