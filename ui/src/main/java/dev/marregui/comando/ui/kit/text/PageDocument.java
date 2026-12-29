package dev.marregui.comando.ui.kit.text;

import java.net.URL;
import java.util.Arrays;
import javax.swing.text.Document;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.StyleSheet;

/**
 * Swing's document of a page of HTML, read in memory of the page's own size. Swing's reader gives every line of a block
 * of code a copy of the whole block, so one of a megabyte takes gigabytes; here each line is given itself.
 */
final class PageDocument extends HTMLDocument {

    PageDocument(final StyleSheet styles) {
        super(styles);
    }

    @Override
    public HTMLEditorKit.ParserCallback getReader(final int pos) {
        if (getProperty(Document.StreamDescriptionProperty) instanceof URL from) {
            setBase(from);
        }
        return new LineReader(pos);
    }

    private final class LineReader extends HTMLReader {

        LineReader(final int offset) {
            super(offset);
        }

        @Override
        protected void addContent(final char[] data, final int offs, final int length, final boolean paragraph) {
            if (length == data.length) {
                super.addContent(data, offs, length, paragraph);
            } else {
                super.addContent(Arrays.copyOfRange(data, offs, offs + length), 0, length, paragraph);
            }
        }
    }
}
