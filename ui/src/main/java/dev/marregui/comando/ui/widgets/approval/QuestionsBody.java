package dev.marregui.comando.ui.widgets.approval;

import java.awt.Component;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;

import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.ui.kit.text.Editors;
import dev.marregui.comando.ui.kit.text.MarkdownHtml;
import dev.marregui.comando.ui.kit.text.Plain;
import dev.marregui.comando.ui.kit.theme.Theme;

/**
 * The body of a question's card: each question with its options and descriptions, and a text box for an answer of the
 * user's own.
 */
final class QuestionsBody extends JPanel {

    /** The Other answer's size: a paragraph of five lines, 120 characters wide. */
    private static final int OTHER_ROWS = 5;
    private static final int OTHER_COLUMNS = 120;

    /** Each question's option buttons: radio buttons in a group, or check boxes when it allows several. */
    private final Map<String, List<AbstractButton>> questions = new LinkedHashMap<>();
    private final Map<String, JTextComponent> other = new LinkedHashMap<>();
    /** Whether an answer of the user's own goes beside a chosen option rather than in its place. */
    private final boolean acceptsFeedback;

    /** The questions of {@code in}; {@code changed} runs after each change of an answer. */
    QuestionsBody(final JsonNode in, final boolean acceptsFeedback, final Runnable changed) {
        this.acceptsFeedback = acceptsFeedback;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        for (final JsonNode q : in.path("questions")) {
            final String question = q.path("question").asString("");
            final JLabel label = new JLabel("<html><b>" + MarkdownHtml.escape(question) + "</b></html>");
            label.setAlignmentX(Component.LEFT_ALIGNMENT);
            add(label);
            final boolean multi = q.path("multiSelect").asBoolean(false);
            final ButtonGroup group = new ButtonGroup();
            final List<AbstractButton> buttons = new ArrayList<>();
            for (final JsonNode o : q.path("options")) {
                final String option = o.path("label").asString("");
                // option labels and descriptions come from Claude: shown as text, never as HTML
                final AbstractButton b = Plain.only(multi ? new JCheckBox() : new JRadioButton());
                b.setText(option); // after the guard: Swing decides on HTML when the text is set
                b.setActionCommand(option);
                b.setOpaque(false);
                b.setAlignmentX(Component.LEFT_ALIGNMENT);
                b.addItemListener(_ -> changed.run());
                if (!multi) {
                    group.add(b);
                }
                buttons.add(b);
                add(b);
                final String description = o.path("description").asString("");
                if (!description.isBlank()) {
                    final JTextArea d = ApprovalCard.muted(description);
                    d.setName("description");
                    // indented under the option's text, past the radio or check mark
                    d.setBorder(BorderFactory.createEmptyBorder(0, 24, 2, 0));
                    add(d);
                }
            }
            final JLabel otherLabel = Plain.only(new JLabel(acceptsFeedback
                    ? "Answer or additional feedback" : "Other answer"));
            otherLabel.setForeground(Theme.MUTED);
            otherLabel.setBorder(BorderFactory.createEmptyBorder(Theme.GAP, 0, 2, 0));
            otherLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
            add(otherLabel);
            final JTextArea free = Editors.plain(OTHER_ROWS, OTHER_COLUMNS);
            free.setName("other");
            free.getDocument().addDocumentListener(new DocumentListener() {
                @Override
                public void insertUpdate(final DocumentEvent e) {
                    changed.run();
                }

                @Override
                public void removeUpdate(final DocumentEvent e) {
                    changed.run();
                }

                @Override
                public void changedUpdate(final DocumentEvent e) {
                    changed.run();
                }
            });
            final JScrollPane editor = new JScrollPane(free);
            editor.setAlignmentX(Component.LEFT_ALIGNMENT);
            // its columns wide and its rows tall, scrolling past them; narrower only when the card is
            editor.setMaximumSize(editor.getPreferredSize());
            add(editor);
            questions.put(question, buttons);
            other.put(question, free);
        }
    }

    /** Whether every question has a chosen option or an answer of its own. */
    boolean ready() {
        for (final var e : questions.entrySet()) {
            boolean chosen = !other.get(e.getKey()).getText().isBlank();
            for (final AbstractButton b : e.getValue()) {
                chosen |= b.isSelected();
            }
            if (!chosen) {
                return false;
            }
        }
        return true;
    }

    /** The answers as they stand; every question has one once {@link #ready}. */
    ApprovalDecision.Answer answer() {
        final Map<String, String> answers = new LinkedHashMap<>();
        final Map<String, String> feedback = new LinkedHashMap<>();
        for (final var e : questions.entrySet()) {
            final String free = other.get(e.getKey()).getText().strip();
            // Several chosen options of a multi-select question go back as one comma-separated answer.
            final String chosen = String.join(", ", e.getValue().stream().filter(AbstractButton::isSelected)
                    .map(AbstractButton::getActionCommand).toList());
            if (free.isEmpty() || acceptsFeedback && !chosen.isEmpty()) {
                answers.put(e.getKey(), chosen);
            } else {
                answers.put(e.getKey(), free);
            }
            if (acceptsFeedback && !free.isEmpty() && !chosen.isEmpty()) {
                feedback.put(e.getKey(), free);
            }
        }
        return new ApprovalDecision.Answer(answers, feedback);
    }

    /** Whether {@code field} is the text box of one of the questions. */
    boolean holds(final JTextComponent field) {
        return other.containsValue(field);
    }
}
