package dev.marregui.comando.ui.contract.capability;

/** A widget whose content the shared find bar can search. */
public interface Searchable {

    /** Moves to the next (or previous) match of {@code text}; returns the number of matches. */
    int find(String text, boolean forward);

    /**
     * Which part of the content a find looks at, as the words after its count ({@code in the first 200,000 rows});
     * empty, the default, when it looks at all of it.
     */
    default String findScope() {
        return "";
    }

    /** Removes match highlights. */
    void clearFind();

    /**
     * Starts the next search where the current match begins, so a longer search text still finds the match under
     * the cursor (find as you type); by default the same as {@link #clearFind}.
     */
    default void rewindFind() {
        clearFind();
    }
}
