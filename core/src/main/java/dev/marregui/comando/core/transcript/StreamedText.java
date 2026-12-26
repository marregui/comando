package dev.marregui.comando.core.transcript;

import java.util.Objects;

/**
 * An immutable text that grows by deltas without being copied for each. The values one text grew through share a
 * buffer and see its first {@code length} characters, which are never written again; the string is made when a reader
 * asks for it, once for each value.
 */
final class StreamedText {

    /** Shared with the values this one grew from and into; read and appended to under its own lock. */
    private final StringBuilder buffer;
    private final int length;
    /** The string once made. Unsynchronized: any thread may make it, and each would make an equal one. */
    private String text;

    StreamedText(final String text) {
        this.buffer = new StringBuilder(Objects.requireNonNull(text, "text"));
        this.length = text.length();
        this.text = text;
    }

    private StreamedText(final StringBuilder buffer, final int length) {
        this.buffer = buffer;
        this.length = length;
    }

    @Override
    public String toString() {
        String made = text;
        if (made == null) {
            synchronized (buffer) {
                made = buffer.substring(0, length);
            }
            text = made;
        }
        return made;
    }

    StreamedText plus(final String delta) {
        synchronized (buffer) {
            if (buffer.length() == length) {
                buffer.append(delta);
                return new StreamedText(buffer, buffer.length());
            }
        }
        // another value already grew from this one: the buffer goes on with that one's text
        return new StreamedText(this + delta);
    }
}
