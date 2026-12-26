package dev.marregui.comando.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// [SqlPolicy] admits lexically read-only SQL and refuses statements that can write, lock, or cannot be scanned safely.
///
/// - Select-like statements tolerate comments, quoted keywords, and one trailing semicolon.
/// - Writes, locking clauses, compound statements, and ambiguous quote syntax require approval.
class SqlPolicyTest {

    /// [SqlPolicy#isReadOnly] accepts `SELECT`, `WITH`, `SHOW`, and safe `EXPLAIN` forms but rejects writes, locks,
    /// multiple statements, dollar quoting, and backslash-escaped or unclosed literals.
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM t                                   | true
            select 1;                                         | true
            -- comment\\nSELECT 1                             | true
            WITH a AS (SELECT 1) SELECT * FROM a              | true
            SHOW TABLES                                       | true
            EXPLAIN SELECT * FROM t                           | true
            SELECT ';' FROM t                                 | true
            INSERT INTO t VALUES (1)                          | false
            DROP TABLE t                                      | false
            SELECT 1; DROP TABLE t                            | false
            WITH a AS (SELECT 1) INSERT INTO t SELECT * FROM a | false
            /* SELECT */ DELETE FROM t                        | false
            UPDATE t SET x = 1                                | false
            ;                                                 | false
            WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d | false
            WITH u AS (UPDATE t SET x = 1 RETURNING x) SELECT 1 | false
            EXPLAIN ANALYZE DELETE FROM t                     | false
            EXPLAIN ANALYZE SELECT * FROM t                   | true
            SELECT * INTO t2 FROM t                           | false
            SELECT * FROM t FOR UPDATE                        | false
            SELECT * FROM t FOR SHARE                         | false
            SELECT "delete", 'update' FROM t                  | true
            SELECT deleted_at, updated FROM t                 | true
            SELECT $$;$$                                      | false
            SELECT E'\\'' FROM t                             | false
            SELECT 'a\\' FROM t                              | false
            SELECT 'it''s' FROM t                             | true
            SELECT/**/1                                       | true
            (SELECT 1)                                        | false
            SELECT 'x                                         | false
            """)
    void admitsOnlyStatementsThatCannotWrite(final String sql, final boolean expected) {
        assertThat(SqlPolicy.isReadOnly(sql.replace("\\n", "\n"))).isEqualTo(expected);
    }

    /// PostgreSQL ends a `--` comment at a carriage return as well as a line feed, so a statement after a lone `\r`
    /// is one the server runs: the block is not read-only, and a read-only one stays read-only.
    @Test
    void aCarriageReturnEndsALineComment() {
        assertThat(SqlPolicy.isReadOnly("SELECT 1 -- note\r; DELETE FROM t")).isFalse();
        assertThat(SqlPolicy.isReadOnly("SELECT 1 -- note\rFROM t")).isTrue();
        assertThat(SqlPolicy.isReadOnly("SELECT 1 -- note\r\nFROM t")).isTrue();
    }

    /// A block comment inside a block comment is part of it, as the server reads it: what follows the inner end is
    /// still comment, and the first word after the outer end decides.
    @Test
    void aBlockCommentNests() {
        assertThat(SqlPolicy.isReadOnly("/* a /* b */ c */ SELECT 1")).isTrue();
        assertThat(SqlPolicy.isReadOnly("/* a /* b */ SELECT 1 */ DELETE FROM t")).isFalse();
    }
}
