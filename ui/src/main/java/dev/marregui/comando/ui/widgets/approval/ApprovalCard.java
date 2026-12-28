package dev.marregui.comando.ui.widgets.approval;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import javax.swing.AbstractAction;
import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.InputMap;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.Border;
import javax.swing.text.JTextComponent;

import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PermissionRules;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.format.Json;
import dev.marregui.comando.ui.kit.format.Labels;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.Diffs;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * One approval as a card of the {@link ApprovalInbox}: who asks for what, the {@link ApprovalBody} of its kind, and the
 * buttons and keys that answer it. A question's body is a {@link QuestionsBody}, whose answers the card reads.
 */
final class ApprovalCard extends JPanel {

    private static final int MENU = Platform.menuShortcutMask();

    private final Approval approval;
    private final ApprovalInbox inbox;
    private final JTextField note = new JTextField(28);
    private final JLabel age = Plain.only(new JLabel());
    /** The space under the card. */
    private final Component gap = Box.createVerticalStrut(Theme.GAP);
    /** The questions and their answers; null for any other kind. */
    private final QuestionsBody questions;
    /** The rules "For session" and "Always" add; null for anything but a tool call. */
    private final PermissionRules.Rules rules;
    /** {@link #rules} in plain words, as the card says them; empty for anything but a tool call. */
    private final String scope;
    /**
     * The Always confirmation: its text wrapped on lines of its own, its buttons on a row below. One flowing row
     * reports the height of one line while its buttons wrap below it, out of the card.
     */
    private final JPanel confirm = new JPanel();
    private final JTextArea confirmText = wrapped();
    private final JLabel choose = Plain.only(new JLabel("Choose an answer"));

    private JButton primaryButton;
    /** Whether a first L asked for the second, at {@link #armedAtNanos}. */
    private boolean armedByKey;
    /** The inbox's monotonic time at the first L; read only while {@link #armedByKey}. */
    private long armedAtNanos;
    /** Whether a click on Always asked for the confirmation, which waits without a deadline. */
    private boolean armedByClick;
    private Timer disarm;

    ApprovalCard(
            final Approval a,
            final ApprovalInbox inbox,
            final BiFunction<String, Function<String, String>, PermissionRules.Rules> ruleSource
    ) {
        this.approval = a;
        this.inbox = inbox;
        setName("approval-" + a.id());
        final JsonNode in = Json.parse(a.inputJson());
        this.rules = a.kind() == ApprovalKind.TOOL
                ? ruleSource.apply(a.toolName(), k -> in.path(k).asString("")) : null;
        this.scope = rules == null ? "" : inWords(rules);
        this.questions = a.kind() == ApprovalKind.QUESTION
                ? new QuestionsBody(in, ApprovalKind.ASK_USER.equals(a.toolName()), this::updateReady) : null;
        setLayout(new BorderLayout(0, Theme.GAP));
        setBorder(border(Theme.CARD_BORDER));
        setBackground(Theme.CARD);
        setFocusable(true);
        setAlignmentX(Component.LEFT_ALIGNMENT);
        add(header(a, in), BorderLayout.NORTH);
        add(questions != null ? questions : ApprovalBody.of(a, in), BorderLayout.CENTER);
        add(footer(a), BorderLayout.SOUTH);
        keys();
        wire(this);
        updateReady();
    }

