package dev.marregui.comando.core.model;

import java.util.List;
import java.util.Objects;

/**
 * Configuration of one database connection over the Postgres wire protocol.
 *
 * @param name     unique name, the key panels bind to
 * @param host     server host
 * @param port     server port
 * @param database database name
 * @param user     login user
 * @param password login password; the store keeps it in the OS secret store where there is one
 * @param prod     a production connection: writes from Claude are refused and the UI frames it in red
 * @param sslMode  the driver's TLS mode, one of {@link #SSL_MODES}; null reads as {@code prefer}
 */
public record ConnectionSpec(String name, String host, int port, String database, String user, String password,
        boolean prod, String sslMode) {

    /** The host of a connection to a cdb inside comando, alone or before {@code :<folder>}. */
    public static final String CDB_HOST = "cdb";
    public static final int DEFAULT_PORT = 8812;
    /**
     * TLS modes: {@code prefer} tries TLS and falls back; {@code require} encrypts; {@code verify-full} also checks the
     * certificate and host.
     */
    public static final List<String> SSL_MODES = List.of("prefer", "disable", "allow", "require", "verify-ca",
            "verify-full");

    /**
     * The TLS modes from weakest to strongest, as the driver orders them: a change to an earlier one weakens the
     * connection's TLS (record 23 asks the user first when an agent does it).
     */
    public static final List<String> SSL_STRENGTH = List.of("disable", "allow", "prefer", "require", "verify-ca",
            "verify-full");

    public ConnectionSpec(final String name, final String host, final int port, final String database,
            final String user, final String password, final boolean prod) {
        this(name, host, port, database, user, password, prod, "prefer");
    }

    public ConnectionSpec {
        if (sslMode == null || sslMode.isBlank()) {
            sslMode = "prefer";
        }
        if (!SSL_MODES.contains(sslMode)) {
            throw new IllegalArgumentException("sslMode is one of " + SSL_MODES + " [sslMode=" + sslMode + ']');
        }
        requireName(name);
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(password, "password");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host is empty");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range [port=" + port + ']');
        }
    }

    /** The QuestDB defaults: localhost:8812, database qdb, admin/quest. */
    public static ConnectionSpec questDbDefaults(final String name) {
        return new ConnectionSpec(name, "localhost", DEFAULT_PORT, "qdb", "admin", "quest", false);
    }

    /** The fields with the password written {@code ***}: a spec printed in a log or an error never carries it. */
    @Override
    public String toString() {
        return "ConnectionSpec[name=" + name + ", host=" + host + ", port=" + port + ", database=" + database
                + ", user=" + user + ", password=***, prod=" + prod + ", sslMode=" + sslMode + ']';
    }

    public String jdbcUrl() {
        return "jdbc:postgresql://" + host + ':' + port + '/' + database;
    }

    public String label() {
        return user + '@' + host + ':' + port + '/' + database;
    }

    /** Whether the database is a cdb inside comando, opened with no login: its host is {@link #CDB_HOST}. */
    public boolean insideComando() {
        final String place = host.strip();
        return place.equals(CDB_HOST) || place.startsWith(CDB_HOST + ':');
    }

    public ConnectionSpec withName(final String newName) {
        return new ConnectionSpec(newName, host, port, database, user, password, prod, sslMode);
    }

    public ConnectionSpec withPassword(final String newPassword) {
        return new ConnectionSpec(name, host, port, database, user, newPassword, prod, sslMode);
    }

    /**
     * Whether {@code other} logs in where this does: the same host, port, database and user. A stored password belongs
     * to that target, and does not follow a connection pointed at another (record 20).
     */
    public boolean sameTarget(final ConnectionSpec other) {
        return host.equals(other.host) && port == other.port && database.equals(other.database)
                && user.equals(other.user);
    }

    public boolean weakerTls(final ConnectionSpec other) {
        return SSL_STRENGTH.indexOf(sslMode) < SSL_STRENGTH.indexOf(other.sslMode);
    }

    static void requireName(final String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name is empty");
        }
    }
}
