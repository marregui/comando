package dev.marregui.comando.app;

/** The text of the first panel on a fresh data root. */
final class Welcome {

    static final String TEXT = """
            -- Welcome to comando.
            -- A block is a run of lines between blank lines. Put the caret in a block and press ⌘⏎:
            -- SQL goes to the panel's connection, anything else to the panel's Claude session.
            -- ⌘⇧⏎ forces Claude, ⌥⏎ forces SQL, ⌘. stops. ⌘⇧P lists what can run now; ⌘⇧/ shows the keys.
            -- The query below runs on cdb, comando's own database, which comando starts about a minute after itself.
            -- For the question, give this panel a Claude session: click "no session ▾" under it, then
            -- "New session scratch…". Help ▸ Tutorial walks through it.

            SELECT now();

            Explain what the query above returns, in one sentence.
            """;

    private Welcome() {
    }
}
