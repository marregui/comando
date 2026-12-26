package dev.marregui.comando.core.files;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Finding text in bytes where they lie.
/// - ASCII letters match in either case, in the haystack's first byte and in the rest
/// - every other byte matches only itself, so a UTF-8 sequence is found as it is written and no other
/// - the search starts at `from`, ends with the haystack, and says -1 when there is nothing
class ByteScanTest {

    /// A lower-case needle finds the text however its letters are cased, at the first place it occurs.
    @Test
    void aLowerCaseNeedleFindsTheTextInEitherCase() {
        assertThat(ByteScan.indexOf(bytes("one TWO two"), needle("two"), 0L)).isEqualTo(4L);
        assertThat(ByteScan.indexOf(bytes("one tWo two"), needle("two"), 0L)).isEqualTo(4L);
        assertThat(ByteScan.indexOf(bytes("Two"), needle("two"), 0L)).isZero();
    }

    /// The search starts at `from`: an occurrence before it is not seen, one exactly at it is.
    @Test
    void theSearchStartsAtFrom() {
        final MemorySegment text = bytes("two two");
        assertThat(ByteScan.indexOf(text, needle("two"), 1L)).isEqualTo(4L);
        assertThat(ByteScan.indexOf(text, needle("two"), 4L)).isEqualTo(4L);
        assertThat(ByteScan.indexOf(text, needle("two"), 5L)).isEqualTo(-1L);
    }

    /// Text that is not there answers -1, a needle cut off by the end of the haystack too, and a needle longer than the
    /// haystack reads nothing past it.
    @Test
    void textThatIsNotThereAnswersMinusOne() {
        assertThat(ByteScan.indexOf(bytes("one"), needle("two"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("one tw"), needle("two"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("t"), needle("two"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes(""), needle("two"), 0L)).isEqualTo(-1L);
    }

    /// The match ending on the haystack's last byte is found.
    @Test
    void aMatchOnTheLastByteIsFound() {
        assertThat(ByteScan.indexOf(bytes("one two"), needle("two"), 0L)).isEqualTo(4L);
    }

    /// A first candidate that fails part way does not hide a match that starts inside it.
    @Test
    void aFailedCandidateDoesNotHideAMatchInsideIt() {
        assertThat(ByteScan.indexOf(bytes("aaab"), needle("aab"), 0L)).isEqualTo(1L);
    }

    /// Bytes that are not ASCII letters match only themselves: the case bit does not turn `@` into a backtick, `[` into
    /// `{` or a digit into anything, and a UTF-8 letter is found only as written.
    @Test
    void onlyAsciiLettersFoldTheirCase() {
        assertThat(ByteScan.indexOf(bytes("`"), needle("@"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("@"), needle("`"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("x{"), needle("x["), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("x["), needle("x{"), 0L)).isEqualTo(-1L);
        assertThat(ByteScan.indexOf(bytes("mañana"), needle("ñ"), 0L)).isEqualTo(2L);
        assertThat(ByteScan.indexOf(bytes("maÑana"), needle("ñ"), 0L)).isEqualTo(-1L);
    }

    /// A needle made from typed text folds its ASCII letters only, so it finds the text in either case.
    @Test
    void aNeedleFromTextFoldsItsAsciiLetters() {
        assertThat(ByteScan.needle("MaÑana")).isEqualTo(needle("maÑana"));
        assertThat(ByteScan.indexOf(bytes("the PLAN"), ByteScan.needle("Plan"), 0L)).isEqualTo(4L);
    }

    /// Over 20,000 random haystacks of 0 to 40 bytes from a small alphabet, with needles of 1 to 12, the answer is the
    /// one a scan byte by byte gives, whatever the match's place in the eight bytes read at once. Replay with
    /// `-Dtest.seed0` and `-Dtest.seed1`.
    @Test
    void theAnswerIsThatOfAScanByteByByte() {
        final long seed0 = Long.getLong("test.seed0", System.nanoTime());
        final long seed1 = Long.getLong("test.seed1", System.currentTimeMillis());
        System.out.println("ByteScanTest seeds [seed0=" + seed0 + ", seed1=" + seed1 + ']');
        final SplittableRandom random = new SplittableRandom(seed0 ^ Long.rotateLeft(seed1, 32));
        // a letter in both cases, neighbours of a zero difference, a NUL and bytes above 0x7f
        final byte[] alphabet = {'a', 'A', 'b', 'B', '`', '@', '[', '{', 0, 1, (byte) 0x80, (byte) 0xff, (byte) 0xe1};
        for (int round = 0; round < 20_000; round++) {
            final int letters = 2 + random.nextInt(alphabet.length - 1);
            final byte[] haystack = new byte[random.nextInt(41)];
            for (int i = 0; i < haystack.length; i++) {
                haystack[i] = alphabet[random.nextInt(letters)];
            }
            final byte[] needle = new byte[1 + random.nextInt(12)];
            for (int i = 0; i < needle.length; i++) {
                needle[i] = folded(alphabet[random.nextInt(letters)]);
            }
            final int from = random.nextInt(haystack.length + 2);
            assertThat(ByteScan.indexOf(MemorySegment.ofArray(haystack), needle, from))
                    .as("haystack=%s, needle=%s, from=%d", Arrays.toString(haystack), Arrays.toString(needle), from)
                    .isEqualTo(byteByByte(haystack, needle, from));
        }
    }

    /// An empty needle occurs at `from` while `from` is within the haystack.
    @Test
    void anEmptyNeedleOccursAtFrom() {
        assertThat(ByteScan.indexOf(bytes("one"), new byte[0], 1L)).isEqualTo(1L);
        assertThat(ByteScan.indexOf(bytes("one"), new byte[0], 3L)).isEqualTo(3L);
        assertThat(ByteScan.indexOf(bytes("one"), new byte[0], 4L)).isEqualTo(-1L);
    }

    private static MemorySegment bytes(final String text) {
        return MemorySegment.ofArray(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] needle(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static long byteByByte(final byte[] haystack, final byte[] needle, final int from) {
        for (int at = from; at <= haystack.length - needle.length; at++) {
            int same = 0;
            while (same < needle.length && folded(haystack[at + same]) == needle[same]) {
                same++;
            }
            if (same == needle.length) {
                return at;
            }
        }
        return -1L;
    }

    private static byte folded(final byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b - 'A' + 'a') : b;
    }
}
