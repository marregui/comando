package dev.marregui.comando.ui.widgets.approval;

import java.awt.Component;
import java.awt.Container;
import java.awt.FontMetrics;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PermissionRules;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.kit.action.ActionRegistry;
import dev.marregui.comando.ui.kit.desktop.Platform;
import dev.marregui.comando.ui.kit.text.HtmlPane;
import dev.marregui.comando.ui.kit.theme.Theme;

import static org.assertj.core.api.Assertions.assertThat;

/// [ApprovalInbox]: a session's waiting requests as cards answered by keyboard or click, never by a stray key.
/// - the inbox comes forward at its top unless the keyboard is in a card
/// - a note with text denies with it; an empty note gives the primary answer; Escape returns to the card
/// - a card's letters work from its viewer; arrows move between cards; a press on its text focuses it
/// - after a card leaves, focus goes to the card in its place, or nowhere a key answers when the card was withdrawn
/// - Always shows its rule and needs a second press within the window, whatever the wall clock does meanwhile; a rule
///   that may not be saved offers the session only
/// - a question starts with no choice and shows descriptions as text; the other answer is multi-line and sent by button
/// - a plan is readable at once, before it is rendered
/// - a plan can be approved with edits accepted; the age ticks while cards wait; a statement card names its connection
class ApprovalInboxTest {

    /// 1970-01-12 13:46:40 UTC.
    private static final long T0 = 1_000_000_000L;

    private final List<Intent> sent = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(T0);
    /// The monotonic clock; it starts below zero, as one may.
    private final AtomicLong nanos = new AtomicLong(-T0);
    private final FakeFocus focus = new FakeFocus();
    private final ApprovalInbox inbox = new ApprovalInbox(new WidgetContext(sent::add, new ActionRegistry()),
            now::get, nanos::get, focus, PermissionRules::rules);

    @AfterEach
    void unmount() {
        inbox.unmount();
    }

    /// Shown again, the inbox scrolls to the oldest request at the top, unless the focus is in a card, when nothing
    /// moves.
    @Test
    void theInboxComesForwardAtItsTopUnlessTheKeyboardIsInACard() throws Exception {
        final List<Approval> many = new ArrayList<>();
        for (long id = 1; id <= 8; id++) {
            many.add(id % 2 == 0 ? question(id) : bash(id, "ls " + id));
        }
        SwingUtilities.invokeAndWait(() -> {
            render(inbox, many);
            final JComponent c = inbox.component();
            c.setSize(600, 200);
            layout(c);
        });
        final JScrollPane sp = (JScrollPane) find(inbox.component(), x -> x instanceof JScrollPane);
        SwingUtilities.invokeAndWait(() -> sp.getViewport().setViewPosition(new Point(0, 400)));
        assertThat(inbox.scrollTop()).as("the cards are taller than the view").isEqualTo(400);

        SwingUtilities.invokeAndWait(inbox::shown);
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(inbox.scrollTop()).as("the oldest request first").isZero();

        SwingUtilities.invokeAndWait(() -> sp.getViewport().setViewPosition(new Point(0, 400)));
        focus.owner = cards().get(3);
        SwingUtilities.invokeAndWait(inbox::shown);
        SwingUtilities.invokeAndWait(() -> { });
        assertThat(inbox.scrollTop()).as("answering a card: nothing moves").isEqualTo(400);
    }

    /// Letters typed in the note type and answer nothing; Enter then denies with the note, never allowing the call.
    @Test
    void enterInANoteWithTextDeniesWithItAndALetterThereTypes() {
        render(inbox, List.of(bash(1, "rm -rf build")));
        final JTextField note = (JTextField) named(cards().getFirst(), "note");
        assertThat(note.getClientProperty("JTextField.placeholderText")).isEqualTo("Note for Claude: ⏎ denies with it");
        for (final char c : "no, keep build/".toCharArray()) {
            press(note, KeyEvent.getExtendedKeyCodeForChar(c), 0);
            type(note, c);
            note.setCaretPosition(note.getDocument().getLength()); // a field never shown keeps its caret at 0
        }
        assertThat(sent).isEmpty();
        assertThat(note.getText()).isEqualTo("no, keep build/");

        press(note, KeyEvent.VK_ENTER, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Deny("no, keep build/"));
    }

