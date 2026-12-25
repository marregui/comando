package dev.marregui.comando.db;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.server.PgServer;
import dev.marregui.cdb.server.Secrets;

/**
 * A cdb in a temporary directory, served on the Postgres wire on a port the system picks at the bind (no port is chosen
 * first and bound later, which another test fork could take in between), asking its clients for the owner's secret.
 */
final class EmbeddedCdb implements AutoCloseable {

    private final Cdb cdb;
    private final String password;
    private final PgServer pg;

    EmbeddedCdb(final Path root) throws IOException {
        final Path auth = root.resolve("auth");
        final Secrets secrets = Secrets.load(auth);
        // the owner's secret file is one line of hex, then a newline
        password = Files.readString(auth.resolve("secret")).strip();
        cdb = Cdb.open(Files.createDirectories(root.resolve("data")));
        try {
            pg = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), secrets);
        } catch (final RuntimeException e) {
            try {
                cdb.close();
            } catch (final RuntimeException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    /** Closes the server, then the store, each once; a failure of both throws the server's, the store's suppressed. */
    @Override
    public void close() {
        try {
            pg.close();
        } catch (final RuntimeException e) {
            try {
                cdb.close();
            } catch (final RuntimeException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
        cdb.close();
    }

    int pgPort() {
        return pg.port();
    }

    /** The secret the server asks for, as a client's password. */
    String password() {
        return password;
    }
}
