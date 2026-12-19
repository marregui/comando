package dev.marregui.comando.ui.panels.editor;

import java.nio.file.Path;
import java.util.function.BiConsumer;
import javax.swing.text.BadLocationException;
import javax.swing.text.Element;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.ui.kit.desktop.Links;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.text.TextLinks;
import dev.marregui.comando.ui.widgets.editor.CommandEditor;

/**
 * Follows the links of a panel (record 94): one double-clicked in its text, in its rendered Markdown or on its page; a
 * file on this machine opens in a panel through the shell, a {@code path:line} reference in the session's files. EDT
 * only.
 */
final class PanelLinks {

    private final CommandEditor editor;
    private final IntentSink intents;
    private BiConsumer<Path, String> opener = (f, heading) -> {
    };

    PanelLinks(final CommandEditor editor, final IntentSink intents) {
        this.editor = editor;
        this.intents = intents;
    }

    /**
     * How a followed link opens its file: the shell opens it in a panel, or brings forward the panel that has it; with
     * the heading the link names after {@code #}, or null.
     */
    void onOpenFile(final BiConsumer<Path, String> open) {
        opener = open;
    }

    /** Opens {@code href}, a relative one read from {@code folder}; false when it leads nowhere. */
    boolean open(final String href, final Path folder) {
        return Links.open(href, folder, (f, heading) -> opener.accept(f, heading));
    }

    /**
     * Follows the link in the text at {@code offset}, if there is one there: a web address, a {@code [[name]]} note, a
     * Markdown link or a {@code path:line} reference, as the transcript finds them. Reads only the line it is on; a
     * relative link is read from {@code folder}, a reference opens in {@code session}'s files.
     */
    boolean followAt(final int offset, final Path folder, final String session) {
        final Element root = editor.area().getDocument().getDefaultRootElement();
        if (offset < 0) {
            return false;
        }
        final Element line = root.getElement(root.getElementIndex(offset));
        final String text;
        try {
            text = editor.area().getText(line.getStartOffset(), line.getEndOffset() - line.getStartOffset());
        } catch (final BadLocationException e) {
            return false;
        }
        final TextLinks.Ref ref = TextLinks.at(text, offset - line.getStartOffset(), true);
        if (ref == null) {
            return false;
        }
        if (ref.href().startsWith(SourceLinks.SCHEME)) {
            intents.dispatch(new Intent.OpenFile(session, SourceLinks.path(ref.href()), SourceLinks.line(ref.href())));
            return true;
        }
        return open(ref.href(), folder);
    }
}
