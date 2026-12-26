package dev.marregui.comando.core.result;

/** Storage class of a result column. */
public enum ColumnKind {
    /** Integer types, stored as {@code long}. */
    LONG,
    /** Floating point types, stored as {@code double}. */
    DOUBLE,
    /** Exact decimal types, stored as the database's text, which a {@code double} could not hold. */
    DECIMAL,
    BOOLEAN,
    /** Date and time types, stored as epoch microseconds UTC. */
    TIMESTAMP,
    /** Everything else, stored as text. */
    TEXT
}
