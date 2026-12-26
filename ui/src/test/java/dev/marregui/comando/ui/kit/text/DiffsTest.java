package dev.marregui.comando.ui.kit.text;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.ui.kit.format.Json;

import static org.assertj.core.api.Assertions.assertThat;

/// [Diffs] builds unified diffs of tool edits and classifies their lines.
/// - Only the first two lines are headers; a removed `--` or added `++` line is content.
/// - Each edit tool maps to the text it replaces and writes; other tools map to nothing.
/// - A diff that runs out of time removes every old line and adds every new one, and its note says so.
class DiffsTest {

    private static final long MINUTE_MILLIS = 60_000;

    /// In a diff of SQL whose removed line is a `--` comment and whose added line starts `++`, lines 0 and 1 are
    /// headers and the `---` and `+++` content lines are removed and added.
    @Test
    void removedSqlCommentsAreContentNotHeaders() {
        final List<String> lines = Diffs.unified("q.sql", "-- old comment\nSELECT 1", "++ added\nSELECT 1",
                MINUTE_MILLIS).lines();
        assertThat(lines.get(0)).startsWith("---");
        assertThat(Diffs.isHeader(0, lines.get(0))).isTrue();
        assertThat(Diffs.isHeader(1, lines.get(1))).isTrue();
        final int removed = lines.indexOf("--- old comment");
        final int added = lines.indexOf("+++ added");
        assertThat(removed).isGreaterThan(1);
        assertThat(Diffs.isRemoved(removed, lines.get(removed))).isTrue();
        assertThat(Diffs.isAdded(added, lines.get(added))).isTrue();
    }

    /// With its time already spent, a diff of two texts that share a line removes every line of the one and adds every
    /// line of the other, and says so; the same text twice still differs in nothing, with nothing to say.
    @Test
    void aDiffOutOfTimeRemovesAndAddsEveryLine() {
        final Diffs.Unified cut = Diffs.unified("q.sql", "a\nsame\nb", "c\nsame\nd", -1);
        assertThat(cut.lines())
                .containsExactly("--- q.sql", "+++ q.sql", "@@ -1,3 +1,3 @@", "-a", "-same", "-b", "+c", "+same", "+d");
        assertThat(cut.note()).isEqualTo("too many differences to match line by line: compared as a whole");
        assertThat(Diffs.unified("q.sql", "a\nb", "a\nb", -1)).isEqualTo(new Diffs.Unified(List.of(), ""));
    }

    /// A diff within its time keeps the line both texts share and has no note; so do a new text's and a removed one's,
    /// their headers without a path reading before and after.
    @Test
    void aDiffWithinItsTimeKeepsTheSharedLines() {
        final Diffs.Unified changed = Diffs.unified("q.sql", "a\nsame\nb", "c\nsame\nd", MINUTE_MILLIS);
        assertThat(changed.lines())
                .containsExactly("--- q.sql", "+++ q.sql", "@@ -1,3 +1,3 @@", "-a", "+c", " same", "-b", "+d");
        assertThat(changed.note()).isEmpty();
        final Diffs.Unified added = Diffs.unified("", "", "new", MINUTE_MILLIS);
        assertThat(added.lines()).startsWith("--- before", "+++ after").endsWith("+new");
        assertThat(added.note()).isEmpty();
        final Diffs.Unified removed = Diffs.unified("", "old", "", MINUTE_MILLIS);
        assertThat(removed.lines()).startsWith("--- before", "+++ after").contains("-old");
        assertThat(removed.note()).isEmpty();
    }

    /// [Diffs#edit] maps Edit to old and new strings, MultiEdit to its edits joined with `…` separators, and Bash and
    /// Write to null: a Write gives a whole text and replaces none.
    @Test
    void eachEditToolMapsToTheTextItReplacesAndWrites() {
        assertThat(Diffs.edit("Edit", Json.parse("{\"file_path\":\"/a\",\"old_string\":\"x\",\"new_string\":\"y\"}")))
                .isEqualTo(new Diffs.Edit("/a", "x", "y"));
        assertThat(Diffs.edit("Write", Json.parse("{\"file_path\":\"/a\",\"content\":\"z\"}")))
                .isNull();
        assertThat(Diffs.edit("MultiEdit", Json.parse("""
                {"file_path":"/a","edits":[{"old_string":"a1","new_string":"b1"},\
                {"old_string":"a2","new_string":"b2"}]}""")))
                .isEqualTo(new Diffs.Edit("/a", "a1\n…\na2\n…\n", "b1\n…\nb2\n…\n"));
        assertThat(Diffs.edit("Bash", Json.parse("{\"command\":\"ls\"}"))).isNull();
    }

    /// A written text up to the limit shows whole, a last newline adding no line; past it, the rest is counted.
    @Test
    void aWrittenTextIsClippedAtTheTranscriptsLimit() {
        final String whole = "x\\n".repeat(300);
        assertThat(Diffs.writtenText(Json.parse("{\"content\":\"" + whole + "\"}"))).isEqualTo("x\n".repeat(300));
        assertThat(Diffs.writtenText(Json.parse("{\"content\":\"" + whole + "y\\nz\"}")))
                .isEqualTo("x\n".repeat(299) + "x\n… 2 more lines");
        assertThat(Diffs.writtenText(Json.parse("{}"))).isEmpty();
    }

    /// The count is of lines as a reader sees them.
    @Test
    void aWrittenTextCountsItsLines() {
        assertThat(Diffs.writtenLines(Json.parse("{\"content\":\"a\\nb\\n\"}"))).isEqualTo("2 lines");
        assertThat(Diffs.writtenLines(Json.parse("{\"content\":\"a\"}"))).isEqualTo("1 line");
        assertThat(Diffs.writtenLines(Json.parse("{}"))).isEqualTo("0 lines");
    }
}