    @Override
    public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }

    Approval approval() {
        return approval;
    }

    /** The space under the card. */
    Component gap() {
        return gap;
    }

    /** Says the request's age at {@code nowMillis}. */
    void tick(final long nowMillis) {
        age.setText(ApprovalInbox.age(approval.createdMillis(), nowMillis));
    }

    /** Muted, wrapped, read-only text; a text area never renders HTML, so text from Claude stays text. */
    static JTextArea muted(final String text) {
        final JTextArea t = new JTextArea(text);
        t.setEditable(false);
        t.setFocusable(false);
        t.setOpaque(false);
        t.setLineWrap(true);
        t.setWrapStyleWord(true);
        t.setForeground(Theme.MUTED);
        t.setFont(new JLabel().getFont());
        t.setBorder(BorderFactory.createEmptyBorder());
        t.setAlignmentX(Component.LEFT_ALIGNMENT);
        return t;
    }

    private static void collect(final Component c, final List<Component> out) {
        out.add(c);
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                collect(child, out);
            }
        }
    }

    private static AbstractAction keyAction(final Runnable r) {
        return new AbstractAction() {
            @Override
            public void actionPerformed(final ActionEvent e) {
                r.run();
            }
        };
    }

    private static Border border(final Color line) {
        return BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(line, 1, true),
                BorderFactory.createEmptyBorder(Theme.PAD, Theme.PAD, Theme.PAD, Theme.PAD));
    }

    /** Wrapped, read-only text in the theme's text colour, for the Always confirmation. */
    private static JTextArea wrapped() {
        final JTextArea t = muted("");
        t.setForeground(null); // the look and feel's, which follows a theme change
        return t;
    }

    /** What {@code rules} allow in plain words, joined as {@link PermissionRules.Rules#text} joins them. */
    private static String inWords(final PermissionRules.Rules rules) {
        return String.join(", ", rules.rules().stream().map(ApprovalCard::inWords).toList());
    }

    /** What {@code rule} allows in plain words; a shape with no words prints as the rule. */
    private static String inWords(final PermissionRules.Rule rule) {
        final String content = rule.ruleContent();
        return switch (rule.toolName()) {
            case "Edit" -> filesInWords("any edit", rule);
            case "Read" -> filesInWords("any read", rule);
            case "Bash" -> {
                if (content.isEmpty()) {
                    yield "any command";
                }
                yield content.endsWith(":*")
                        ? "commands starting \"" + content.substring(0, content.length() - 2) + "\""
                        : "the command \"" + content + "\"";
            }
            case "WebFetch" -> {
                if (content.isEmpty()) {
                    yield "any fetch";
                }
                yield content.startsWith("domain:")
                        ? "any fetch from " + content.substring(content.indexOf(':') + 1)
                        : rule.text();
            }
            default -> rule.text();
        };
    }

    /** {@code any}, narrowed to the folder a rule of {@code //abs/dir/**} or {@code ./dir/**} names. */
    private static String filesInWords(final String any, final PermissionRules.Rule rule) {
        final String content = rule.ruleContent();
        if (content.isEmpty()) {
            return any;
        }
        if (!content.endsWith("/**")) {
            return rule.text();
        }
        final String folder = content.substring(0, content.length() - 2);
        if (folder.startsWith("//")) {
            return any + " under " + Labels.shortPath(folder.substring(1));
        }
        return folder.startsWith("./") ? any + " under " + folder : rule.text();
    }

    private static JButton button(final String text, final String icon, final Runnable action, final boolean primary) {
        final JButton b = new JButton(text, icon == null ? null : Icons.get(icon));
        b.setFocusable(false);
        if (primary) {
            b.putClientProperty("JButton.buttonType", "default");
        }
        b.addActionListener(_ -> action.run());
        return b;
    }

    private JComponent header(final Approval a, final JsonNode in) {
        final JPanel p = new Header();
        final JLabel head = new JLabel(
                "<html><b>" + MarkdownHtml.escape(a.session()) + "</b>&nbsp;&nbsp;"
                        + MarkdownHtml.escape(ApprovalInbox.title(a)) + "&nbsp;&nbsp;</html>");
        head.setIcon(Icons.get(switch (a.kind()) {
            case QUESTION -> "question";
            case PLAN -> "plan";
            case SQL_WRITE, CONNECTION -> "database";
            case TERMINAL -> "terminal";
            case TOOL -> "warning";
        }));
        age.setName("age");
        age.setForeground(Theme.MUTED);
        age.setText(ApprovalInbox.age(a.createdMillis(), inbox.nowMillis()));
        p.add(head);
        if (ApprovalBody.isWrite(a)) {
            final JLabel lines = Plain.only(new JLabel(Diffs.writtenLines(in)));
            lines.setName("lines");
            lines.setForeground(Theme.MUTED);
            lines.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, Theme.GAP));
            p.add(lines);
        }
        p.add(age);
        return p;
    }

    private JComponent footer(final Approval a) {
        final JPanel p = new JPanel();
        p.setOpaque(false);
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, Theme.GAP, 0));
        buttons.setOpaque(false);
        buttons.setAlignmentX(Component.LEFT_ALIGNMENT);
        switch (a.kind()) {
            case QUESTION -> {
                primaryButton = button("Answer  ⏎", "check", this::answerQuestions, true);
                buttons.add(primaryButton);
                buttons.add(button("Skip", "deny", this::deny, false));
            }
            case PLAN -> {
                buttons.add(
                        button("Approve plan  ⏎", "check", () -> inbox.answer(a, ApprovalDecision.allowOnce()), true));
                final JButton edits = button("Approve, auto-accept edits", "check",
                        () -> inbox.answer(a, new ApprovalDecision.Allow(ApprovalDecision.Scope.SESSION)), false);
                edits.setToolTipText(
                        "Approve the plan and accept file edits for the rest of this session; a session in bypass "
                                + "stays in bypass");
                buttons.add(edits);
                buttons.add(button("Keep planning", "deny", this::deny, false));
            }
            case SQL_WRITE -> {
                buttons.add(button("Run  ⏎", "check", () -> inbox.answer(a, ApprovalDecision.allowOnce()), true));
                buttons.add(button("Deny  D", "deny", this::deny, false));
            }
            case CONNECTION, TERMINAL -> {
                buttons.add(button("Allow  ⏎", "check", () -> inbox.answer(a, ApprovalDecision.allowOnce()), true));
                buttons.add(button("Deny  D", "deny", this::deny, false));
            }
            case TOOL -> {
                buttons.add(button("Allow once  ⏎", "check",
                     () -> inbox.answer(a, ApprovalDecision.allowOnce()), true));
                final JButton session = button("For session  S", null,
                        () -> inbox.answer(a, new ApprovalDecision.Allow(ApprovalDecision.Scope.SESSION)), false);
                session.setName("session");
                session.setToolTipText(Plain.text("Adds " + rules.text() + " for the rest of this session"));
                buttons.add(session);
                if (rules.persistable()) {
                    final JButton always = button("Always  L", null, this::alwaysClicked, false);
                    always.setName("always");
                    always.setToolTipText(
                            Plain.text("Adds " + rules.text() + " to this project's .claude/settings.local.json"));
                    buttons.add(always);
                }
                buttons.add(button("Deny  D", "deny", this::deny, false));
            }
        }
        note.setName("note");
        note.putClientProperty("JTextField.placeholderText", "Note for Claude: ⏎ denies with it");
        buttons.add(note);
        p.add(buttons);
        confirm.setVisible(false); // shown by a first L or a click on Always; Escape reads it
        if (a.kind() == ApprovalKind.TOOL) {
            final JTextArea line = muted((rules.persistable() ? "Always: " : "For session: ") + scope);
            line.setName("rule");
            p.add(line);
        }
        if (a.kind() == ApprovalKind.TOOL && rules.persistable()) {
            confirmText.setName("confirm");
            confirm.setOpaque(false);
            confirm.setLayout(new BoxLayout(confirm, BoxLayout.Y_AXIS));
            confirm.setAlignmentX(Component.LEFT_ALIGNMENT);
            confirm.setBorder(BorderFactory.createEmptyBorder(Theme.GAP, 0, 0, 0));
            confirm.add(confirmText);
            final JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, Theme.GAP, 0));
            row.setOpaque(false);
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            final JButton yes = button("Always allow", "check",
                    () -> inbox.answer(a, new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS)), false);
            yes.setName("confirm-always");
            row.add(yes);
            final JButton cancel = button("Cancel", null, this::disarm, false);
            cancel.setName("confirm-cancel");
            row.add(cancel);
            confirm.add(row);
            p.add(confirm);
        }
        if (a.kind() == ApprovalKind.QUESTION) {
            choose.setName("choose");
            choose.setForeground(Theme.ATTENTION);
            p.add(choose);
        }
        return p;
    }

    private String noteOr(final String fallback) {
        final String n = note.getText().strip();
        return n.isEmpty() ? fallback : n;
    }

    private void updateReady() {
        if (questions == null) {
            return;
        }
        final boolean ready = questions.ready();
        choose.setVisible(!ready);
        if (primaryButton != null) {
            primaryButton.setEnabled(ready);
        }
    }

    private void answerQuestions() {
        if (!questions.ready()) {
            return;
        }
        inbox.answer(approval, questions.answer());
    }

    /**
     * A first L asks for a second within {@link ApprovalInbox#CONFIRM_MILLIS}; a local settings rule outlives the
     * session.
     */
    private void alwaysKey() {
        final long nowNanos = inbox.nowNanos();
        if (armedByClick || armedByKey
                && nowNanos - armedAtNanos <= TimeUnit.MILLISECONDS.toNanos(ApprovalInbox.CONFIRM_MILLIS)) {
            inbox.answer(approval, new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
            return;
        }
        armedByKey = true;
        armedAtNanos = nowNanos;
        showConfirm("Press L again to always allow " + scope);
        if (disarm != null) {
            disarm.stop();
        }
        disarm = new Timer((int) ApprovalInbox.CONFIRM_MILLIS, _ -> {
            if (!armedByClick) {
                disarm();
            }
        });
        disarm.setRepeats(false);
        disarm.start();
    }

    private void alwaysClicked() {
        armedByClick = true;
        showConfirm("Always allow " + scope + " in this project?");
    }

    private void showConfirm(final String text) {
        confirmText.setText(text);
        confirm.setVisible(true);
        revalidate();
        repaint();
    }

    private void disarm() {
        armedByKey = false;
        armedByClick = false;
        confirm.setVisible(false);
        revalidate();
        repaint();
    }

    private void keys() {
        bind(KeyEvent.VK_ENTER, () -> primary().run());
        bind(KeyEvent.VK_A, () -> primary().run());
        bind(KeyEvent.VK_ESCAPE, () -> {
            if (confirm.isVisible()) {
                disarm();
            } else {
                deny();
            }
        });
        bind(KeyEvent.VK_D, this::deny);
        if (approval.kind() == ApprovalKind.TOOL) {
            bind(KeyEvent.VK_S,
                    () -> inbox.answer(approval, new ApprovalDecision.Allow(ApprovalDecision.Scope.SESSION)));
            // a rule that may not be saved has no Always: L does nothing, and reaches nothing else
            bind(KeyEvent.VK_L, rules.persistable() ? this::alwaysKey : () -> { });
        }
        bind(KeyEvent.VK_DOWN, () -> inbox.neighbour(this, 1));
        bind(KeyEvent.VK_UP, () -> inbox.neighbour(this, -1));
    }

    private Runnable primary() {
        return switch (approval.kind()) {
            case QUESTION -> this::answerQuestions;
            default -> () -> inbox.answer(approval, ApprovalDecision.allowOnce());
        };
    }

    private void deny() {
        final String fallback = switch (approval.kind()) {
            case QUESTION -> "The user skipped the questions.";
            case PLAN -> "Keep planning.";
            default -> "";
        };
        inbox.answer(approval, new ApprovalDecision.Deny(noteOr(fallback)));
    }

    /** A key of the card, wherever in the card the focus is. */
    private void bind(final int key, final Runnable r) {
        final String id = "approval-" + key;
        getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(key, 0), id);
        getActionMap().put(id, keyAction(r));
    }

    /**
     * Gives each part of the card its share of the keys and the mouse: a text field types its letters and
     * answers on Enter; a read-only viewer passes Enter and Escape to the card; a press on anything that is not
     * a control focuses the card; the border shows the focus anywhere inside.
     */
    private void wire(final Container root) {
        final FocusAdapter border = new FocusAdapter() {
            @Override
            public void focusGained(final FocusEvent e) {
                setBorder(border(Theme.tint().body));
                if (e.getComponent() == ApprovalCard.this) {
                    scrollRectToVisible(new Rectangle(0, 0, getWidth(), getHeight()));
                }
            }

            @Override
            public void focusLost(final FocusEvent e) {
                final Component to = e.getOppositeComponent();
                if (to == null || !SwingUtilities.isDescendingFrom(to, ApprovalCard.this)) {
                    setBorder(border(Theme.CARD_BORDER));
                }
            }
        };
        final MouseAdapter press = new MouseAdapter() {
            @Override
            public void mousePressed(final MouseEvent e) {
                inbox.focusOn(ApprovalCard.this);
            }
        };
        final List<Component> all = new ArrayList<>();
        collect(root, all);
        for (final Component c : all) {
            if (c.isFocusable() && (c == this || c instanceof JTextComponent || c instanceof AbstractButton)) {
                c.addFocusListener(border);
            }
            if (c instanceof JTextComponent t && questions != null && questions.holds(t)) {
                answerKeys(t);
            } else if (c instanceof JTextComponent t && t.isEditable() && t.isFocusable()) {
                fieldKeys(t);
            } else if (c instanceof JTextComponent t && t.isFocusable()) {
                final InputMap m = t.getInputMap(JComponent.WHEN_FOCUSED);
                m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "none");
                m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "none");
            } else if (!(c instanceof AbstractButton) && !(c instanceof JScrollBar)) {
                c.addMouseListener(press);
            }
        }
    }

    private void fieldKeys(final JTextComponent field) {
        final InputMap m = typesLetters(field);
        m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "approval-enter");
        field.getActionMap().put("approval-enter", keyAction(() -> {
            if (field == note && !note.getText().isBlank()) {
                deny(); // a typed note is an objection: it never goes with a call that runs
            } else {
                primary().run();
            }
        }));
        m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, MENU), "approval-deny");
        field.getActionMap().put("approval-deny", keyAction(this::deny));
        m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "approval-card");
        field.getActionMap().put("approval-card", keyAction(() -> inbox.focusOn(this)));
    }

    /**
     * The Other answer keeps its own keys, Enter's new line and the edit keys included; no key in it answers, so
     * a paragraph is never sent half written. Escape returns to the card.
     */
    private void answerKeys(final JTextComponent area) {
        final InputMap m = typesLetters(area);
        // the card's menu key with Enter (deny with the note) does not reach past the box either
        m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, MENU), "approval-type");
        m.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "approval-card");
        area.getActionMap().put("approval-card", keyAction(() -> inbox.focusOn(this)));
    }

    /** The card's letters type in {@code field}: their press stops there; the typed character still reaches it. */
    private InputMap typesLetters(final JTextComponent field) {
        final InputMap m = field.getInputMap(JComponent.WHEN_FOCUSED);
        field.getActionMap().put("approval-type", keyAction(() -> { }));
        for (final int letter : new int[] {KeyEvent.VK_A, KeyEvent.VK_S, KeyEvent.VK_L, KeyEvent.VK_D}) {
            m.put(KeyStroke.getKeyStroke(letter, 0), "approval-type");
        }
        return m;
    }

    /**
     * The card's first line, which goes on below when the card is too narrow for it, as with a large font. A flowing
     * row reports the height of one line whatever its width; this one reports the lines it takes at the width it has.
     */
    private static final class Header extends JPanel {

        Header() {
            super(new FlowLayout(FlowLayout.LEFT, 0, 0));
            setOpaque(false);
        }

        @Override
        public Dimension getPreferredSize() {
            final Dimension line = super.getPreferredSize();
            if (getWidth() <= 0 || line.width <= getWidth()) {
                return line;
            }
            int above = 0;
            int x = 0;
            int height = 0;
            for (final Component c : getComponents()) {
                final Dimension d = c.getPreferredSize();
                if (x > 0 && x + d.width > getWidth()) {
                    above += height;
                    x = 0;
                    height = 0;
                }
                x += d.width;
                height = Math.max(height, d.height);
            }
            return new Dimension(line.width, above + height);
        }

        @Override
        public void setBounds(final int x, final int y, final int width, final int height) {
            final boolean resized = width != getWidth();
            super.setBounds(x, y, width, height);
            if (resized) {
                // the height follows the width: the card is laid out again with it
                revalidate();
            }
        }
    }
}
