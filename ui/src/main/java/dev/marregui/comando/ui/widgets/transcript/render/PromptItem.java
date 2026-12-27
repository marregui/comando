package dev.marregui.comando.ui.widgets.transcript.render;

import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.transcript.Block;
import dev.marregui.comando.ui.kit.theme.Theme;
import dev.marregui.comando.ui.widgets.transcript.doc.MarkdownDoc;

final class PromptItem extends Item {

    private static final int TOP = 10;
    private static final int BOTTOM = 4;
    private static final int IN_X = 10;
    private static final int IN_Y = 6;
    private static final String FROM_SESSION = "[from session ";
    private static final String FROM_INSTANCE = "[from instance ";
    private static final String SESSION_PART = " · session ";
    private static final String OVERSEER_PART = " · overseer";
    private static final String PEER = "peer:";

    private TextBox origin;
    /** The prompt as one box, as typed: the user's own prompts and a subagent's task. */
    private TextBox text;
    /** Null for the user's own prompts and a subagent's task, which read as typed. */
    private Sender sender;
    /** A sent prompt's body as paragraphs; null until its first layout: one far from the view is not parsed. */
    private List<Paras.View> views;
    private int[] tops = new int[0];
    private Style built;

    PromptItem(final Block.UserPrompt b) {
        super(b);
        sender = sender(b.text(), b.origin(), b.delivered());
    }

    /**
     * The sender a prompt names on its first line, {@code [from session <s>]} or {@code [from instance <name>[ ·
     * overseer][ · session <s>]]}, where the name itself may hold {@code " · "} (a surrogate's {@code comando ·
     * b}), so the session and the overseer mark are taken off its end; else, for a prompt a peer instance sent
     * ({@code peer:<slug>}) without that line, the peer, its whole text the body. The line is read only from a
     * prompt comando {@code delivered}, live or stored, or a peer's: a prompt the user typed or pasted that starts
     * with it is the user's, as typed. Null for anything else: the user's own prompts, a subagent's task, a first
     * line that does not close or names no one.
     */
    static Sender sender(final String text, final String origin, final boolean delivered) {
        final boolean peer = origin.startsWith(PEER) && origin.length() > PEER.length();
        if (!delivered && !peer) {
            return null;
        }
        final int eol = text.indexOf('\n');
        final String first = eol < 0 ? text : text.substring(0, eol);
        final String body = eol < 0 ? "" : text.substring(eol + 1);
        if (first.endsWith("]") && first.startsWith(FROM_SESSION)) {
            final String name = first.substring(FROM_SESSION.length(), first.length() - 1).strip();
            return name.isEmpty() ? null : new Sender(name, false, "", body);
        }
        if (first.endsWith("]") && first.startsWith(FROM_INSTANCE)) {
            String rest = first.substring(FROM_INSTANCE.length(), first.length() - 1);
            String session = "";
            // the last one: a name may read "session lab", shown as "comando · session lab"
            final int at = rest.lastIndexOf(SESSION_PART);
            if (at >= 0) {
                session = rest.substring(at + SESSION_PART.length()).strip();
                rest = rest.substring(0, at);
            }
            final boolean overseer = rest.endsWith(OVERSEER_PART);
            final String name = (overseer ? rest.substring(0, rest.length() - OVERSEER_PART.length()) : rest)
                    .strip();
            return name.isEmpty() ? null : new Sender(name, overseer, session, body);
        }
        return peer ? new Sender(origin.substring(PEER.length()), false, "", text) : null;
    }

    /** True when the prompt came from another session or instance, its body drawn as Markdown. */
    @TestOnly
    boolean sent() {
        return sender != null;
    }

    /**
     * The line above the prompt: who sent it, from which panel or which session or instance, and when ({@link
     * Items#clock}), when that is known.
     */
    String label() {
        final String o = prompt().origin();
        final String who = sender != null ? sender.label()
                : o.isEmpty() ? "you" : o.equals("subagent") ? "task for the subagent" : "you · " + o;
        final String at = Items.clock(prompt().atMillis());
        return at.isEmpty() ? who : who + " · " + at;
    }

    /** Whether a sent prompt's body is parsed: at its first layout, until it lets its layout go; for tests. */
    @TestOnly
    boolean parsed() {
        return views != null;
    }

