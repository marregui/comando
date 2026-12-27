package dev.marregui.comando.app.cdb;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import dev.marregui.comando.core.files.Mapped;
import dev.marregui.comando.core.files.OwnerOnly;
import dev.marregui.comando.core.model.AtomicFiles;

/**
 * What a start of the machine's cdb needs in the machine folder: a copy of cdb's jar in {@code lib/}, and
 * {@code bin/start.sh}, which runs the server from that copy.
 */
final class CdbScripts {

    /** cdb's server class, started by {@code start.sh} from the copied jar. */
    static final String CDB_SERVE = "dev.marregui.cdb.CdbServe";
    /** A name {@link #jarName} gives: the registry's {@code jar} then tells one build of cdb from another. */
    static final Pattern COPY_NAME = Pattern.compile("cdb-[0-9a-f]{12}\\.jar");
    private static final System.Logger LOG = System.getLogger(CdbScripts.class.getName());
    /**
     * The launcher, written whole at each start this comando makes: the machine folder, the HTTP and PG wire ports, the
     * Java home and the copied cdb jar's name filled in; the machine folder is the server's auth folder too. Its server
     * runs in a process group of its own ({@code set -m}), immune to the launcher's hang-up ({@code nohup}), so it
     * outlives the launcher and whoever ran it.
     * <p>
     * The 1 GiB heap cap gives concurrent sorts headroom after heap exhaustion at 256 MiB. Native access is granted
     * because the Hadoop libraries cdb uses for Parquet load native code (cdb 1.3.0); without it the JVM warns at the
     * first conversion and a later JDK refuses the call.
     * {@code stdout.log}, cdb's only log, is appended to at every start and rotated past 10 MiB.
     */
    private static final String SCRIPT = """
            #!/bin/bash
            # Written by comando at each start of the machine's database, cdb (record 146). Prints the server's pid.
            set -m
            cd "%1$s" || exit 1
            # stdout.log gains every start's output: past 10 MiB it becomes stdout.log.1, the one copy kept
            if [ -f "%1$s/stdout.log" ] && [ "$(wc -c < "%1$s/stdout.log")" -gt 10485760 ]; then
              mv -f "%1$s/stdout.log" "%1$s/stdout.log.1"
            fi
            (umask 077 && : >> "%1$s/stdout.log")
            nohup "%4$s/bin/java" -XX:+UseG1GC -XX:ParallelGCThreads=2 -XX:ConcGCThreads=1 \\
              -XX:G1PeriodicGCInterval=10000 -XX:+UseCompactObjectHeaders -Xms16m -Xmx1g \\
              -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 --enable-native-access=ALL-UNNAMED \\
              -cp "%1$s/lib/%5$s" dev.marregui.cdb.CdbServe "%1$s/cdb" %2$d --pg-port %3$d \\
              --bind 127.0.0.1 --auth-dir "%1$s" >> "%1$s/stdout.log" 2>&1 < /dev/null &
            echo $!
            """;

    private final Path folder;
    private final MachineCdb.Ports ports;

    CdbScripts(final Path folder, final MachineCdb.Ports ports) {
        this.folder = folder;
        this.ports = ports;
    }

