package dev.marregui.comando.core.files;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Finds text in bytes where they lie, so a search decodes only the slice it shows (record 139). ASCII letters match in
 * either case; every other byte, a UTF-8 sequence's among them, matches only itself.
 */
public final class ByteScan {

    /**
     * How much of a file says whether it is binary: a NUL byte in it does, as in the files git calls binary. One
     * value for opening a file and for searching one, so both judge it alike.
     */
    public static final long BINARY_PROBE_BYTES = 8_192L;
    private static final byte[] NUL = {0};
    private static final int CASE_BIT = 0x20;
    /** The lowest bit of each byte of a long. */
    private static final long ONES = 0x0101010101010101L;
    /** The highest bit of each byte of a long. */
    private static final long HIGHS = 0x8080808080808080L;
    /**
     * Eight bytes in one read, the first in the low bits. It is one access, so a mapping cut under it is reported as
     * for a byte ({@link Mapped}); a bulk copy is not.
     */
    private static final ValueLayout.OfLong EIGHT_BYTES =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private ByteScan() {
    }

    /** {@code text} as the UTF-8 needle {@link #indexOf} takes: its ASCII letters in lower case. */
    public static byte[] needle(final String text) {
        final byte[] needle = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < needle.length; i++) {
            needle[i] = lower(needle[i]);
        }
        return needle;
    }

    /**
     * Where {@code lowerCaseNeedle} first occurs at or after {@code from}, or -1 when it does not. The needle's ASCII
     * letters must be lower case; an empty needle occurs at {@code from}.
     */
    public static long indexOf(final MemorySegment haystack, final byte[] lowerCaseNeedle, final long from) {
        final long size = haystack.byteSize();
        final int length = lowerCaseNeedle.length;
        if (length == 0) {
            return from <= size ? from : -1L;
        }
        final int tail = length - 1;
        final long first = (lowerCaseNeedle[0] & 0xFFL) * ONES;
        final long firstCase = isLowerCaseLetter(lowerCaseNeedle[0]) ? CASE_BIT * ONES : 0L;
        final long end = (lowerCaseNeedle[tail] & 0xFFL) * ONES;
        final long endCase = isLowerCaseLetter(lowerCaseNeedle[tail]) ? CASE_BIT * ONES : 0L;
        final long last = size - length;
        long at = from;
        for (; at <= last - (Long.BYTES - 1); at += Long.BYTES) {
            // a byte of either is zero where the needle's first byte and its last both fit a match that starts there
            final long starts = (haystack.get(EIGHT_BYTES, at) | firstCase) ^ first;
            final long ends = (haystack.get(EIGHT_BYTES, at + tail) | endCase) ^ end;
            final long either = starts | ends;
            // the high bit of every zero byte, and of some 0x01 bytes above one: matches() has the last word
            long candidates = either - ONES & ~either & HIGHS;
            while (candidates != 0L) {
                final long candidate = at + (Long.numberOfTrailingZeros(candidates) >> 3);
                if (matches(haystack, candidate, lowerCaseNeedle)) {
                    return candidate;
                }
                candidates &= candidates - 1L;
            }
        }
        for (; at <= last; at++) {
            if (matches(haystack, at, lowerCaseNeedle)) {
                return at;
            }
        }
        return -1L;
    }

    /** Whether {@code file} is binary: a NUL byte in its first {@link #BINARY_PROBE_BYTES}. */
    public static boolean isBinary(final MemorySegment file) {
        return indexOf(file.asSlice(0L, Math.min(BINARY_PROBE_BYTES, file.byteSize())), NUL, 0L) >= 0L;
    }

    /** Whether the needle lies at {@code at}. */
    private static boolean matches(final MemorySegment haystack, final long at, final byte[] needle) {
        for (int i = 0; i < needle.length; i++) {
            if (lower(haystack.get(ValueLayout.JAVA_BYTE, at + i)) != needle[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte lower(final byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b | CASE_BIT) : b;
    }

    private static boolean isLowerCaseLetter(final byte b) {
        return b >= 'a' && b <= 'z';
    }
}
