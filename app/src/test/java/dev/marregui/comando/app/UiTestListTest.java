package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.assertj.core.api.Assertions.assertThat;

/// The window replay runs the classes its build file lists, and a window test is off everywhere else: one missing from
/// the list never runs.
///
/// - every class switched on by `comando.uiTests` is in `uiTestClasses` of `app/build.gradle.kts`, once
/// - every name in the list is such a class
class UiTestListTest {

    private static final Pattern LIST = Pattern.compile("val uiTestClasses = listOf\\(([^)]*)\\)");
    private static final Pattern NAME = Pattern.compile("\"([^\"]+)\"");

    /// The two sets of simple names are the same, whatever their order; an empty one would compare nothing.
    @Test
    void theReplayListsEveryWindowTest() throws Exception {
        final List<String> annotated = annotated();

        assertThat(annotated).as("classes switched on by comando.uiTests").isNotEmpty();
        assertThat(listed()).as("uiTestClasses in app/build.gradle.kts").containsExactlyInAnyOrderElementsOf(annotated);
    }

    /// The simple names of this module's test classes whose condition is the property `comando.uiTests`.
    private static List<String> annotated() throws Exception {
        final Path classes = Path.of(UiTestListTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ClassFileImporter().importPath(classes).stream()
                .filter(UiTestListTest::isWindowTest).map(JavaClass::getSimpleName).toList();
    }

    private static boolean isWindowTest(final JavaClass type) {
        return type.tryGetAnnotationOfType(EnabledIfSystemProperty.class)
                .filter(condition -> "comando.uiTests".equals(condition.named())).isPresent();
    }

    /// The names in the build file's list; a test of this module runs in the module's folder.
    private static List<String> listed() throws IOException {
        final Matcher list = LIST.matcher(Files.readString(Path.of("build.gradle.kts")));
        assertThat(list.find()).as("uiTestClasses found in app/build.gradle.kts").isTrue();
        return NAME.matcher(list.group(1)).results().map(m -> m.group(1)).toList();
    }
}