    /**
     * The jar cdb's server class is loaded from: a runtime dependency of comando, found by name, as {@code app} does
     * not compile against {@code cdb}.
     */
    static Path cdbJar() throws IOException {
        final Path source;
        try {
            source = Path.of(Class.forName(CDB_SERVE).getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (final ClassNotFoundException | URISyntaxException | RuntimeException e) {
            throw new IOException("cannot locate cdb's jar [class=" + CDB_SERVE + ']', e);
        }
        if (!Files.isRegularFile(source)) {
            throw new IOException("cdb is not loaded from a jar [source=" + source + ']');
        }
        return source;
    }

    /**
     * {@link #prepare} when comando's own jar is gone (an install a {@code clean} removed): the newest copy in
     * {@code lib}, else {@code why}.
     */
    Prepared fromCopy(final Path lib, final IOException why) throws IOException {
        final Path newest;
        try (final DirectoryStream<Path> copies = Files.newDirectoryStream(lib, "cdb-*.jar")) {
            Path best = null;
            for (final Path p : copies) {
                if (best == null || Files.getLastModifiedTime(p).compareTo(Files.getLastModifiedTime(best)) > 0) {
                    best = p;
                }
            }
            newest = best;
        }
        if (newest == null) {
            throw why;
        }
        final Prepared prepared = onCopy(newest.getFileName().toString());
        LOG.log(System.Logger.Level.WARNING, "cdb's jar is gone; the server starts from its copy [copy=" + newest
                + ']', why);
        return prepared;
    }

    /**
     * The copy's name, {@code cdb-<12 hex>.jar} after the first bytes of the jar's SHA-256: a new build gets a new
     * copy, while a build or {@code :app:run} that deletes the jar comando runs from leaves the server its copy.
     */
    static String jarName(final Path source) throws IOException {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(Mapped.bytes(source));
            return "cdb-" + HexFormat.of().formatHex(digest, 0, 6) + ".jar";
        } catch (final NoSuchAlgorithmException e) {
            throw new IOException("no SHA-256 in this runtime", e);
        }
    }

    /** {@link #prepare} for the copy {@code name} already in {@code lib}. */
    Prepared onCopy(final String name) throws IOException {
        final String text = script(folder, ports, Path.of(System.getProperty("java.home")), name);
        return write(text, name);
    }

    /** {@code file} created owner-only when it is missing, narrowed to its owner when it is there. */
    static void ownerOnlyFile(final Path file) throws IOException {
        if (!Files.exists(file)) {
            try {
                OwnerOnly.file(file);
                return;
            } catch (final FileAlreadyExistsException _) {
                // another writer made it in between: narrowed below
            }
        }
        OwnerOnly.narrow(file);
    }

    /**
     * What a start needs in the machine folder: cdb's jar copied to {@code lib/} when absent (a build or
     * {@code :app:run} deletes the copy comando runs from), the data folder, the stdout log made owner-only, and
     * {@code start.sh} written whole; returns the script and the jar's name.
     */
    Prepared prepare() throws IOException {
        final Path lib = OwnerOnly.folder(folder.resolve("lib"));
        final Path source;
        try {
            source = cdbJar();
        } catch (final IOException e) {
            return fromCopy(lib, e);
        }
        final String name = jarName(source);
        final Path javaHome = Path.of(System.getProperty("java.home"));
        if (!Files.isExecutable(javaHome.resolve("bin").resolve("java"))) {
            throw new IOException("no java launcher in comando's runtime [java.home=" + javaHome + ']');
        }
        final String text = script(folder, ports, javaHome, name);
        final Path jar = lib.resolve(name);
        if (!Files.isRegularFile(jar)) {
            AtomicFiles.write(jar, Mapped.bytes(source));
            OwnerOnly.narrow(jar);
            LOG.log(System.Logger.Level.INFO, "cdb jar copied to the machine folder [from=" + source + ", to=" + jar
                    + ']');
        }
        return write(text, name);
    }

    /**
     * {@link #SCRIPT} for {@code folder}; refused when a path holds a character the double-quoted shell words would
     * read ({@code "}, {@code $}, {@code `}, {@code \}).
     */
    static String script(
            final Path folder,
            final MachineCdb.Ports ports,
            final Path javaHome,
            final String jar
    ) throws IOException {
        for (final String s : List.of(folder.toString(), javaHome.toString(), jar)) {
            if (s.chars().anyMatch(c -> c == '"' || c == '$' || c == '`' || c == '\\')) {
                throw new IOException("a path start.sh cannot quote [path=" + s + ']');
            }
        }
        return SCRIPT.formatted(folder, ports.http(), ports.pg(), javaHome, jar);
    }

    /** cdb's only log. */
    Path stdout() {
        return folder.resolve("stdout.log");
    }

    /**
     * Makes the data folder and the owner-only stdout log, and writes {@code start.sh} whole: {@code text}, which runs
     * {@code jar}.
     */
    private Prepared write(final String text, final String jar) throws IOException {
        OwnerOnly.folder(folder.resolve("cdb"));
        ownerOnlyFile(stdout());
        final Path script = OwnerOnly.folder(folder.resolve("bin")).resolve("start.sh");
        AtomicFiles.writeString(script, text);
        OwnerOnly.executable(script);
        return new Prepared(script, jar);
    }

    /** What a start prepared: {@code start.sh} and the name of the cdb jar it runs. */
    record Prepared(Path script, String jar) {
    }
}