    /** Over the line above the prompt, the whole time it was sent. */
    @Override
    String hoverAt(final int px, final int py) {
        final int top = TOP + IN_Y;
        return origin == null || py < top || py >= top + origin.height() || px < IN_X
                || px >= IN_X + Math.ceil(origin.naturalWidth()) ? null : Items.fullClock(prompt().atMillis());
    }

    /** A sent prompt's paragraphs that did not change keep their views; one never parsed waits for its layout. */
    @Override
    void changed(final Block previous, final Block next) {
        built = null;
        final Block.UserPrompt p = (Block.UserPrompt) next;
        sender = sender(p.text(), p.origin(), p.delivered());
        if (views != null) {
            views = sender == null ? null : Paras.reuse(MarkdownDoc.parse(sender.body()), views);
        }
    }

    /** The paragraphs go too: parsed again from the block at the next layout. */
    @Override
    void dropLayout() {
        built = null;
        origin = null;
        text = null;
        views = null;
        tops = new int[0];
    }

    @Override
    int doLayout(final int w, final Style s) {
        if (built != s) {
            built = s;
            origin = new TextBox(new Rich(s.small, s.muted).append(label()));
            text = sender != null ? null
                    : new TextBox(new Rich(s.mono, s.text).append(prompt().text()).linked(s.link));
        }
        final int inner = Math.max(40, w - 2 * IN_X);
        final int head = TOP + IN_Y + origin.layout(inner, s) + 2;
        if (sender == null) {
            return head + text.layout(inner, s) + IN_Y + BOTTOM;
        }
        final List<Paras.View> paras = views();
        tops = new int[paras.size()];
        return head + Items.stack(paras, tops, 0, inner, s) + IN_Y + BOTTOM;
    }

    @Override
    void paint(final Graphics2D g, final int x, final int y, final Rectangle clip, final Marks marks) {
        Items.fillRound(g, Theme.USER_BUBBLE, x, y + TOP, width(), height - TOP - BOTTOM);
        Paras.paintBox(g, origin, x + IN_X, y + TOP + IN_Y, clip, marks);
        if (sender == null) {
            Paras.paintBox(g, text, x + IN_X, bodyTop(y), clip, marks);
        } else {
            Items.paintStack(g, views(), tops, x + IN_X, bodyTop(y), y + height - IN_Y - BOTTOM, clip, marks);
        }
    }

    @Override
    void collect(final int x, final int y, final List<Placed> out) {
        if (sender == null) {
            out.add(new Placed(text, x + IN_X, bodyTop(y), this));
        } else {
            Items.collectStack(views(), tops, x + IN_X, bodyTop(y), this, out);
        }
    }

    @Override
    void findTexts(final List<String> out) {
        if (sender == null) {
            out.add(Rich.detab(prompt().text()));
        } else {
            Items.findStack(views, sender.body(), out);
        }
    }

    @Override
    String text() {
        return prompt().text();
    }

    @Override
    int guess(final int w, final Style s) {
        return TOP + BOTTOM + 2 * IN_Y + guessText(text(), w - 2 * IN_X, s);
    }

    @Override
    String markdown() {
        return "> " + prompt().text().replace("\n", "\n> ");
    }

    private Block.UserPrompt prompt() {
        return (Block.UserPrompt) block;
    }

    private List<Paras.View> views() {
        if (views == null) {
            views = Paras.reuse(MarkdownDoc.parse(sender.body()), List.of());
        }
        return views;
    }

    private int bodyTop(final int y) {
        return y + TOP + IN_Y + origin.height() + 2;
    }

    /**
     * Who sent a prompt on someone's behalf, and what they wrote: another session or instance, named on the
     * prompt's first line, its body Markdown.
     *
     * @param name     the sending session, or the sending instance
     * @param overseer true when the instance asked as the overseer
     * @param session  the instance's session; empty when not named
     * @param body     the prompt after its first line
     */
    record Sender(String name, boolean overseer, String session, String body) {

        /** {@code from alice · Comando G}, {@code from comando (overseer) · Comando UI}, {@code from foreman}. */
        String label() {
            final String who = "from " + name + (overseer ? " (overseer)" : "");
            return session.isEmpty() ? who : who + " · " + session;
        }
    }
}
