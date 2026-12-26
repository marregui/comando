package dev.marregui.comando.ui.dialogs;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.panels.sessions.TabCard;

/**
 * The form the folder tabs' folders window and the kit jobs window show beside their list ({@link ListEditor}), and
 * the rows and message line of the connection and session dialog: labelled fields, each with its label, accessible
 * name and tooltip, outlined in red while it fails, and a message line under the fields naming the first that fails.
 * A row may also carry a muted hint line under its field and an ⓘ after its label that opens the sidebar's card with
 * the longer explanation. An instance holds one window's fields, or a part of them, and lays them out as rows; the
 * static parts build the list's cells, the window around the form and its buttons, alike in the folders and jobs
 * windows. EDT only.
 */
public final class FormRows {

    /** The ⓘ after a label that explains more; the sidebar's rows use the same mark. */
    private static final Icon INFO = Icons.get("info", 12);

    /** The space around a caption and its field in a dialog's own panel, in pixels. */
    private static final int PAD = 3;

    private final JPanel panel;
    /** The explanation behind a label's ⓘ: the sidebar's card, in its explaining form. */
    private final TabCard explainer;
    /** Whether each row keeps {@link #PAD} around it; else the rows fill the panel to its edges. */
    private final boolean padded;
    /** One line under the fields: what was refused or the first problem in red, else a note in grey. */
    private final JLabel message = Plain.only(new JLabel(" "));
    /** The inputs by key, outlined in red while they fail. */
    private final Map<String, JComponent> inputs = new HashMap<>();
    /** The labels by key, naming each input in the message line. */
    private final Map<String, String> labels = new HashMap<>();
    /** The next free grid row. */
    private int y;

    public FormRows() {
        this(new JPanel(new GridBagLayout()), new TabCard(), false);
    }

    /**
     * Rows padded in {@code panel}, laid out by a {@link GridBagLayout}, that explain themselves in {@code explainer},
     * which the other rows of the same window may share.
     */
    public FormRows(final JPanel panel, final TabCard explainer) {
        this(panel, explainer, true);
    }

    private FormRows(final JPanel panel, final TabCard explainer, final boolean padded) {
        this.panel = panel;
        this.explainer = explainer;
        this.padded = padded;
    }