    /// Enter in a note holding only blanks allows once.
    @Test
    void enterInAnEmptyNoteGivesThePrimaryAnswer() {
        render(inbox, List.of(bash(1, "ls -la")));
        final JTextField note = (JTextField) named(cards().getFirst(), "note");
        note.setText("   ");
        press(note, KeyEvent.VK_ENTER, 0);
        assertThat(decision()).isEqualTo(ApprovalDecision.allowOnce());
    }

    /// The platform menu key with Enter in the note denies with the note.
    @Test
    void theMenuKeyWithEnterInTheNoteDeniesWithTheNote() {
        render(inbox, List.of(bash(1, "ls -la")));
        final JTextField note = (JTextField) named(cards().getFirst(), "note");
        note.setText("not now");
        // the menu key of the platform the test runs on: ⌘ on macOS, Ctrl on the Linux build
        press(note, KeyEvent.VK_ENTER, Platform.menuShortcutMask());
        assertThat(decision()).isEqualTo(new ApprovalDecision.Deny("not now"));
    }

    /// Escape in the note sends nothing and moves the focus to the card.
    @Test
    void escapeInTheNoteReturnsToTheCardWithoutAnswering() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        press(named(card, "note"), KeyEvent.VK_ESCAPE, 0);
        assertThat(sent).isEmpty();
        assertThat(focus.requested).containsExactly(card);
    }

    /// A MultiEdit request shows a unified diff of every edit, not the raw JSON fields.
    @Test
    void aMultiEditShowsItsDiff() {
        render(inbox, List.of(new Approval(1, "work", ApprovalKind.TOOL, "MultiEdit", """
                {"file_path":"/src/A.java","edits":[{"old_string":"int a = 1;","new_string":"int a = 2;"},
                  {"old_string":"int b = 1;","new_string":"long b = 1;"}]}""", "edit A.java", T0)));
        final JTextComponent viewer = (JTextComponent) find(cards().getFirst(),
                c -> c instanceof JTextComponent t && !t.isEditable() && t.isFocusable());
        assertThat(viewer.getText()).contains("+++ /src/A.java").contains("-int a = 1;").contains("+int a = 2;")
                .contains("-int b = 1;").contains("+long b = 1;").doesNotContain("old_string");
    }

    /// Enter in the card's read-only viewer allows once.
    @Test
    void theCardsLettersWorkFromItsViewer() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component viewer = find(cards().getFirst(),
                c -> c instanceof JTextComponent t && !t.isEditable() && t.isFocusable());
        press(viewer, KeyEvent.VK_ENTER, 0);
        assertThat(decision()).isEqualTo(ApprovalDecision.allowOnce());
    }

    /// D in the viewer denies with the text typed in the note.
    @Test
    void deniesFromTheViewerWithTheTypedNote() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        ((JTextField) named(card, "note")).setText("why");
        press(find(card, c -> c instanceof JTextComponent t && !t.isEditable() && t.isFocusable()), KeyEvent.VK_D, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Deny("why"));
    }

    /// Down moves to the next card and Up, also from a note, to the previous; Down on the last card goes nowhere.
    @Test
    void upAndDownMoveBetweenCards() {
        render(inbox, List.of(bash(1, "ls"), bash(2, "pwd"), bash(3, "id")));
        final List<Component> cards = cards();
        press(cards.get(1), KeyEvent.VK_DOWN, 0);
        press(named(cards.get(1), "note"), KeyEvent.VK_UP, 0);
        press(cards.get(2), KeyEvent.VK_DOWN, 0);
        assertThat(focus.requested).containsExactly(cards.get(2), cards.get(0));
    }

    /// A mouse press on a card's label focuses the card.
    @Test
    void aPressOnTheCardsTextFocusesTheCard() {
        render(inbox, List.of(bash(1, "ls")));
        final Component card = cards().getFirst();
        final Component age = named(card, "age");
        age.dispatchEvent(new MouseEvent(age, MouseEvent.MOUSE_PRESSED, 0, 0, 1, 1, 1, false, MouseEvent.BUTTON1));
        assertThat(focus.requested).containsExactly(card);
    }

    /// After an answered card leaves, the focus goes to the card that took its place, or the one above when it was
    /// last; the last card leaving takes no focus.
    @Test
    void theFocusMovesToTheCardThatTookThePlaceOfTheAnsweredOne() {
        render(inbox, List.of(bash(1, "ls"), bash(2, "pwd"), bash(3, "id")));
        final List<Component> cards = cards();
        focus.owner = named(cards.get(1), "note");
        press(focus.owner, KeyEvent.VK_ENTER, 0);
        render(inbox, List.of(bash(1, "ls"), bash(3, "id")));
        assertThat(focus.requested).containsExactly(cards.get(2));

        focus.owner = cards.get(2);
        press(focus.owner, KeyEvent.VK_A, 0);
        render(inbox, List.of(bash(1, "ls")));
        assertThat(focus.requested).containsExactly(cards.get(2), cards.get(0));

        focus.owner = cards.get(0);
        press(focus.owner, KeyEvent.VK_D, 0);
        render(inbox, List.of());
        assertThat(focus.requested).hasSize(2);
        assertThat(sent).hasSize(3);
    }

    /// When the CLI withdraws a call while the user types in its note, the focus goes to the inbox itself, where the
    /// rest of the typing, Enter included, answers no other card.
    @Test
    void aCardWithdrawnWhileTheUserTypesInItsNoteLeavesTheKeyboardWhereNoKeyAnswers() {
        render(inbox, List.of(bash(1, "ls"), bash(2, "rm -rf build")));
        final Component note = named(cards().getFirst(), "note");
        focus.owner = note;
        for (final char c : "add a te".toCharArray()) {
            press(note, KeyEvent.getExtendedKeyCodeForChar(c), 0);
            type(note, c);
        }
        assertThat(sent).isEmpty();

        render(inbox, List.of(bash(2, "rm -rf build")));
        assertThat(focus.requested).hasSize(1);
        final Component now = focus.requested.getLast();
        assertThat(now).isSameAs(named(inbox.component(), "inbox"));
        assertThat(now.isFocusable()).isTrue();
        for (final int key : new int[] {KeyEvent.VK_A, KeyEvent.VK_S, KeyEvent.VK_ENTER, KeyEvent.VK_L, KeyEvent.VK_L,
                KeyEvent.VK_D}) {
            press(now, key, 0);
        }
        assertThat(sent).as("no answer from the keys typed after the withdrawal").isEmpty();
    }

    /// A card leaving while the focus is outside the inbox requests no focus.
    @Test
    void aCardLeavingWhileTheFocusIsElsewhereTakesNoFocus() {
        render(inbox, List.of(bash(1, "ls"), bash(2, "pwd")));
        focus.owner = new JTextField();
        render(inbox, List.of(bash(2, "pwd")));
        assertThat(focus.requested).isEmpty();
    }

    /// The card shows the rule Always would save; the first L asks for confirmation, and a second L within
    /// [ApprovalInbox#CONFIRM_MILLIS] allows always.
    @Test
    void alwaysShowsItsRuleAndNeedsASecondPress() {
        render(inbox, List.of(bash(1, "git commit -m x")));
        final Component card = cards().getFirst();
        assertThat(((JTextComponent) named(card, "rule")).getText())
                .isEqualTo("Always: commands starting \"git commit\"");
        assertThat(((AbstractButton) named(card, "always")).getToolTipText())
                .contains("Bash(git commit:*)", "settings.local.json");

        press(card, KeyEvent.VK_L, 0);
        assertThat(sent).isEmpty();
        assertThat(((JTextComponent) named(card, "confirm")).getText())
                .isEqualTo("Press L again to always allow commands starting \"git commit\"");

        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ApprovalInbox.CONFIRM_MILLIS - 1));
        press(card, KeyEvent.VK_L, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
    }

    /// A second L after the confirmation window asks again instead of answering; a third L then allows always.
    @Test
    void aSecondPressAfterTheWindowAsksAgain() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        press(card, KeyEvent.VK_L, 0);
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ApprovalInbox.CONFIRM_MILLIS + 500));
        press(card, KeyEvent.VK_L, 0);
        assertThat(sent).isEmpty();
        press(card, KeyEvent.VK_L, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
    }

    /// The wall clock set back an hour between the two presses: the window still ends when its time has passed.
    @Test
    void theWallClockSetBackDoesNotLengthenTheWindow() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        press(card, KeyEvent.VK_L, 0);
        now.addAndGet(-TimeUnit.HOURS.toMillis(1));
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ApprovalInbox.CONFIRM_MILLIS + 1));
        press(card, KeyEvent.VK_L, 0);
        assertThat(sent).as("asked again").isEmpty();
    }

    /// The wall clock set forward an hour between the two presses: a second L within the window allows always.
    @Test
    void theWallClockSetForwardDoesNotEndTheWindow() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        press(card, KeyEvent.VK_L, 0);
        now.addAndGet(TimeUnit.HOURS.toMillis(1));
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(ApprovalInbox.CONFIRM_MILLIS));
        press(card, KeyEvent.VK_L, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
    }

    /// Clicking Always shows the confirmation in the card; its confirm button allows always.
    @Test
    void clickingAlwaysAsksInTheCardFirst() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        ((AbstractButton) named(card, "always")).doClick();
        assertThat(sent).isEmpty();
        assertThat(named(card, "confirm").getParent().isVisible()).isTrue();
        ((AbstractButton) named(card, "confirm-always")).doClick();
        assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
    }

    /// A rule longer than the card is wide: the confirmation wraps, and its buttons lie inside the card, whole, with
    /// the card grown to hold them.
    @Test
    void aLongRulesConfirmationKeepsItsButtonsInsideTheCard() throws Exception {
        final String command =
                "CLAUDE_CONFIG_DIR=/tmp/k python3 install/kit.py instance new Expert --slug expert --root /tmp/k "
                + "--data-root /tmp/d --seed /tmp/s/expert-seed.lst --seed-from /tmp/b 2>&1";
        final ApprovalInbox wide = new ApprovalInbox(new WidgetContext(sent::add, new ActionRegistry()),
                now::get, focus,
                (_, _) -> new PermissionRules.Rules(List.of(new PermissionRules.Rule("Bash", "cd:*"),
                        new PermissionRules.Rule("Bash", command), new PermissionRules.Rule("Bash", "head:*")), true));
        try {
            SwingUtilities.invokeAndWait(() -> {
                render(wide, List.of(bash(1, "cd /tmp && " + command + " | head -60")));
                wide.component().setSize(700, 900);
                layout(wide.component());
            });
            final Component card = cardsOf(wide).getFirst();
            final int before = card.getHeight();
            SwingUtilities.invokeAndWait(() -> {
                ((AbstractButton) named(card, "always")).doClick();
                relayout(wide.component());
                relayout(wide.component());
            });
            assertThat(card.getHeight()).as("the card grows to hold the confirmation").isGreaterThan(before);
            for (final String name : List.of("confirm-always", "confirm-cancel")) {
                final Component b = named(card, name);
                final Rectangle r = SwingUtilities.convertRectangle(b.getParent(), b.getBounds(), card);
                assertThat(r.height).as(name + " has its height").isEqualTo(b.getPreferredSize().height);
                assertThat(r.y + r.height).as(name + " lies inside the card").isLessThanOrEqualTo(card.getHeight());
                assertThat(r.x + r.width).as(name + " lies inside the card's width")
                        .isLessThanOrEqualTo(card.getWidth());
            }
            final Component text = named(card, "confirm");
            assertThat(text.getWidth()).as("the confirmation wraps within the card")
                    .isLessThanOrEqualTo(card.getWidth());
        } finally {
            wide.unmount();
        }
    }

    /// Escape first cancels a pending Always and hides it; a second Escape denies.
    @Test
    void escapeCancelsAPendingAlwaysBeforeItDenies() {
        render(inbox, List.of(bash(1, "ls -la")));
        final Component card = cards().getFirst();
        press(card, KeyEvent.VK_L, 0);
        press(card, KeyEvent.VK_ESCAPE, 0);
        assertThat(sent).isEmpty();
        assertThat(named(card, "confirm").getParent().isVisible()).isFalse();
        press(card, KeyEvent.VK_ESCAPE, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Deny(""));
    }

    /// When the rule may not be saved, the card has no Always button, offers the session only, and L does nothing.
    @Test
    void aRuleThatMayNotBeSavedOffersTheSessionOnlyAndLDoesNothing() {
        final ApprovalInbox sessionOnly = new ApprovalInbox(new WidgetContext(sent::add, new ActionRegistry()),
                now::get, focus,
                (tool, _) -> new PermissionRules.Rules(List.of(new PermissionRules.Rule(tool, "")), false));
        try {
            render(sessionOnly,
                    List.of(new Approval(1, "work", ApprovalKind.TOOL, "mcp__x__delete_all", "{}", "delete all", T0)));
            final Component card = cardsOf(sessionOnly).getFirst();
            assertThat(named(card, "always")).isNull();
            assertThat(((JTextComponent) named(card, "rule")).getText()).isEqualTo("For session: mcp__x__delete_all");
            assertThat(((AbstractButton) named(card, "session")).getToolTipText())
                    .contains("mcp__x__delete_all", "this session");

            press(card, KeyEvent.VK_L, 0);
            press(card, KeyEvent.VK_L, 0);
            assertThat(sent).isEmpty();
            press(card, KeyEvent.VK_ESCAPE, 0);
            assertThat(decision()).isEqualTo(new ApprovalDecision.Deny(""));
        } finally {
            sessionOnly.unmount();
        }
    }

    /// A compound command's rules are shown joined, in the rule line and in the confirmation, and allowed together.
    @Test
    void severalRulesShowJoined() {
        final ApprovalInbox compound = new ApprovalInbox(new WidgetContext(sent::add, new ActionRegistry()),
                now::get, focus,
                (_, _) -> new PermissionRules.Rules(List.of(new PermissionRules.Rule("Bash", "git status"),
                        new PermissionRules.Rule("Bash", "npm test:*")), true));
        try {
            render(compound, List.of(bash(1, "git status && npm test")));
            final Component card = cardsOf(compound).getFirst();
            assertThat(((JTextComponent) named(card, "rule")).getText())
                    .isEqualTo("Always: the command \"git status\", commands starting \"npm test\"");
            press(card, KeyEvent.VK_L, 0);
            assertThat(((JTextComponent) named(card, "confirm")).getText())
                    .isEqualTo("Press L again to always allow the command \"git status\","
                            + " commands starting \"npm test\"");
            press(card, KeyEvent.VK_L, 0);
            assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.ALWAYS));
        } finally {
            compound.unmount();
        }
    }

    /// A question's options start unselected, descriptions that look like HTML show as text, Enter without a choice
    /// asks for one, and with a choice sends the answer.
    @Test
    void aQuestionStartsWithNoChoiceAndShowsEachDescriptionAsText() {
        render(inbox, List.of(question(1)));
        final Component card = cards().getFirst();
        final List<JRadioButton> options = new ArrayList<>();
        collect(card, JRadioButton.class, options);
        assertThat(options).extracting(AbstractButton::getText).containsExactly("Fast", "Safe");
        assertThat(options).noneMatch(AbstractButton::isSelected);

        final List<JTextComponent> descriptions = new ArrayList<>();
        collect(card, JTextComponent.class, descriptions);
        assertThat(descriptions.stream().filter(d -> "description".equals(d.getName())).map(JTextComponent::getText))
                .containsExactly("<html><img src='http://x/y.png'>skips the cache", "keeps the cache");

        press(card, KeyEvent.VK_ENTER, 0);
        assertThat(sent).isEmpty();
        assertThat(named(card, "choose").isVisible()).isTrue();

        options.get(1).setSelected(true);
        assertThat(named(card, "choose").isVisible()).isFalse();
        press(card, KeyEvent.VK_ENTER, 0);
        assertThat(decision()).isEqualTo(new ApprovalDecision.Answer(Map.of("Which approach?", "Safe")));
    }

    /// An MCP question keeps the clicked option and the feedback typed in the same card.
    @Test
    void anMcpQuestionSendsTheSelectionAndFeedbackAsSeparateValues() throws Exception {
        final Approval fromClaude = question(1);
        final Approval question = new Approval(fromClaude.id(), fromClaude.session(), ApprovalKind.QUESTION,
                ApprovalKind.ASK_USER, fromClaude.inputJson(), fromClaude.summary(), now.get());
        render(inbox, List.of(question));
        final Component card = cards().getFirst();
        final List<JRadioButton> options = new ArrayList<>();
        collect(card, JRadioButton.class, options);
        SwingUtilities.invokeAndWait(() -> {
            options.getLast().doClick();
            ((JTextArea) named(card, "other")).setText("Please keep the report");
            ((AbstractButton) find(card, c -> c instanceof AbstractButton b && b.getText().startsWith("Answer")))
                    .doClick();
        });
        assertThat(decision()).isEqualTo(new ApprovalDecision.Answer(Map.of("Which approach?", "Safe"),
                Map.of("Which approach?", "Please keep the report")));
    }

    /// In the free answer letters type, Enter starts a line and no key sends; only the Answer button sends the text.
    @Test
    void theOtherAnswerTakesParagraphsAndOnlyTheAnswerButtonSendsIt() throws Exception {
        render(inbox, List.of(question(1)));
        final Component card = cards().getFirst();
        final JTextArea free = (JTextArea) named(card, "other");
        // on the event thread, where the caret follows what is typed
        SwingUtilities.invokeAndWait(() -> {
            type(free, 'a');
            press(free, KeyEvent.VK_A, 0);
            press(free, KeyEvent.VK_ENTER, 0);
            type(free, 'b');
            press(free, KeyEvent.VK_ENTER, Platform.menuShortcutMask());
        });
        assertThat(sent).as("letters type, Enter starts a line, no key sends").isEmpty();
        assertThat(free.getText()).isEqualTo("a\nb");
        ((AbstractButton) find(card, c -> c instanceof AbstractButton b && b.getText().startsWith("Answer"))).doClick();
        assertThat(decision()).isEqualTo(new ApprovalDecision.Answer(Map.of("Which approach?", "a\nb")));
    }

    /// The free answer is 120 characters wide and at least five lines high in [Theme#mono], never wider, and binds
    /// undo, redo, copy, paste, cut and select all.
    @Test
    void theOtherAnswerIs120CharactersWideInTheEditorsFontWithUndoRedoAndSelectAll() throws Exception {
        render(inbox, List.of(question(1)));
        final JTextArea free = (JTextArea) named(cards().getFirst(), "other");
        final FontMetrics fm = free.getFontMetrics(free.getFont());
        final JScrollPane box = (JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, free);
        assertThat(box.getViewport().getPreferredSize().width).as("120 characters").isEqualTo(120 * fm.charWidth('m'));
        assertThat(box.getViewport().getPreferredSize().height).as("five lines")
                .isGreaterThanOrEqualTo(5 * fm.getHeight());
        assertThat(box.getMaximumSize()).as("never wider than that").isEqualTo(box.getPreferredSize());
        assertThat(free.getFont()).as("the editors' font").isEqualTo(Theme.mono());

        final int menu = Platform.menuShortcutMask();
        for (final KeyStroke k :
                List.of(KeyStroke.getKeyStroke(KeyEvent.VK_Z, menu),
                KeyStroke.getKeyStroke(KeyEvent.VK_Z, menu | InputEvent.SHIFT_DOWN_MASK),
                KeyStroke.getKeyStroke(KeyEvent.VK_C, menu), KeyStroke.getKeyStroke(KeyEvent.VK_V, menu),
                KeyStroke.getKeyStroke(KeyEvent.VK_X, menu), KeyStroke.getKeyStroke(KeyEvent.VK_A, menu))) {
            final Object action = free.getInputMap().get(k);
            assertThat(action).as(k.toString()).isNotNull();
            assertThat(free.getActionMap().get(action)).as(k + " runs an action").isNotNull();
        }
        SwingUtilities.invokeAndWait(() -> {
            type(free, 'x');
            press(free, KeyEvent.VK_Z, menu);
        });
        assertThat(free.getText()).as("undone").isEmpty();
        SwingUtilities.invokeAndWait(() -> press(free, KeyEvent.VK_Z, menu | InputEvent.SHIFT_DOWN_MASK));
        assertThat(free.getText()).as("redone").isEqualTo("x");
    }

    /// Approving a plan with auto-accepted edits allows for the session.
    @Test
    void aPlanCanBeApprovedWithEditsAccepted() {
        render(inbox, List.of(plan(1)));
        final AbstractButton edits = (AbstractButton) find(cards().getFirst(),
                c -> c instanceof AbstractButton b && b.getText().startsWith("Approve, auto-accept"));
        edits.doClick();
        assertThat(decision()).isEqualTo(new ApprovalDecision.Allow(ApprovalDecision.Scope.SESSION));
    }

    /// With a font too large for one line, a card's age goes on below its title, whole, and the body starts under it.
    @Test
    void aCardTooNarrowForItsFirstLineShowsTheAgeWholeOnTheNext() {
        render(inbox, List.of(bash(1, "ls")));
        final Component age = named(cards().getFirst(), "age");
        final Container header = age.getParent();
        int widest = 0;
        int line = 0;
        for (final Component c : header.getComponents()) {
            c.setFont(c.getFont().deriveFont(28f));
            widest = Math.max(widest, c.getPreferredSize().width);
            line += c.getPreferredSize().width;
        }
        // room for the wider of the two beside the paddings, not for both
        final int width = widest + 80;
        assertThat(line).isGreaterThan(width);
        inbox.component().setSize(width, 800);
        relayout(inbox.component());
        relayout(inbox.component());

        assertThat(age.getY()).as("below the title").isPositive();
        assertThat(age.getHeight()).isEqualTo(age.getPreferredSize().height);
        assertThat(new Rectangle(header.getSize()).contains(age.getBounds()))
                .as("the age %s inside the header %s", age.getBounds(), header.getSize()).isTrue();
    }

    /// A card says when it was asked, in UTC, and its age: "now", then "2 min ago" after 130 s; ticks are wanted only
    /// while cards wait, and the timer itself waits until the inbox shows.
    @Test
    void theAgeTicksWhileCardsWait() {
        render(inbox, List.of(bash(1, "ls")));
        final JLabel age = (JLabel) named(cards().getFirst(), "age");
        assertThat(age.getText()).isEqualTo("asked 13:46 UTC · now");
        assertThat(inbox.ageWanted()).as("waiting cards want their ages ticked").isTrue();
        assertThat(inbox.ticking()).as("never shown: the timer waits for the window").isFalse();

        now.addAndGet(130_000);
        inbox.tick();
        assertThat(age.getText()).isEqualTo("asked 13:46 UTC · 2 min ago");

        render(inbox, List.of());
        assertThat(inbox.ageWanted()).isFalse();
    }

    /// A SQL write request's title names the connection it would change.
    @Test
    void aStatementCardNamesItsConnection() {
        final Approval sql = new Approval(9, "work", ApprovalKind.SQL_WRITE, "db_run_sql",
                "{\"connection\":\"local QuestDB\",\"sql\":\"insert into t values (1)\"}",
                "Run on local QuestDB: insert", T0);
        assertThat(ApprovalInbox.title(sql)).isEqualTo("wants to run a statement on local QuestDB");
    }

    /// The event thread is held, so no rendered page can land: the card shows the plan's text all the same.
    @Test
    void aPlanIsShownAsWrittenUntilItIsRendered() throws Exception {
        final String[] shown = new String[1];
        SwingUtilities.invokeAndWait(() -> {
            render(inbox, List.of(plan(1)));
            final HtmlPane pane = (HtmlPane) find(cards().getFirst(), c -> c instanceof HtmlPane);
            shown[0] = pane.getText();
        });
        assertThat(shown[0]).contains("1. do it");
    }

    private static Approval bash(final long id, final String command) {
        return new Approval(id, "work", ApprovalKind.TOOL, "Bash", "{\"command\":\"" + command + "\"}", command, T0);
    }

    private static Approval question(final long id) {
        return new Approval(id, "work", ApprovalKind.QUESTION, "AskUserQuestion", """
                {"questions":[{"question":"Which approach?","multiSelect":false,"options":[
                  {"label":"Fast","description":"<html><img src='http://x/y.png'>skips the cache"},
                  {"label":"Safe","description":"keeps the cache"}]}]}""", "Which approach?", T0);
    }

    private static Approval plan(final long id) {
        return new Approval(id, "work", ApprovalKind.PLAN, "ExitPlanMode", "{\"plan\":\"1. do it\"}", "plan", T0);
    }

    /// Every card under no session in front.
    private static void render(final ApprovalInbox box, final List<Approval> approvals) {
        box.render(new ApprovalInbox.Queue(approvals, ""));
    }

    private static void layout(final Component c) {
        c.doLayout();
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                layout(child);
            }
        }
    }

    /** As a shown window would: every cached size dropped, then laid out from the top. */
    private static void relayout(final Component c) {
        invalidateAll(c);
        layout(c);
    }

    private static void invalidateAll(final Component c) {
        c.invalidate();
        if (c instanceof Container k) {
            for (final Component child : k.getComponents()) {
                invalidateAll(child);
            }
        }
    }

    private static List<Component> cardsOf(final ApprovalInbox inbox) {
        final Container list = (Container) ((JScrollPane) find(inbox.component(),
                c -> c instanceof JScrollPane)).getViewport().getView();
        final List<Component> out = new ArrayList<>();
        for (final Component c : list.getComponents()) {
            if (c instanceof JPanel) {
                out.add(c);
            }
        }
        return out;
    }

    private static Component find(final Component root, final Predicate<Component> p) {
        if (p.test(root)) {
            return root;
        }
        if (root instanceof Container k) {
            for (final Component c : k.getComponents()) {
                final Component f = find(c, p);
                if (f != null) {
                    return f;
                }
            }
        }
        return null;
    }

    private static Component named(final Component root, final String name) {
        return find(root, c -> name.equals(c.getName()));
    }

    private static boolean press(final Component c, final int key, final int modifiers) {
        return SwingUtilities.processKeyBindings(
                new KeyEvent(c, KeyEvent.KEY_PRESSED, 0, modifiers, key, KeyEvent.CHAR_UNDEFINED));
    }

    private static void type(final Component c, final char ch) {
        SwingUtilities.processKeyBindings(new KeyEvent(c, KeyEvent.KEY_TYPED, 0, 0, KeyEvent.VK_UNDEFINED, ch));
    }

    private static <T> void collect(final Component root, final Class<T> type, final List<T> out) {
        if (type.isInstance(root)) {
            out.add(type.cast(root));
        }
        if (root instanceof Container k) {
            for (final Component c : k.getComponents()) {
                collect(c, type, out);
            }
        }
    }

    private List<Component> cards() {
        return cardsOf(inbox);
    }

    private ApprovalDecision decision() {
        assertThat(sent).hasSize(1);
        return ((Intent.ApprovalAnswered) sent.getFirst()).decision();
    }

    /** The focus owner a test sets, and every component the inbox asked to focus. */
    private static final class FakeFocus implements ApprovalInbox.Focus {
        final List<Component> requested = new ArrayList<>();

        Component owner;

        @Override
        public Component owner() {
            return owner;
        }

        @Override
        public void request(final Component c) {
            requested.add(c);
        }
    }
}
