package dev.marregui.comando.app;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import static org.assertj.core.api.Assertions.assertThat;

/// comando's own Java sources as javac's trees, for the tests that check a source rule. Sources are parsed, not
/// attributed, so no classpath is needed and a name is not resolved; one that does not parse fails the test with
/// javac's diagnostics.
final class JavaSources {

    // Gradle runs a module's tests in the module's folder
    private static final Path ROOT = Path.of("..");

    private JavaSources() {
    }

    /// Every `.java` file under the given folders of each module (`src/main/java`), relative to the repository's root,
    /// in path order.
    static List<Path> files(final String... folders) throws IOException {
        final List<Path> roots;
        try (final Stream<Path> modules = Files.list(ROOT)) {
            roots = modules.flatMap(m -> Stream.of(folders).map(m::resolve)).filter(Files::isDirectory).sorted()
                    .toList();
        }
        final List<Path> files = new ArrayList<>();
        for (final Path root : roots) {
            try (final Stream<Path> walk = Files.walk(root)) {
                walk.filter(p -> p.getFileName().toString().endsWith(".java")).filter(Files::isRegularFile)
                        .map(ROOT::relativize).sorted().forEach(files::add);
            }
        }
        return files;
    }

    /// The files, given relative to the repository's root, parsed in their order.
    static List<Unit> parse(final List<Path> files) throws IOException {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (final StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT,
                StandardCharsets.UTF_8)) {
            final List<JavaFileObject> sources = new ArrayList<>();
            manager.getJavaFileObjectsFromPaths(files.stream().map(ROOT::resolve).toList()).forEach(sources::add);
            return parse(compiler, manager, sources);
        }
    }

    /// One source held in memory, parsed; `name` is its unit's path.
    static Unit parse(final String name, final String text) throws IOException {
        final JavaFileObject source = new SimpleJavaFileObject(URI.create("string:///" + name),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(final boolean ignoreEncodingErrors) {
                return text;
            }
        };
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (final StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT,
                StandardCharsets.UTF_8)) {
            return parse(compiler, manager, List.of(source)).getFirst();
        }
    }

    private static List<Unit> parse(final JavaCompiler compiler, final StandardJavaFileManager manager,
            final List<JavaFileObject> sources) throws IOException {
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        // unfolded: javac otherwise joins the literals of `"a" + "b"` into one, and a reader sees no `+`
        final JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                List.of("-proc:none", "-XDallowStringFolding=false"), null, sources);
        final Iterable<? extends CompilationUnitTree> trees = task.parse();
        assertThat(diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getSource().getName() + ":" + d.getLineNumber() + ": " + d.getMessage(Locale.ROOT)))
                .as("sources that do not parse").isEmpty();
        final SourcePositions positions = Trees.instance(task).getSourcePositions();
        final List<Unit> units = new ArrayList<>();
        for (final CompilationUnitTree tree : trees) {
            final JavaFileObject file = tree.getSourceFile();
            units.add(new Unit(path(file), tree, positions, file.getCharContent(false).toString()));
        }
        return units;
    }

    /// A file's path relative to the repository's root, or an in-memory source's own name.
    private static String path(final JavaFileObject file) {
        final URI uri = file.toUri();
        if ("file".equals(uri.getScheme())) {
            return ROOT.toAbsolutePath().normalize().relativize(Path.of(uri)).toString();
        }
        return uri.getPath().substring(1);
    }

    /// One parsed source: its path, its tree and the text its positions point into.
    record Unit(String path, CompilationUnitTree tree, SourcePositions positions, String text) {

        /// The line `part` starts at, from 1.
        int line(final Tree part) {
            return Math.toIntExact(tree.getLineMap().getLineNumber(positions.getStartPosition(tree, part)));
        }

        /// The source text of `part`, as written.
        String text(final Tree part) {
            return text.substring((int) positions.getStartPosition(tree, part),
                    (int) positions.getEndPosition(tree, part));
        }
    }
}
