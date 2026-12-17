package dev.marregui.comando.app;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// `javafx.scene.Node` and `NodeHelper` initialize each other. When the JavaFX thread made a page's first `WebView`
/// (starting at `Node`) while the EDT added the page's `JFXPanel` to the window (starting at `NodeHelper`), each thread
/// held one class's initialization and waited for the other's: comando froze for good on 2026-12-17. Starting JavaFX
/// now initializes `Node` on the EDT before any view exists. Class initialization happens once per JVM, so the check
/// runs in a child JVM whose `-Xlog:class+init` names the thread that initialized each class. JavaFX needs a display,
/// so this runs in `./gradlew :app:uiTest`.
/// - starting JavaFX initializes `Node` on the thread that started it, before it returns
@EnabledIfSystemProperty(named = "comando.uiTests", matches = "true")
class FxNodeInitUiTest {

    /**
     * The bound on the child's start: JavaFX's start took under 2 s on the MacBook Pro this was written on
     * (2026-12-17); a JVM start on top of that, and over five times both.
     */
    private static final long CHILD_SECONDS = 30L;

    @TempDir
    private Path dir;

    /// The child starts JavaFX on its EDT and exits; its log must show `Node` initialized by that EDT.
    @Test
    void startingJavaFxInitializesNodeOnTheStartingThread() throws Exception {
        final Path log = dir.resolve("child.log");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=false", "-Dapple.awt.UIElement=true",
                "-Xlog:class+init=info:stdout", "-cp", System.getProperty("java.class.path"),
                FxStartProbe.class.getName()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        final boolean ended;
        try {
            ended = child.waitFor(CHILD_SECONDS, TimeUnit.SECONDS);
        } finally {
            child.destroyForcibly();
        }
        final List<String> lines = Files.readAllLines(log);
        assertThat(ended).as("the child ended [output=%s]", lines).isTrue();
        final String edt = lines.stream().filter(l -> l.startsWith(FxStartProbe.STARTED)).findFirst()
                .map(l -> l.substring(FxStartProbe.STARTED.length())).orElse(null);
        assertThat(edt).as("the child started JavaFX [output=%s]", lines).isNotNull();
        assertThat(lines).as("the class initialization log").anySatisfy(l -> assertThat(l)
                .contains("Initializing 'javafx/scene/Node'").contains("by thread \"" + edt + '"'));
    }
}