    /** A cell renderer that lets {@code look} style each cell holding a {@code type}, and leaves the others plain. */
    public static <T> DefaultListCellRenderer cells(final Class<T> type, final Look<T> look) {
        return new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(final JList<?> l, final Object value, final int i,
                                                          final boolean sel, final boolean focus) {
                final JLabel c = (JLabel) super.getListCellRendererComponent(l, value, i, sel, focus);
                if (type.isInstance(value)) {
                    look.style(c, type.cast(value), i, sel);
                }
                return c;
            }
        };
    }

    /** Runs {@code store} on every change to the text of each of {@code fields}. */
    public static void onEdit(final Runnable store, final List<? extends JTextComponent> fields) {
        final DocumentListener listener = new DocumentListener() {
            @Override
            public void insertUpdate(final DocumentEvent e) {
                store.run();
            }

            @Override
            public void removeUpdate(final DocumentEvent e) {
                store.run();
            }

            @Override
            public void changedUpdate(final DocumentEvent e) {
                store.run();
            }
        };
        for (final JTextComponent f : fields) {
            f.getDocument().addDocumentListener(listener);
        }
    }

    /** {@code field} with {@code buttons} at its end, in that order. */
    public static JPanel withButton(final JComponent field, final JButton... buttons) {
        final JPanel p = new JPanel(new BorderLayout(4, 0));
        p.add(field, BorderLayout.CENTER);
        if (buttons.length == 1) {
            p.add(buttons[0], BorderLayout.EAST);
        } else {
            final JPanel end = new JPanel(new FlowLayout(FlowLayout.LEADING, 2, 0));
            for (final JButton b : buttons) {
                end.add(b);
            }
            p.add(end, BorderLayout.EAST);
        }
        return p;
    }

    /** A tool bar button showing icon {@code icon}, {@code tip} its tooltip and accessible name. */
    public static JButton tool(final String icon, final String tip) {
        return tool(new JButton(Icons.get(icon)), tip);
    }

    /** {@code b} as a tool bar button, {@code tip} its tooltip and accessible name. */
    public static JButton tool(final JButton b, final String tip) {
        b.putClientProperty("JButton.buttonType", "toolBarButton");
        b.setToolTipText(tip);
        b.getAccessibleContext().setAccessibleName(tip);
        return b;
    }

    /** The window's bottom: {@code cancel} and {@code save}, the default button, at its end; padded. */
    public static JPanel south(final JButton cancel, final JButton save) {
        save.putClientProperty("JButton.buttonType", "default");
        final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING, Theme.GAP, 0));
        buttons.add(cancel);
        buttons.add(save);
        final JPanel south = new JPanel(new BorderLayout());
        south.setBorder(BorderFactory.createEmptyBorder(0, Theme.PAD, Theme.PAD, Theme.PAD));
        south.add(buttons, BorderLayout.EAST);
        return south;
    }

    /**
     * Fills {@code dialog} with {@code editor} over {@code south}, hands Esc and the window's close to {@code cancel},
     * which decides whether it closes, and sizes it over {@code owner}.
     */
    public static void frame(final JDialog dialog, final Window owner, final JComponent editor, final JComponent south,
                             final Runnable cancel) {
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(final WindowEvent e) {
                cancel.run();
            }
        });
        final JPanel content = new JPanel(new BorderLayout());
        content.add(editor, BorderLayout.CENTER);
        content.add(south, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        final JComponent root = dialog.getRootPane();
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancel");
        root.getActionMap().put("cancel", new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                cancel.run();
            }
        });
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
    }

    /** The rows laid out so far. */
    public JPanel panel() {
        return panel;
    }

    /**
     * Adds a row: {@code label}, then {@code field}, which holds {@code input}, the component editing {@code key}; the
     * input explains it under the mouse with {@code tip}, takes the label as its accessible name, and the label points
     * at it. {@code hint}, when not empty, is a muted line under the field; {@code about}, when not empty, sits behind
     * an ⓘ after the label, which a click opens in the sidebar's card under the label, as the session form does;
     * without it the label explains with {@code tip} too.
     */
    public void row(final String label, final JComponent field, final JComponent input, final String key,
                    final String tip, final String hint, final String about) {
        final JLabel caption = labelled(label, field, key, hint, about);
        input.setToolTipText(tip);
        input.getAccessibleContext().setAccessibleName(label);
        if (!about.isEmpty()) {
            input.getAccessibleContext().setAccessibleDescription(about);
        } else {
            caption.setToolTipText(tip);
        }
        caption.setLabelFor(input);
        input(key, input, label);
    }

    /**
     * Adds a row as {@link #row(String, JComponent, JComponent, String, String, String, String)} does, for a
     * {@code field} that already has its tooltip and accessible name and is never outlined.
     */
    public void row(final String label, final JComponent field, final String key, final String hint,
                    final String about) {
        labelled(label, field, key, hint, about).setLabelFor(field);
    }

    /** The grid row after the last one, for a window that lays more under the rows. */
    public int nextRow() {
        return y;
    }

    /** Adds a read-only row: {@code label}, then {@code value}, named {@code label}; nothing to edit or outline. */
    public void fact(final String label, final JComponent value, final String tip) {
        caption(label, value).setToolTipText(tip);
        value.getAccessibleContext().setAccessibleName(label);
    }

    /** Takes {@code input}, editing {@code key}, among the outlined inputs, named {@code label} in the message line. */
    public void input(final String key, final JComponent input, final String label) {
        inputs.put(key, input);
        labels.put(key, label);
    }

    /**
     * Adds, under the rows, the message line, then {@code facts}, a muted line named {@code factsName}, and below them
     * the space that keeps the rows at the top.
     */
    public void footer(final JLabel facts, final String factsName) {
        final GridBagConstraints g = new GridBagConstraints();
        g.gridx = 1;
        g.gridy = y;
        g.anchor = GridBagConstraints.LINE_START;
        g.insets = new Insets(Theme.GAP, 0, 0, 0);
        message.getAccessibleContext().setAccessibleName("Problem");
        panel.add(message, g);
        g.gridy = y + 1;
        g.insets = new Insets(2, 0, 0, 0);
        facts.setForeground(Theme.MUTED_STRONG);
        facts.getAccessibleContext().setAccessibleName(factsName);
        panel.add(facts, g);
        g.gridy = y + 2;
        g.weighty = 1;
        panel.add(new JPanel(), g);
    }

    /**
     * Shows {@code problems} (by key): outlines in red the input of each whose text {@code marks} accepts, clearing the
     * others, and says in the message line {@code refused} when it is not empty, else the first problem as "Label:
     * why", else {@code note}; the line is red for what was refused or a problem {@code marks} accepts, grey otherwise.
     */
    public void show(final Map<String, String> problems, final Predicate<String> marks, final String refused,
                     final String note) {
        inputs.forEach((key, field) -> field.putClientProperty("JComponent.outline",
                problems.containsKey(key) && marks.test(problems.get(key)) ? "error" : null));
        final Map.Entry<String, String> first = problems.entrySet().stream().findFirst().orElse(null);
        final String text = !refused.isEmpty() ? refused
                : first != null ? labels.getOrDefault(first.getKey(), first.getKey()) + ": " + first.getValue() : note;
        message.setText(text.isEmpty() ? " " : Plain.text(text));
        final boolean red = !refused.isEmpty() || first != null && marks.test(first.getValue());
        message.setForeground(red ? Theme.DANGER : Theme.MUTED_STRONG);
    }

    /** The message line, for a window that places it itself instead of in {@link #footer}. */
    public JLabel message() {
        return message;
    }

    /** Says {@code text} in the message line, whole in its tooltip when the line cuts it; empty clears the line. */
    public void say(final Color color, final String text) {
        message.setForeground(color);
        message.setText(text.isEmpty() ? " " : text);
        message.setToolTipText(text.isEmpty() ? null : Plain.text(text));
    }

    /** Shows {@code about} under {@code caption}, or closes the card when it shows {@code key}'s already. */
    public void explain(final JLabel caption, final String key, final String label, final String about) {
        if (key.equals(explainer.shown())) {
            explainer.hide();
        } else {
            explainer.explain(key, caption, new Rectangle(0, 0, caption.getWidth(), caption.getHeight()), label, about);
        }
    }

    /** The message line's text, for tests. */
    @TestOnly
    public String messageShown() {
        return message.getText().strip();
    }

    // ---- the rows' parts

    /** The next row with its hint, and the ⓘ after its label when {@code about} says more; returns the label. */
    private JLabel labelled(final String label, final JComponent field, final String key, final String hint,
                            final String about) {
        final JLabel caption = caption(label, field);
        if (!about.isEmpty()) {
            explains(caption, key, label, about);
        }
        hint(key, hint);
        return caption;
    }

    /** The label of the next row and its {@code field} beside it, laid out; returns the label. */
    private JLabel caption(final String label, final JComponent field) {
        final int above = y == 0 ? 0 : 2;
        final GridBagConstraints g = new GridBagConstraints();
        g.gridx = 0;
        g.gridy = y;
        g.anchor = GridBagConstraints.LINE_END;
        g.insets = padded ? new Insets(PAD, PAD, 0, PAD) : new Insets(above, 0, 0, Theme.GAP);
        final JLabel caption = new JLabel(label);
        panel.add(caption, g);
        g.gridx = 1;
        g.anchor = GridBagConstraints.LINE_START;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.weightx = 1;
        g.insets = padded ? new Insets(PAD, PAD, 0, PAD) : new Insets(above, 0, 0, 0);
        panel.add(field, g);
        y++;
        return caption;
    }

    /** {@code hint} in a muted line under the last row's field, named {@code hint:key}; nothing when empty. */
    private void hint(final String key, final String hint) {
        if (hint.isEmpty()) {
            return;
        }
        // no width of its own: the fields set the column's width, and a hint never widens the form past the window
        final JLabel line = new JLabel(hint) {
            @Override
            public Dimension getPreferredSize() {
                return new Dimension(0, super.getPreferredSize().height);
            }
        };
        line.setName("hint:" + key);
        line.setToolTipText(hint);
        line.setForeground(Theme.MUTED);
        line.setFont(Theme.font(line.getFont(), Theme.TextSize.SMALL));
        final GridBagConstraints g = new GridBagConstraints();
        g.gridx = 1;
        g.gridy = y;
        g.anchor = GridBagConstraints.LINE_START;
        g.fill = GridBagConstraints.HORIZONTAL;
        g.insets = new Insets(0, Theme.SPACE_XS, 2, padded ? PAD : 0);
        panel.add(line, g);
        y++;
    }

    /**
     * The ⓘ after {@code caption}: a click shows {@code about} in the card under the label, a second click closes it,
     * and so does the pointer drifting off the label without reaching the card, or the card's close button.
     */
    private void explains(final JLabel caption, final String key, final String label, final String about) {
        caption.setIcon(INFO);
        caption.setHorizontalTextPosition(JLabel.LEADING);
        caption.setIconTextGap(4);
        caption.setName("about:" + key);
        caption.setToolTipText("What is " + label + "? Click the ⓘ");
        caption.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        caption.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(final MouseEvent e) {
                explain(caption, key, label, about);
            }

            @Override
            public void mouseEntered(final MouseEvent e) {
                if (key.equals(explainer.shown())) {
                    explainer.stay();
                }
            }

            @Override
            public void mouseExited(final MouseEvent e) {
                explainer.left();
            }
        });
    }

    /** Styles a list's cell for {@code value}, its place {@code index}, selected or not. */
    @FunctionalInterface
    public interface Look<T> {
        void style(JLabel cell, T value, int index, boolean selected);
    }
}
