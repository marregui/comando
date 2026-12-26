package dev.marregui.comando.core.dispatch;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [Statements] splits SQL only at executable semicolons and omits blank or comment-only segments.
///
/// - quoted strings and comments retain internal semicolons
/// - dollar quotes retain internal semicolons
/// - escape-string backslashes apply only after an `E` prefix
class StatementsTest {

    /// Semicolons outside literals and comments split statements, while null, whitespace, and comment-only segments
    /// yield no statement.
    @Test
    void splitsAtSemicolonsOutsideQuotesAndComments() {
        assertThat(Statements.split("insert into t values (';'); -- a; comment\nselect * from nope;"))
                .containsExactly("insert into t values (';')", "-- a; comment\nselect * from nope");
        assertThat(Statements.split("select 'it''s; fine' /* ; */ from t"))
                .containsExactly("select 'it''s; fine' /* ; */ from t");
        assertThat(Statements.split("select 1;\n\n")).containsExactly("select 1");
        assertThat(Statements.split("-- only a comment;\n")).isEmpty();
        assertThat(Statements.split(null)).isEmpty();
    }

    /// PostgreSQL `$$` and `$tag$` bodies keep their semicolons, whereas parameters and identifier dollars do not start
    /// quoted bodies.
    @Test
    void semicolonsInsideDollarQuotesDoNotSplit() {
        assertThat(Statements.split("CREATE FUNCTION f() RETURNS int AS $$ SELECT 1; $$ LANGUAGE sql")).hasSize(1);
        assertThat(Statements.split("DO $body$ BEGIN PERFORM 1; PERFORM $$x;$$; END $body$; SELECT 2"))
                .containsExactly("DO $body$ BEGIN PERFORM 1; PERFORM $$x;$$; END $body$", "SELECT 2");
        assertThat(Statements.split("SELECT $1; SELECT a$b$ FROM t; SELECT 3")).hasSize(3);
    }

    /// A backslash escapes a quote only in an `E'...'` literal, so semicolons after standard strings still split
    /// statements.
    @Test
    void semicolonsInsideEscapeStringsDoNotSplit() {
        assertThat(Statements.split("SELECT E'it\\'s; x'")).containsExactly("SELECT E'it\\'s; x'");
        assertThat(Statements.split("SELECT e'a\\\\'; SELECT 2")).containsExactly("SELECT e'a\\\\'", "SELECT 2");
        // a backslash in a standard string is a plain character, and a word ending in E is no escape prefix
        assertThat(Statements.split("SELECT 'a\\'; SELECT type'x\\'; SELECT 3")).hasSize(3);
    }

    /// Block comments nest, as in PostgreSQL's lexer: a comment ends at the close that matches its own opening, so a
    /// semicolon after an inner close is still comment text. A comment left open runs to the end, and `/*/` opens one
    /// without closing it.
    @Test
    void semicolonsInsideNestedBlockCommentsDoNotSplit() {
        assertThat(Statements.split("/* a /* b */ ; c */ SELECT 1; SELECT 2"))
                .containsExactly("/* a /* b */ ; c */ SELECT 1", "SELECT 2");
        assertThat(Statements.split("SELECT 1 /* a /* b */ ; SELECT 2")).hasSize(1);
        assertThat(Statements.split("SELECT 1 /*/ ; */ ; SELECT 2")).containsExactly("SELECT 1 /*/ ; */", "SELECT 2");
    }

    /// A carriage return ends a `--` comment, as in PostgreSQL's lexer, so the statement after it is counted.
    @Test
    void aCarriageReturnEndsALineComment() {
        assertThat(Statements.split("SELECT 1 -- note\r; DROP TABLE t")).containsExactly("SELECT 1 -- note",
                "DROP TABLE t");
        assertThat(Statements.lineCommentEnd("a -- b\rc", 2)).isEqualTo(6);
        assertThat(Statements.lineCommentEnd("a -- b", 2)).isEqualTo(-1);
    }
}
